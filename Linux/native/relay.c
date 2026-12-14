// 教室中转把教师请求与白板长轮询配对。任务被取走后仍需等待对应回执，不能把取走当成执行成功。
#include "board.h"
#include <ctype.h>
#include <stdlib.h>
#include <string.h>

typedef struct Job {
    char id[17], token[33], action[8], result[4096];
    char *frame;
    size_t frame_len;
    const unsigned char *body;
    size_t length;
    // taken 只说明设备取走了任务。code 非零才表示已完成、已取消或发生错误。
    int revision, taken, code;
    double expires;
    struct Job *next;
} Job;
typedef struct Classroom {
    char id[32], epoch[33], boot[33], kind[8], board_version[32];
    int revision, local_revision, planning, composer;
    double seen;
    char call_sid[33], call_jid[17], call_active_sid[33];
    char call_mode;
    double call_expires;
    Job *jobs;
    pthread_mutex_t lock;
    pthread_cond_t changed;
    struct Classroom *next;
} Classroom;
static Classroom *rooms;
static pthread_mutex_t room_lock=PTHREAD_MUTEX_INITIALIZER;

static Classroom *lookup(const char *id){
    pthread_mutex_lock(&room_lock);
    Classroom *c=rooms;
    while(c&&strcmp(c->id,id))c=c->next;
    if(!c && (c=calloc(1,sizeof *c))){
        strcpy(c->id,id);c->revision=1;pthread_mutex_init(&c->lock,NULL);
        pthread_condattr_t attr;pthread_condattr_init(&attr);pthread_condattr_setclock(&attr,CLOCK_MONOTONIC);
        pthread_cond_init(&c->changed,&attr);pthread_condattr_destroy(&attr);c->next=rooms;rooms=c;
    }
    pthread_mutex_unlock(&room_lock);return c;
}
static int plan_action(const char *action){return !strcmp(action,"plan")||!strcmp(action,"addtask");}
static int known_error(const char *s){
    const char *errors[]={"sound","voice","expired","plan-changed","volume-playback","storage","queue-full","past","remote-stopped","input-blocked","upload-expired","upload-changed"};
    for(size_t i=0;i<sizeof errors/sizeof errors[0];i++)if(!strcmp(s,errors[i]))return 1;
    return 0;
}
static int live(Classroom *c){return c->epoch[0]&&c->kind[0]&&now()-c->seen<8;}
static void state(Classroom *c,char out[64]){snprintf(out,64,"%s|%d",live(c)?c->kind:"offline",c->revision);}
int active_board_session(const char *room,const char *epoch){
    Classroom *c=lookup(room);
    if(!c||!is_hex(epoch,32))return 0;
    pthread_mutex_lock(&c->lock);
    int active=constant_equal(epoch,c->epoch)&&now()-c->seen<8;
    pthread_mutex_unlock(&c->lock);
    return active;
}
static void bump(Classroom *c){c->revision=c->revision>=999999999?1:c->revision+1;}
// 完成状态须在唤醒等待者前写入。等待者返回时会移除其持有的任务。
static void complete(Job *j,int code,const char *result){j->code=code;snprintf(j->result,sizeof j->result,"%s",result);}
static void clear(Classroom *c){
    c->epoch[0]=c->kind[0]=c->board_version[0]=0;
    c->composer=0;
    c->call_sid[0]=c->call_jid[0]=c->call_active_sid[0]=0;
    bump(c);
    for(Job *j=c->jobs;j;j=j->next)if(!j->code)complete(j,503,j->taken?"unconfirmed":"offline");
    pthread_cond_broadcast(&c->changed);
}
void revoke_board_session(const char *room){
    Classroom *c=lookup(room);
    if(!c)return;
    char sid[33]="";
    pthread_mutex_lock(&c->lock);
    strcpy(sid,c->call_active_sid);
    clear(c);
    pthread_mutex_unlock(&c->lock);
    if(sid[0])call_abort(room,sid);
}
// 区分设备报告的本地展示版本和教师看到的中转版本，重连后不能直接沿用旧操作。
static int set_state(Classroom *c,const char *input){
    char kind[8],revision[12],extra;
    if(sscanf(input,"%7[a-z]|%9[0-9]%c",kind,revision,&extra)!=2||revision[0]=='0')return 0;
    if(strcmp(kind,"idle")&&strcmp(kind,"text")&&strcmp(kind,"read")&&strcmp(kind,"photo")&&strcmp(kind,"audio"))return 0;
    int n=atoi(revision);
    if(strcmp(c->kind,kind)||c->local_revision!=n){strcpy(c->kind,kind);c->local_revision=n;bump(c);}
    c->seen=now();return 1;
}
static void wait_until(Classroom *c,double deadline){
    struct timespec t;t.tv_sec=(time_t)deadline;t.tv_nsec=(long)((deadline-t.tv_sec)*1e9);
    pthread_cond_timedwait(&c->changed,&c->lock,&t);
}
int room_start_call(const char *room,const char *sid,int video){
    Classroom *c=lookup(room);
    if(!c)return 0;
    pthread_mutex_lock(&c->lock);
    int ok=live(c)&&c->planning;
    if(ok){
        snprintf(c->call_sid,sizeof c->call_sid,"%s",sid);
        c->call_mode=video?'V':'A';
        c->call_expires=now()+12;
        pthread_cond_broadcast(&c->changed);
    }
    pthread_mutex_unlock(&c->lock);
    return ok;
}
static int is_hex_n(const char *s,size_t n){
    for(size_t i=0;i<n;i++){
        char ch=s[i];
        if(!((ch>='0'&&ch<='9')||(ch>='a'&&ch<='f')))return 0;
    }
    return 1;
}
// 2/3 为整帧，4/5 允许局部更新。调度和二进制回执必须识别相同的请求集合。
static int binary_preview(const Job *j){
    return !strcmp(j->action,"plan")&&j->length==17&&!memcmp(j->body,"hdframe",7)&&
        j->body[7]>='2'&&j->body[7]<='5'&&j->body[8]=='|'&&is_hex_n((const char*)j->body+9,8);
}
static int preview_job(const Job *j){
    return binary_preview(j)||(!strcmp(j->action,"plan")&&j->length==7&&!memcmp(j->body,"hdframe",7));
}

static int speech_packet(unsigned char op){return op=='C'||op=='E';}
static int stream_packet(unsigned char op){return speech_packet(op)||op=='M'||op=='U';}
/* Photo adjustments that may queue alongside live speech: 5-byte pan (P) or 1-byte zoom/reset/rotate (+/-/=/L/R). */
static int photo_adjustment(unsigned char op,size_t length){
    return (op=='P'&&length==5)||(length==1&&(op=='+'||op=='-'||op=='='||op=='L'||op=='R'));
}

// 预览帧可让位给交互或讲话包，普通展示指令仍须维持顺序。
static Job *next_device_job(Classroom *c){
    Job *first=NULL;
    double current=now();
    for(Job *j=c->jobs;j;j=j->next){
        if(j->code||j->taken||j->expires<=current)continue;
        if(!first)first=j;
        if(!preview_job(j)){
            if(!strcmp(j->action,"scene")&&j->length&&(j->body[0]=='M'||j->body[0]=='P'||speech_packet(j->body[0])))return j;
            break;
        }
    }
    return first;
}

// 设备租约标识一次连接。重连后抵达的旧轮询和回执不能改变新连接状态。
static Reply device(Request *r,Classroom *c,const char *action,char abort_sid[33]){
    char *body=(char*)r->body;
    int is_ack=!strcmp(action,"ack");
    int replyread=!strcmp(action,"replyread");
    if(r->length>(is_ack?2097216u:replyread?512u:180u)||(!is_ack&&strlen(body)!=r->length))return message(400,"size");
    if(!strcmp(action,"connect")){
        char *sep=strchr(body,'|');
        if(!sep||strlen(sep+1)!=8||strspn(sep+1,"0123456789")!=8)return message(400,"registration");
        *sep=0;if(!is_hex(body,32))return message(400,"registration");
        if(c->epoch[0]&&now()-c->seen<8&&strcmp(c->boot,body))return message(409,"room-occupied");
        clear(c);c->planning=!strcmp(r->features,"plan1");strcpy(c->boot,body);random_hex(c->epoch,16);c->seen=now();return message(200,c->epoch);
    }
    if(!constant_equal(r->epoch,c->epoch)||now()-c->seen>=8)return message(410,"reconnect");
    if(!strcmp(action,"chatclear"))return clear_conversation(r,c->id,"");
    if(!strcmp(action,"conversation"))return board_conversation(c->id,r);
    if(replyread)return mark_board_replies_read(r,c->id);
    if(!strcmp(action,"bye")){clear(c);return message(200,"closed");}
    if(!strcmp(action,"poll")){
        if(!set_state(c,body))return message(400,"state");
        c->composer=!strcmp(r->composer,"open")?2:!strcmp(r->composer,"closed")?1:0;
        if(r->board_version[0]>='0'&&r->board_version[0]<='9'&&
           strspn(r->board_version,"0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ._-")==strlen(r->board_version))
            snprintf(c->board_version,sizeof c->board_version,"%s",r->board_version);
        double until=now()+1.2;
        for(;;){
            if(!constant_equal(r->epoch,c->epoch))return message(410,"reconnect");
            if(c->call_sid[0]){
                if(c->call_expires<=now()){c->call_sid[0]=0;}
                else{
                    char payload[48];
                    int plen=snprintf(payload,sizeof payload,"call|%c|%s",c->call_mode,c->call_sid);
                    char jid[17];random_hex(jid,8);
                    char head[100];int n=snprintf(head,sizeof head,"%s|plan|%d|8000\n",jid,c->local_revision);
                    Reply res={.code=200,.type="application/octet-stream",.length=(size_t)(n+plen)};
                    res.data=malloc(res.length);if(!res.data)return message(503,"busy");
                    memcpy(res.data,head,n);memcpy(res.data+n,payload,plen);
                    strcpy(c->call_jid,jid);strcpy(c->call_active_sid,c->call_sid);
                    c->call_sid[0]=0;
                    return res;
                }
            }
            Job *j;
            while((j=next_device_job(c))){
                if(!permitted(j->token,c->id,0,NULL)){complete(j,403,"denied");pthread_cond_broadcast(&c->changed);continue;}
                int ms=(int)((j->expires-now())*1000);
                if(ms<1){complete(j,503,"expired");pthread_cond_broadcast(&c->changed);continue;}
                char head[100];int n=snprintf(head,sizeof head,"%s|%s|%d|%d\n",j->id,j->action,j->revision,ms);
                Reply res={.code=200,.type="application/octet-stream",.length=n+j->length};
                res.data=malloc(res.length);if(!res.data)return message(503,"busy");
                memcpy(res.data,head,n);memcpy(res.data+n,j->body,j->length);
                j->taken=1;return res;
            }
            if(!c->jobs&&!quiet_period(c->id)){
                Reply pending=claim_pending(c->id,c->local_revision);
                if(pending.code!=204)return pending;
            }
            if(now()>=until)return message(204,"");
            wait_until(c,until);
        }
    }
    if(is_ack){
        char *first=memchr(body,'|',r->length);
        char *second=first?memchr(first+1,'|',r->length-(size_t)(first+1-body)):NULL;
        if(!second)return message(400,"ack");
        *first++=0;*second++=0;
        if(!is_hex(body,16)||strlen(first)!=3||strspn(first,"0123456789")!=3)return message(400,"ack");
        size_t payload_len=r->length-(size_t)(second-body);
        if(c->call_jid[0]&&!strcmp(c->call_jid,body)){
            if(atoi(first)!=200)strcpy(abort_sid,c->call_active_sid);
            c->call_jid[0]=c->call_active_sid[0]=0;
            c->seen=now();
            return message(200,"ok");
        }
        for(Job *j=c->jobs;j;j=j->next)if(!strcmp(j->id,body)&&j->taken&&!j->code&&j->expires>now()){
            int code=atoi(first);char result[64];
            if(code==200&&plan_action(j->action)){
                if(binary_preview(j)){
                    if(!permitted(j->token,c->id,0,NULL)){
                        complete(j,403,"denied");pthread_cond_broadcast(&c->changed);break;
                    }
                    int ok_f3=payload_len>=7&&payload_len<=1572880u&&!memcmp(second,"F3|",3)&&(
                        (payload_len==7&&!memcmp(second,"F3|same",7))||
                        (payload_len==10&&!memcmp(second,"F3|stopped",10))||
                        (payload_len>12&&is_hex_n(second+3,8)&&second[11]=='|')
                    );
                    if(!ok_f3)return message(400,"frame");
                    j->frame=malloc(payload_len);
                    if(j->frame){memcpy(j->frame,second,payload_len);j->frame_len=payload_len;}
                    complete(j,j->frame?200:503,j->frame?"ok":"busy");
                    c->seen=now();pthread_cond_broadcast(&c->changed);break;
                }
                if(memchr(second,0,payload_len))return message(400,"ack");
                int hd=!strcmp(j->action,"plan")&&j->length==7&&!memcmp(j->body,"hdframe",7);
                int desktop=hd||(!strcmp(j->action,"plan")&&j->length==7&&!memcmp(j->body,"desktop",7));
                if(desktop||(!strcmp(j->action,"plan")&&j->length==7&&!memcmp(j->body,"display",7))){
                    if(desktop&&!permitted(j->token,c->id,0,NULL)){
                        complete(j,403,"denied");pthread_cond_broadcast(&c->changed);break;
                    }
                    if(strncmp(second,desktop?"F2|":"F1|",3)||payload_len>(hd?2097155u:240003u))return message(400,"frame");
                    j->frame=strdup(second);complete(j,j->frame?200:503,j->frame?"ok":"busy");
                    c->seen=now();pthread_cond_broadcast(&c->changed);break;
                }
                int audmon=!strcmp(j->action,"plan")&&j->length==8&&!memcmp(j->body,"audmon|",7)&&(j->body[7]>='0'&&j->body[7]<='3');
                if(audmon){
                    if(!permitted(j->token,c->id,0,NULL)){
                        complete(j,403,"denied");pthread_cond_broadcast(&c->changed);break;
                    }
                    if(strncmp(second,"A1|",3)||payload_len>65536u)return message(400,"audio");
                    j->frame=strdup(second);complete(j,j->frame?200:503,j->frame?"ok":"busy");
                    c->seen=now();pthread_cond_broadcast(&c->changed);break;
                }
                if(!strcmp(j->action,"plan")&&(j->length==9||(j->length>10&&j->body[9]=='|'))&&!memcmp(j->body,"receipts2",9)){
                    if(payload_len<5||payload_len>112000u||strncmp(second,"H2|",3))return message(400,"history");
                    j->frame=malloc(payload_len);
                    if(j->frame){memcpy(j->frame,second,payload_len);j->frame_len=payload_len;}
                    complete(j,j->frame?200:503,j->frame?"ok":"busy");
                    c->seen=now();pthread_cond_broadcast(&c->changed);break;
                }
                int lan=!strcmp(j->action,"plan")&&j->length==4&&!memcmp(j->body,"lan1",4);
                if(lan&&(!permitted(j->token,c->id,0,NULL)||quiet_period(c->id))){
                    complete(j,403,"denied");pthread_cond_broadcast(&c->changed);break;
                }
                int history=!strcmp(j->action,"plan")&&j->length==8&&!memcmp(j->body,"receipts",8);
                int diag=!strcmp(j->action,"plan")&&j->length==4&&!memcmp(j->body,"diag",4);
                if(strncmp(second,lan?"L1|":diag?"D1|":history?"H1|":"B1|",3)||payload_len>=sizeof j->result)return message(400,"plan");
                c->seen=now();complete(j,200,second);pthread_cond_broadcast(&c->changed);break;
            }
            if(memchr(second,0,payload_len))return message(400,"ack");
            if(code==200&&!strcmp(j->action,"scene")&&j->length&&j->body[0]=='U'){
                if(payload_len<4||(strncmp(second,"U1|",3)&&strncmp(second,"U2|",3)))return message(400,"upload");
                size_t digits=strspn(second+3,"0123456789");
                if(!digits||digits>8)return message(400,"upload");
                char *suffix=second+3+digits;
                if(*suffix){
                    if(second[1]!='2'||*suffix!='|'||!set_state(c,suffix+1))return message(400,"upload");
                    *suffix=0;
                }
                c->seen=now();complete(j,200,second);pthread_cond_broadcast(&c->changed);break;
            }
            if(code==200){if(!set_state(c,second))return message(400,"state");state(c,result);}
            else{
                if(code!=400&&code!=403&&code!=409&&code!=413&&code!=415&&code!=503)return message(400,"ack");
                snprintf(result,sizeof result,"%s",known_error(second)?second:"rejected");
            }
            complete(j,code,result);pthread_cond_broadcast(&c->changed);break;
        }
        return message(200,"ok");
    }
    return message(404,"route");
}
// 任务对象位于发起请求的线程栈上。等待结束后必须在锁内摘链，再将响应交还 HTTP 层。
static Reply phone(Request *r,Classroom *c,const char *action){
    char status[64];state(c,status);
    if(!strcmp(action,"status"))return message(200,status);
    if(!strcmp(action,"replywindow")){
        if(r->length)return message(400,"replywindow");
        if(!live(c))return message(200,"offline");
        return message(200,c->composer==2?"open":c->composer==1?"closed":"unknown");
    }
    /* 返回当前教室在线白板最近上报的版本号，供控制端“关于”页面展示。 */
    if(!strcmp(action,"boardversion")){
        if(r->length)return message(400,"boardversion");
        if(!live(c))return message(200,"offline");
        return message(200,c->board_version[0]?c->board_version:"unknown");
    }
    if(!strcmp(action,"previewquality"))return message(200,"original1");
    int hide=!strcmp(action,"hide"),text=!strcmp(action,"text")||!strcmp(action,"readn")||!strcmp(action,"read");
    int planning=plan_action(action);
    int scene=!strcmp(action,"scene");
    unsigned char op=scene&&r->length?r->body[0]:0;
    int packet=stream_packet(op);
    if(!planning&&!scene&&!hide&&!text&&strcmp(action,"photo")&&strcmp(action,"audio"))return message(404,"route");
    if(!live(c))return message(503,"offline");
    if(planning&&!c->planning)return message(503,"upgrade-board");
    if(!strcmp(action,"plan")&&r->length>100)return message(413,"size");
    if(!strcmp(action,"plan")&&r->length>=5&&!memcmp(r->body,"call|",5))return message(400,"plan");
    if(scene&&r->length&&*r->body=='M'&&r->length>1024)return message(413,"size");
    if(scene&&r->length&&*r->body=='U'&&r->length>256u*1024+27)return message(413,"size");
    if(hide?r->length>0:(!r->length||r->length>(text?4000u:MEDIA_LIMIT)))return message(413,"size");
    if(text&&memchr(r->body,0,r->length))return message(400,"text");
    char expected[16];snprintf(expected,sizeof expected,"%d",c->revision);
    if(!packet&&!planning&&!hide&&strcmp(expected,r->rev))return message(409,"changed");
    Job **tail=&c->jobs;
    for(;*tail;tail=&(*tail)->next){
        Job *prev=*tail;
        if(prev->code||planning||plan_action(prev->action))continue;
        unsigned char prior=!strcmp(prev->action,"scene")&&prev->length?prev->body[0]:0;
        if(packet&&stream_packet(prior))continue;
        /* Audio packets use a session ID independent of the photo revision.
           Keep display changes exclusive, but let audio queue during a drag. */
        if((speech_packet(op)&&photo_adjustment(prior,prev->length))||
           (photo_adjustment(op,r->length)&&speech_packet(prior)))continue;
        if(!hide)return message(409,"changed");
        if(!prev->taken)complete(prev,409,"cancelled");
    }
    // 交互输入只保留短时间，防止恢复连接时集中执行积压点击。其他任务保持原期限。
    double lifetime=op=='M'?3:(r->length>1048576?90:8);
    Job j={.body=r->body,.length=r->length,.revision=c->local_revision,.expires=now()+lifetime};
    strcpy(j.action,action);strcpy(j.token,r->token);random_hex(j.id,8);*tail=&j;
    if(!planning&&!packet)bump(c);
    pthread_cond_broadcast(&c->changed);
    while(!j.code&&now()<j.expires)wait_until(c,j.expires);
    if(!j.code)complete(&j,503,j.taken?"unconfirmed":"expired");
    Job **node=&c->jobs;while(*node!=&j)node=&(*node)->next;*node=j.next;
    Reply answer=(j.frame&&j.frame_len)?bytes(j.code,"application/octet-stream",j.frame,j.frame_len):message(j.code,j.frame?j.frame:j.result);
    free(j.frame);return answer;
}
// 教师和设备从不同路径进入同一教室，先区分调用方，再解释版本字段和任务正文。
Reply room_request(Request *r,const char *id,const char *channel,const char *action){
    int board=!strcmp(channel,"board");
    int later=!strcmp(channel,"later");
    if(!board&&!later&&strcmp(channel,"api"))return message(404,"route");
    if(!board&&(strcmp(r->client,"1")||!permitted(r->token,id,0,NULL)))return message(403,"account");
    Request details;
    if(!strcmp(channel,"api")&&!strcmp(action,"uploadfeatures")){
        if(r->length)return message(400,"upload");
        details=*r;details.body=(unsigned char *)"upload1";details.length=7;
        r=&details;action="plan";
    }
    if(!strcmp(channel,"api")&&!strcmp(action,"receiptdetails")){
        if(r->length)return message(400,"history");
        details=*r;details.body=(unsigned char *)"receipts2";details.length=9;
        r=&details;action="plan";
    }
    if(!board&&!strcmp(action,"readn")&&(r->length<2||r->length>4000||r->body[0]<'0'||r->body[0]>'9'||memchr(r->body,0,r->length)))return message(400,"repeat");
    if(later){
        if(strcmp(action,"text")&&strcmp(action,"readn")&&strcmp(action,"read")&&strcmp(action,"photo")&&strcmp(action,"audio"))return message(400,"type");
        if(strcmp(r->rev,"60")&&strcmp(r->rev,"600")&&strcmp(r->rev,"3600")&&strcmp(r->rev,"86400"))return message(400,"expiry");
        return defer_message(r,id,action,atoi(r->rev));
    }
    if(!board&&!strcmp(action,"quiet"))return quiet_setting(r,id);
    if(!board&&((!strcmp(action,"scene")&&r->length&&(r->body[0]=='Q'||r->body[0]=='U'))||!strcmp(action,"text")||!strcmp(action,"readn")||!strcmp(action,"read")||!strcmp(action,"photo")||!strcmp(action,"audio"))&&quiet_period(id))return message(409,"quiet");
    if(!board&&!strcmp(action,"plan")&&r->length==4&&!memcmp(r->body,"lan1",4)&&quiet_period(id))return message(409,"quiet");
    char secret[65];if(!room_key(id,secret))return message(404,"room");
    if(board&&!constant_equal(secret,r->device))return message(403,"denied");
    Classroom *c=lookup(id);if(!c)return message(503,"busy");
    char abort_sid[33]="";
    pthread_mutex_lock(&c->lock);
    Reply reply=board?device(r,c,action,abort_sid):phone(r,c,action);
    pthread_mutex_unlock(&c->lock);
    if(board&&!strcmp(action,"poll")&&(reply.code==200||reply.code==204)){
        int blocked=room_message_blocked(id);
        size_t pos=0;
        if(blocked>=0)pos+=(size_t)snprintf(reply.extra,sizeof reply.extra,"X-Board-Messaging: %s\r\n",blocked?"blocked":"allowed");
        /* 附带内存缓存的最新白板更新包 SHA-256，在线白板收到后会在空闲时自动静默更新。 */
        char rhash[65];
        if(pos<sizeof reply.extra-90&&receiver_release_hash(rhash))
            snprintf(reply.extra+pos,sizeof reply.extra-pos,"X-Board-Release: %s\r\n",rhash);
    }
    if(abort_sid[0])call_abort(id,abort_sid);
    return reply;
}
