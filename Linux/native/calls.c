// 每个教室的实时通话独立管理信令、音频和视频。结束旧会话时要让阻塞中的交换请求一同退出。
#include "board.h"
#include <openssl/evp.h>
#include <openssl/hmac.h>
#include <stdlib.h>
#include <string.h>

/* 16 kHz mono PCM16, up to 1.0s queued per direction (max 0.5s sent per reply), one JPEG. */
#define PCM_BUF 32000
#define PCM_SEND 16000
#define JPEG 360000
#define SIG_BUF 65536
#define CALL_SLOTS 128
typedef struct { unsigned char pcm[PCM_BUF]; size_t n; } Audio;
typedef struct { char data[SIG_BUF]; size_t n; } SigBuf;
typedef struct {
    Audio from_board, from_teacher;
    SigBuf sig_to_board, sig_to_teacher;
    unsigned char image[JPEG];
    size_t image_size;
} MediaBuf;
typedef struct {
    char room[32], id[33], teacher[33];
    int video_allowed, video, station_joined;
    double board_seen, teacher_seen, deadline;
    MediaBuf *media;
} Call;
static Call calls[CALL_SLOTS];
static pthread_mutex_t lock=PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t call_changed;
static pthread_once_t call_cond_once=PTHREAD_ONCE_INIT;

static void init_call_cond(void){
    pthread_condattr_t attr;
    pthread_condattr_init(&attr);
    pthread_condattr_setclock(&attr,CLOCK_MONOTONIC);
    pthread_cond_init(&call_changed,&attr);
    pthread_condattr_destroy(&attr);
}
static void clear_call(Call *s){
    free(s->media);
    memset(s,0,sizeof *s);
}
static void wait_call(double deadline){
    struct timespec ts;
    ts.tv_sec=(time_t)deadline;
    ts.tv_nsec=(long)((deadline-ts.tv_sec)*1e9);
    pthread_cond_timedwait(&call_changed,&lock,&ts);
}
void call_abort(const char *room,const char *sid){
    pthread_once(&call_cond_once,init_call_cond);
    pthread_mutex_lock(&lock);
    for(size_t i=0;i<CALL_SLOTS;i++){
        Call *s=&calls[i];
        if(s->room[0]&&!strcmp(s->room,room)&&constant_equal(s->id,sid)&&!s->station_joined){
            clear_call(s);
            pthread_cond_broadcast(&call_changed);
            break;
        }
    }
    pthread_mutex_unlock(&lock);
}
int call_auth(Request *r,const char *room,const char *channel){
    if(!strcmp(channel,"station")){
        char key[65];
        return is_hex(r->device,64)&&room_key(room,key)&&constant_equal(r->device,key);
    }
    return !strcmp(channel,"call")&&!strcmp(r->client,"1")&&permitted(r->token,room,0,NULL);
}
static void append(Audio *a,const unsigned char *data,size_t n){
    if(!n)return;
    if(n>PCM_BUF){data+=n-PCM_BUF;n=PCM_BUF;}
    if(a->n+n>PCM_BUF){
        size_t drop=a->n+n-PCM_BUF;
        memmove(a->pcm,a->pcm+drop,a->n-drop);a->n-=drop;
    }
    memcpy(a->pcm+a->n,data,n);a->n+=n;
}
static size_t pop_audio(Audio *a,unsigned char *dst){
    size_t send_n=a->n>PCM_SEND?PCM_SEND:a->n;
    if(send_n){
        memcpy(dst,a->pcm,send_n);
        a->n-=send_n;
        if(a->n)memmove(a->pcm,a->pcm+send_n,a->n);
    }
    return send_n;
}
static Reply exchange_audio(Call *c,Request *r,int station){
    if(r->length<2)return message(400,"packet");
    size_t n=(size_t)r->body[0]*256+r->body[1];
    if(n%2||n>PCM_BUF||n+2!=r->length)return message(400,"pcm");
    MediaBuf *m=c->media;
    Audio *in=station?&m->from_board:&m->from_teacher;
    Audio *out=station?&m->from_teacher:&m->from_board;
    append(in,r->body+2,n);
    size_t send_n=out->n>PCM_SEND?PCM_SEND:out->n;
    size_t length=3+send_n;
    unsigned char *buf=malloc(length);
    if(!buf)return message(503,"busy");
    buf[0]=c->video?'V':'A';buf[1]=send_n>>8;buf[2]=send_n&255;
    pop_audio(out,buf+3);
    return (Reply){.code=200,.type="application/octet-stream",.data=buf,.length=length};
}
static Reply exchange_video(Call *c,Request *r,const char *room,int station){
    MediaBuf *m=c->media;
    if(station){
        if(!c->video)return message(200,"A");
        if(r->length>JPEG)return message(400,"image");
        if(r->length){
            memcpy(m->image,r->body,r->length);m->image_size=r->length;
            pthread_cond_broadcast(&call_changed);
        }
        return message(200,"V");
    }
    if(!c->video)return (Reply){.code=204,.type="image/jpeg",.data=NULL,.length=0};
    if(!m->image_size){
        double until=now()+1.0;
        while(now()<until&&c->room[0]&&!strcmp(c->room,room)&&constant_equal(r->epoch,c->id)&&c->video&&c->media&&!c->media->image_size){
            wait_call(until);
        }
        if(!c->room[0]||strcmp(c->room,room)||!constant_equal(r->epoch,c->id))return message(410,"not-ready");
        c->teacher_seen=now();
        m=c->media;
        if(!c->video||!m||!m->image_size)return (Reply){.code=204,.type="image/jpeg",.data=NULL,.length=0};
    }
    Reply res=bytes(200,"image/jpeg",m->image,m->image_size);
    if(res.code==200)m->image_size=0;
    return res;
}
// 信令负责协商连接，音视频数据走各自的交换路径，不能把信令成功视为媒体已接通。
static Reply exchange_signal(Call *c,Request *r,const char *room,int station){
    MediaBuf *m=c->media;
    SigBuf *dst=station?&m->sig_to_teacher:&m->sig_to_board;
    SigBuf *src=station?&m->sig_to_board:&m->sig_to_teacher;
    if(r->length>0){
        if(r->length>32768)return message(400,"signal");
        if(dst->n+r->length+1>SIG_BUF){dst->n=0;}
        memcpy(dst->data+dst->n,r->body,r->length);
        dst->n+=r->length;
        dst->data[dst->n++]='\n';
        pthread_cond_broadcast(&call_changed);
        return message(200,"ok");
    }
    if(!src->n){
        double until=now()+1.0;
        while(now()<until&&c->room[0]&&!strcmp(c->room,room)&&constant_equal(r->epoch,c->id)&&c->media&&!(station?c->media->sig_to_board.n:c->media->sig_to_teacher.n)){
            wait_call(until);
        }
        if(!c->room[0]||strcmp(c->room,room)||!constant_equal(r->epoch,c->id))return message(410,"not-ready");
        if(station)c->board_seen=now();else c->teacher_seen=now();
        m=c->media;
        if(!m)return (Reply){.code=204,.type="text/plain; charset=utf-8",.data=NULL,.length=0};
        src=station?&m->sig_to_board:&m->sig_to_teacher;
        if(!src->n)return (Reply){.code=204,.type="text/plain; charset=utf-8",.data=NULL,.length=0};
    }
    Reply res=bytes(200,"text/plain; charset=utf-8",src->data,src->n);
    if(res.code==200)src->n=0;
    return res;
}
// 生成当前会话可用的 ICE 配置。临时中继凭据不能当作长期账号配置保存。
static Reply build_ice_reply(void){
    char host[64]="",secret[128]="";int port=3478,tls_port=0;
    FILE *f=fopen("state/turn.conf","r");
    if(f){
        char line[256];
        while(fgets(line,sizeof line,f)){
            char *nl=strpbrk(line,"\r\n");if(nl)*nl=0;
            if(!strncmp(line,"host=",5))snprintf(host,sizeof host,"%.63s",line+5);
            else if(!strncmp(line,"port=",5))port=atoi(line+5);
            else if(!strncmp(line,"tls_port=",9))tls_port=atoi(line+9);
            else if(!strncmp(line,"secret=",7))snprintf(secret,sizeof secret,"%.127s",line+7);
        }
        fclose(f);
    }
    char json[1024];
    if(host[0]&&secret[0]&&port>0&&port<=65535&&!strpbrk(host,"\"\\ \t")&&!strpbrk(secret,"\"\\ \t")){
        char uname[64],b64[64];
        snprintf(uname,sizeof uname,"%lld:cb",(long long)time(NULL)+3600);
        unsigned char md[20];unsigned int md_len=0;
        if(HMAC(EVP_sha1(),secret,(int)strlen(secret),(const unsigned char *)uname,strlen(uname),md,&md_len)&&md_len==20){
            EVP_EncodeBlock((unsigned char *)b64,md,20);
            char tls_part[128]="";
            if(tls_port>0&&tls_port<=65535)snprintf(tls_part,sizeof tls_part,"\"turns:%s:%d?transport=tcp\",",host,tls_port);
            snprintf(json,sizeof json,
                "{\"iceServers\":["
                "{\"urls\":[\"stun:stun.miwifi.com:3478\",\"stun:stun.chat.bilibili.com:3478\",\"stun:stun.l.google.com:19302\"]},"
                "{\"urls\":[%s\"turn:%s:%d?transport=tcp\",\"turn:%s:%d?transport=udp\"],\"username\":\"%s\",\"credential\":\"%s\"}"
                "]}",tls_part,host,port,host,port,uname,b64);
            return bytes(200,"application/json; charset=utf-8",json,strlen(json));
        }
    }
    snprintf(json,sizeof json,
        "{\"iceServers\":[{\"urls\":[\"stun:stun.miwifi.com:3478\",\"stun:stun.chat.bilibili.com:3478\",\"stun:stun.l.google.com:19302\"]}]}");
    return bytes(200,"application/json; charset=utf-8",json,strlen(json));
}
static Reply exchange(Call *c,Request *r,int station){
    if(r->length<2)return message(400,"packet");
    size_t n=(size_t)r->body[0]*256+r->body[1];
    if(n%2||n>PCM_BUF||n+2>r->length)return message(400,"pcm");
    size_t img=r->length-2-n;
    if(img>JPEG||(img&&(!station||!c->video)))return message(400,"image");
    MediaBuf *m=c->media;
    Audio *in=station?&m->from_board:&m->from_teacher;
    Audio *out=station?&m->from_teacher:&m->from_board;
    append(in,r->body+2,n);
    if(img){memcpy(m->image,r->body+2+n,img);m->image_size=img;}
    size_t send_n=out->n>PCM_SEND?PCM_SEND:out->n;
    size_t deliver=station?0:m->image_size;
    size_t length=3+send_n+deliver;
    unsigned char *buf=malloc(length);
    if(!buf)return message(503,"busy");
    buf[0]=c->video?'V':'A';buf[1]=send_n>>8;buf[2]=send_n&255;
    pop_audio(out,buf+3);
    if(deliver){memcpy(buf+3+send_n,m->image,deliver);m->image_size=0;}
    return (Reply){.code=200,.type="application/octet-stream",.data=buf,.length=length};
}
static Reply action_locked(Request *r,const char *room,const char *channel,const char *action,char wake_sid[33],int *wake_video){
    Call *c=NULL,*empty=NULL;double t=now();
    int station=!strcmp(channel,"station");
    for(size_t i=0;i<CALL_SLOTS;i++){
        Call *s=&calls[i];
        if(s->room[0]){
            double board_limit=s->station_joined?12.0:18.0;
            if(t>s->deadline||t-s->board_seen>board_limit||(s->teacher[0]&&t-s->teacher_seen>12.0)){
                clear_call(s);
                pthread_cond_broadcast(&call_changed);
            }
        }
        if(!strcmp(s->room,room))c=s;
        if(!empty&&!s->room[0])empty=s;
    }
    if(station&&!strcmp(action,"arm")){
        if(r->length!=1||(r->body[0]!='A'&&r->body[0]!='V'))return message(400,"mode");
        if(c){
            if(c->teacher[0]){
                if(c->station_joined)return message(409,"busy");
                if(c->video&&r->body[0]!='V')return message(403,"camera-off");
                c->video_allowed=r->body[0]=='V';
                c->station_joined=1;c->board_seen=t;
                pthread_cond_broadcast(&call_changed);
                return message(200,c->id);
            }
            clear_call(c);
            pthread_cond_broadcast(&call_changed);
        }else{
            if(!empty)return message(409,"busy");
            c=empty;
        }
        strcpy(c->room,room);random_hex(c->id,16);
        c->board_seen=t;c->deadline=t+300;c->video_allowed=r->body[0]=='V';c->station_joined=1;
        pthread_cond_broadcast(&call_changed);
        return message(200,c->id);
    }
    if(!station&&!strcmp(action,"start")){
        if(r->length!=1||(r->body[0]!='A'&&r->body[0]!='V'))return message(400,"mode");
        if(c){
            if(c->teacher[0])return message(409,"busy");
            if(r->body[0]=='V'&&!c->video_allowed)return message(403,"camera-off");
            if(!c->media&&!(c->media=calloc(1,sizeof *c->media)))return message(503,"busy");
            strcpy(c->teacher,r->token);c->teacher_seen=t;c->deadline=t+3600;c->video=r->body[0]=='V';
            pthread_cond_broadcast(&call_changed);
            return message(200,c->id);
        }
        if(!empty)return message(409,"busy");
        MediaBuf *m=calloc(1,sizeof *m);
        if(!m)return message(503,"busy");
        c=empty;strcpy(c->room,room);random_hex(c->id,16);strcpy(c->teacher,r->token);
        c->video_allowed=1;c->video=r->body[0]=='V';c->station_joined=0;
        c->board_seen=t;c->teacher_seen=t;c->deadline=t+3600;c->media=m;
        strcpy(wake_sid,c->id);*wake_video=c->video;
        pthread_cond_broadcast(&call_changed);
        return message(200,c->id);
    }
    if(!c)return message(410,"not-ready");
    if(!constant_equal(r->epoch,c->id)||(!station&&!constant_equal(c->teacher,r->token)))return message(403,"session");
    if(!strcmp(action,"end")){clear_call(c);pthread_cond_broadcast(&call_changed);return message(200,"ended");}
    int is_media=!strcmp(action,"media"),is_audio=!strcmp(action,"audio"),is_video=!strcmp(action,"video"),is_signal=!strcmp(action,"signal");
    if(!is_media&&!is_audio&&!is_video&&!is_signal)return message(404,"route");
    if(station){
        c->station_joined=1;
        c->board_seen=t;
        if(!c->teacher[0]){
            c->deadline=t+300;
            if(is_video||is_signal)return message(200,"W");
            double until=t+1.2;
            while(now()<until&&c->room[0]&&!strcmp(c->room,room)&&constant_equal(r->epoch,c->id)&&!c->teacher[0]){
                wait_call(until);
            }
            if(!c->room[0]||strcmp(c->room,room)||!constant_equal(r->epoch,c->id))return message(410,"not-ready");
            t=now();c->board_seen=t;
            if(!c->teacher[0]){c->deadline=t+300;return message(200,"W");}
        }
    }else{
        c->teacher_seen=t;
    }
    if(!c->teacher[0])return message(200,"W");
    if(!permitted(c->teacher,c->room,0,NULL)){clear_call(c);pthread_cond_broadcast(&call_changed);return message(403,"revoked");}
    if(!c->media&&!(c->media=calloc(1,sizeof *c->media)))return message(503,"busy");
    if(is_audio)return exchange_audio(c,r,station);
    if(is_video)return exchange_video(c,r,room,station);
    if(is_signal)return exchange_signal(c,r,room,station);
    return exchange(c,r,station);
}
Reply call_request(Request *r,const char *room,const char *channel,const char *action){
    if(!call_auth(r,room,channel))return message(403,"denied");
    if(!strcmp(action,"ice"))return build_ice_reply();
    pthread_once(&call_cond_once,init_call_cond);
    char wake_sid[33]="";
    int wake_video=0;
    pthread_mutex_lock(&lock);
    Reply res=action_locked(r,room,channel,action,wake_sid,&wake_video);
    pthread_mutex_unlock(&lock);
    if(wake_sid[0]&&!room_start_call(room,wake_sid,wake_video)){
        call_abort(room,wake_sid);
        free(res.data);
        return message(410,"not-ready");
    }
    return res;
}
