#include "board.h"
#include <stdlib.h>
#include <string.h>

/* 16 kHz mono PCM16, up to 0.5 seconds queued per direction, one JPEG. */
#define PCM 16000
#define JPEG 60000
typedef struct { unsigned char pcm[PCM]; size_t n; } Audio;
typedef struct {
    char room[32], id[33], teacher[33];
    int video_allowed, video;
    double board_seen, teacher_seen, deadline;
    Audio from_board, from_teacher;
    unsigned char image[JPEG];
    size_t image_size;
} Call;
static Call calls[32];
static pthread_mutex_t lock=PTHREAD_MUTEX_INITIALIZER;

int call_auth(Request *r,const char *room,const char *channel){
    if(!strcmp(channel,"station")){
        char key[65];
        return is_hex(r->device,64)&&room_key(room,key)&&constant_equal(r->device,key);
    }
    return !strcmp(channel,"call")&&!strcmp(r->client,"1")&&permitted(r->token,room,0,NULL);
}
static void append(Audio *a,const unsigned char *data,size_t n){
    if(a->n+n>PCM){
        size_t drop=a->n+n-PCM;
        memmove(a->pcm,a->pcm+drop,a->n-drop);a->n-=drop;
    }
    memcpy(a->pcm+a->n,data,n);a->n+=n;
}
static Reply exchange(Call *c,Request *r,int station){
    if(r->length<2)return message(400,"packet");
    size_t n=(size_t)r->body[0]*256+r->body[1];
    if(n%2||n>PCM||n+2>r->length)return message(400,"pcm");
    size_t img=r->length-2-n;
    if(img>JPEG||(img&&(!station||!c->video)))return message(400,"image");
    Audio *in=station?&c->from_board:&c->from_teacher;
    Audio *out=station?&c->from_teacher:&c->from_board;
    append(in,r->body+2,n);
    if(img){memcpy(c->image,r->body+2+n,img);c->image_size=img;}
    size_t deliver=station?0:c->image_size;
    size_t length=3+out->n+deliver;
    unsigned char *buf=malloc(length);
    if(!buf)return message(503,"busy");
    buf[0]=c->video?'V':'A';buf[1]=out->n>>8;buf[2]=out->n&255;
    memcpy(buf+3,out->pcm,out->n);memcpy(buf+3+out->n,c->image,deliver);
    out->n=0;if(!station)c->image_size=0;
    return (Reply){.code=200,.type="application/octet-stream",.data=buf,.length=length};
}
static Reply action_locked(Request *r,const char *room,const char *channel,const char *action){
    Call *c=NULL,*empty=NULL;double t=now();
    int station=!strcmp(channel,"station");
    for(size_t i=0;i<32;i++){
        Call *s=&calls[i];
        if(s->room[0]&&(t>s->deadline||t-s->board_seen>6||(s->teacher[0]&&t-s->teacher_seen>6)))memset(s,0,sizeof *s);
        if(!strcmp(s->room,room))c=s;
        if(!empty&&!s->room[0])empty=s;
    }
    if(station&&!strcmp(action,"arm")){
        if(c||!empty)return message(409,"busy");
        if(r->length!=1||(r->body[0]!='A'&&r->body[0]!='V'))return message(400,"mode");
        c=empty;strcpy(c->room,room);random_hex(c->id,16);
        c->board_seen=t;c->deadline=t+300;c->video_allowed=r->body[0]=='V';
        return message(200,c->id);
    }
    if(!c)return message(410,"not-ready");
    if(!station&&!strcmp(action,"start")){
        if(c->teacher[0])return message(409,"busy");
        if(r->length!=1||(r->body[0]!='A'&&r->body[0]!='V'))return message(400,"mode");
        if(r->body[0]=='V'&&!c->video_allowed)return message(403,"camera-off");
        strcpy(c->teacher,r->token);c->teacher_seen=t;c->deadline=t+3600;c->video=r->body[0]=='V';
        return message(200,c->id);
    }
    if(!constant_equal(r->epoch,c->id)||(!station&&!constant_equal(c->teacher,r->token)))return message(403,"session");
    if(!strcmp(action,"end")){memset(c,0,sizeof *c);return message(200,"ended");}
    if(strcmp(action,"media"))return message(404,"route");
    if(station)c->board_seen=t;else c->teacher_seen=t;
    if(!c->teacher[0])return message(200,"W");
    if(!permitted(c->teacher,c->room,0,NULL)){memset(c,0,sizeof *c);return message(403,"revoked");}
    return exchange(c,r,station);
}
Reply call_request(Request *r,const char *room,const char *channel,const char *action){
    if(!call_auth(r,room,channel))return message(403,"denied");
    pthread_mutex_lock(&lock);
    Reply res=action_locked(r,room,channel,action);
    pthread_mutex_unlock(&lock);return res;
}
