// 每轮学校连接绑定一个 generation。旧线程退出或网络回调延迟时，不能把旧教室的结果交给新窗口。
/* Authenticated HTTPS calls to one configured classroom. No incoming public port. */
extern H WinHttpOpen(const W *,U,const W *,const W *,U);
extern H WinHttpConnect(H,const W *,unsigned short,U);
extern H WinHttpOpenRequest(H,const W *,const W *,const W *,const W *,const W **,U);
extern int WinHttpSetTimeouts(H,int,int,int,int);
extern int WinHttpSetOption(H,U,void *,U);
extern int WinHttpSendRequest(H,const W *,U,void *,U,U,UP);
extern int WinHttpReceiveResponse(H,void *);
extern int WinHttpQueryHeaders(H,U,const W *,void *,U *,U *);
extern int WinHttpReadData(H,void *,U,U *);
extern int WinHttpCloseHandle(H);
extern U GetModuleFileNameW(H,W *,U);
extern U GetPrivateProfileStringW(const W *,const W *,const W *,W *,U,const W *);
extern int PostMessageW(H,U,UP,IP);
extern int wcscmp(const W *,const W *);
extern void *memmove(void *,const void *,size_t);
extern void *realloc(void *,size_t);
#define CLOUD_UPDATE 0x8042
#define CLOUD_MESSAGE_POLICY 0x8047
#define CLOUD_TEACHER_REPLIES 0x8048
#define CLOUD_COMPOSER_VISIBLE 0x8049
#define CLOUD_CHAT_READ 0x8059
#define CLOUD_CHAT_CLEAR 0x805a
#define CLOUD_CHAT_PAGE 0x805b
#define CLOUD_RELEASE_HASH 0x805c
typedef struct {const char *rows;int legacy;const char *page;} ChatFeed;
typedef struct {char ids[512];unsigned count;} ChatReceipts;
typedef struct {
    U generation;
    int updateOffset,messageBlocked;
    char host[40],room[32],key[65],boot[33],epoch[33],seenRelease[65];
    W whost[40];
    H session,connection;
    unsigned short port;
} CloudClient;
static H cloudButton;
static int cloudStatus;
static int ishexstr(const char *s,int n){
    if((int)strlen(s)!=n)return 0;
    for(int i=0;i<n;i++)if(!((s[i]>='0'&&s[i]<='9')||(s[i]>='a'&&s[i]<='f')))return 0;
    return 1;
}
static int ini_ascii(const W *path,const W *field,char *out,int capacity){
    W w[100];U n=GetPrivateProfileStringW(L"server",field,L"",w,100,path);
    if(!n||n>=(U)capacity)return 0;
    for(U i=0;i<n;i++){if(w[i]<33||w[i]>126)return 0;out[i]=(char)w[i];}out[n]=0;return 1;
}
static int read_board_login(CloudClient *);
static int cloud_host_valid(const char *host){
    const char *ip=host;
    for(int i=0;i<4;i++){
        unsigned value=0,count=0;
        while(*ip>='0'&&*ip<='9'){value=value*10+(unsigned)(*ip++-'0');count++;}
        if(!count||count>3||value>255)return 0;
        if(i==3){if(*ip)return 0;}else if(*ip++!='.')return 0;
    }
    return 1;
}
static int config(CloudClient *c){
    int enrolled=read_board_login(c);if(enrolled)return enrolled>0;
    W path[1024];U n=GetModuleFileNameW(0,path,1024);
    if(!n||n>=990)return 0;
    while(n&&path[n-1]!='\\'&&path[n-1]!='/')n--;
    const W *name=L"ClassBoard-server.ini";while(*name)path[n++]=*name++;path[n]=0;
    if(!ini_ascii(path,L"Host",c->host,40)||!ini_ascii(path,L"Room",c->room,32)||!ini_ascii(path,L"BoardKey",c->key,65)||!ishexstr(c->key,64))return 0;
    if(!cloud_host_valid(c->host))return 0;
    for(int i=0;c->room[i];i++)if(!(c->room[i]>='a'&&c->room[i]<='z')&&!(c->room[i]>='0'&&c->room[i]<='9')&&c->room[i]!='-')return 0;
    W portText[12];U count=GetPrivateProfileStringW(L"server",L"Port",L"443",portText,12,path);
    if(count<1||count>5)return 0;
    unsigned port=0;
    for(U i=0;i<count;i++){if(portText[i]<'0'||portText[i]>'9')return 0;port=port*10+(unsigned)(portText[i]-'0');}
    if(!port||port>65535)return 0;
    c->port=(unsigned short)port;wide(c->host,c->whost,40);return 1;
}
// bodyLen 是实际字节数，图片和音频允许内含零字节。响应缓冲由调用方释放。
static int cloud_call_n(CloudClient *c,const char *action,const void *body,int bodyLen,int limit,unsigned char **out,int *size){
    *out=0;*size=0;
    char path[92],headers[360];W wh[360],wp[92];
    sprintf(path,"/b/%s/board/%s",c->room,action);wide(path,wp,92);
    const char *ctype=(!strcmp(action,"ack")||!strcmp(action,"eventimage"))?"application/octet-stream":"text/plain";
    sprintf(headers,"X-Board-Features: plan1\r\nX-Device-Key: %s\r\nX-Device-Session: %s\r\nContent-Type: %s\r\n",c->key,c->epoch,ctype);
#ifdef CB_VERSION
    /* 轮询时上报白板当前版本号，供控制端在“关于”页面展示。 */
    if(!strcmp(action,"poll"))sprintf(headers+strlen(headers),"X-Board-Version: %s\r\n",CB_VERSION);
#endif
    if(!strcmp(action,"download")||!strcmp(action,"asrdownload")||!strcmp(action,"fileget"))
        sprintf(headers+strlen(headers),"X-Board-Revision: %d\r\n",c->updateOffset);
    if(!strcmp(action,"poll")){
        int visible=SendMessageW(home,CLOUD_COMPOSER_VISIBLE,c->generation,0)!=0;
        sprintf(headers+strlen(headers),"X-Board-Composer: %s\r\n",visible?"open":"closed");
    }
    wide(headers,wh,360);
    H request=WinHttpOpenRequest(c->connection,L"POST",wp,0,0,0,0x00800000);
    if(!request)return 0;
    U never=0,code=0,sz=4,n=(U)bodyLen;
    int ok=WinHttpSetOption(request,88,&never,4)&&WinHttpSendRequest(request,wh,(U)-1,(void *)body,n,n,0)&&WinHttpReceiveResponse(request,0)
        &&WinHttpQueryHeaders(request,0x20000013,0,&code,&sz,0);
    if(ok&&(code==200||code==204)&&!strcmp(action,"poll")){
        W policy[24]={0};U size=sizeof policy;
        if(WinHttpQueryHeaders(request,65535,L"X-Board-Messaging",policy,&size,0)){
            int blocked=!wcscmp(policy,L"blocked"),allowed=!wcscmp(policy,L"allowed");
            if(blocked||allowed){
                c->messageBlocked=blocked;
                SendMessageW(home,CLOUD_MESSAGE_POLICY,c->generation,blocked);
            }
        }
        /* 读取服务端推送的最新白板更新包哈希，变化时通知主线程在空闲时自动更新重启。 */
        W relW[80]={0};U relSz=sizeof relW;
        if(WinHttpQueryHeaders(request,65535,L"X-Board-Release",relW,&relSz,0)){
            char rel[65]={0};int valid=1;
            for(int i=0;i<64;i++){
                if(relW[i]<33||relW[i]>126){valid=0;break;}
                rel[i]=(char)relW[i];
            }
            if(valid&&relW[64]==0&&ishexstr(rel,64)&&strcmp(c->seenRelease,rel)){
                memcpy(c->seenRelease,rel,65);
                SendMessageW(home,CLOUD_RELEASE_HASH,c->generation,(IP)c->seenRelease);
            }
        }
    }
    if(ok&&code==200){
        int cap=(limit<4096||!strcmp(action,"fileget"))?limit+1:4096;
        unsigned char *buf=malloc(cap);
        ok=buf!=0;int used=0;
        while(ok){
            if(used==cap-1){
                if(cap==limit+1){
                    unsigned char extra;U got=0;ok=WinHttpReadData(request,&extra,1,&got)&&!got;break;
                }
                int next=cap*2;if(next>limit+1)next=limit+1;
                unsigned char *larger=realloc(buf,next);if(!larger){ok=0;break;}buf=larger;cap=next;
            }
            U got=0;
            if(!WinHttpReadData(request,buf+used,(U)(cap-1-used),&got)){ok=0;break;}
            if(!got)break;
            used+=(int)got;
        }
        if(ok){buf[used]=0;*out=buf;*size=used;}else free(buf);
    }
    WinHttpCloseHandle(request);return ok?(int)code:0;
}
static int cloud_call(CloudClient *c,const char *action,const char *body,int limit,unsigned char **out,int *size){
    return cloud_call_n(c,action,body,(int)strlen(body),limit,out,size);
}
#include "cloud_files.h"

// 先拆分指令头，再按剩余长度交付二进制内容。回执携带同一任务编号以匹配等待中的教师请求。
static int cloud_apply(CloudClient *c,unsigned char *buf,int size,uint64_t began,char *ack){
    int line=0;while(line<size&&line<80&&buf[line]!='\n')line++;
    if(line>=size||line>=80)return 0;
    buf[line]=0;char *fields[4]={(char *)buf,0,0,0};
    for(int i=1;i<4;i++){char *p=strchr(fields[i-1],'|');if(!p)return 0;*p=0;fields[i]=p+1;}
    Command cmd={0};int ttl=0;
    if(!ishexstr(fields[0],16)||!decimal(fields[2],&cmd.revision)||!decimal(fields[3],&ttl)||ttl<1||ttl>120000)return 0;
    if(!strcmp(fields[1],"hide"))cmd.action=A_HIDE;else if(!strcmp(fields[1],"read"))cmd.action=A_READ;
    else if(!strcmp(fields[1],"text"))cmd.action=A_TEXT;else if(!strcmp(fields[1],"photo"))cmd.action=A_PHOTO;
    else if(!strcmp(fields[1],"audio"))cmd.action=A_AUDIO;else if(!strcmp(fields[1],"plan"))cmd.action=A_PLAN;
    else if(!strcmp(fields[1],"readn"))cmd.action=A_READN;
    else if(!strcmp(fields[1],"scene"))cmd.action=A_SCENE;
    else if(!strcmp(fields[1],"addtask"))cmd.action=A_ADDTASK;else return 0;
    cmd.data=buf+line+1;cmd.size=size-line-1;cmd.cloudLease=c->generation;cmd.deadline=began+(U)ttl;
    int w=0,h=0,ok=cmd.action==A_HIDE?cmd.size==0:cmd.size>0;
    if(cmd.action==A_TEXT||cmd.action==A_READ)ok=ok&&cmd.size<=4000&&(int)strlen((char*)cmd.data)==cmd.size;
    if(cmd.action==A_PHOTO)ok=ok&&jpeg_size(cmd.data,cmd.size,&w,&h);
    if(cmd.action==A_AUDIO)ok=ok&&valid_audio(cmd.data,cmd.size);
    if(cmd.action==A_PLAN&&cmd.size==4&&bytes_eq(cmd.data,"lan1",4)){
        char offer[300]="";
        int code=c->generation==__atomic_load_n(&cloudGeneration,__ATOMIC_ACQUIRE)&&GetTickCount64()<cmd.deadline?
            lan_issue(offer,c->generation):503;
        return sprintf(ack,"%s|%d|%s",fields[0],code,offer);
    }
    int status=ok?dispatch(&cmd):415;
    int hlen=sprintf(ack,"%s|%d|",fields[0],status);
    if(cmd.details&&cmd.detailsLen>0){
        if(hlen+cmd.detailsLen>2097216){free(cmd.details);return 0;}
        memcpy(ack+hlen,cmd.details,(size_t)cmd.detailsLen);
        int total=hlen+cmd.detailsLen;free(cmd.details);return total;
    }
    if(status==200&&cmd.action==A_SCENE&&cmd.size&&cmd.data[0]=='U'&&!strncmp(cmd.result,"U2|",3)){
        Command state={.action=A_STATUS};
        if(dispatch(&state)==200)return hlen+sprintf(ack+hlen,"%s|%s",cmd.result,state.result);
    }
    const char *res=cmd.details?cmd.details:cmd.result;
    int rlen=(int)strlen(res);
    if(hlen+rlen>2097216){free(cmd.details);return 0;}
    memcpy(ack+hlen,res,(size_t)rlen);
    free(cmd.details);return hlen+rlen;
}
// 设备轮询、发件与已读回执共用租约。历史页请求带上当前翻页位置，避免延迟响应覆盖新页。
static U cloud_thread(void *arg){
    CloudClient *c=arg;int last=-1,retryStep=0;char *ackBuf=0;
    while(c->generation==__atomic_load_n(&cloudGeneration,__ATOMIC_ACQUIRE)){
        int connected=0;unsigned char *data=0;int len=0;
        c->epoch[0]=0;
        c->session=WinHttpOpen(L"ClassBoard/2.0",4,0,0,0);
        if(c->session){
            WinHttpSetTimeouts(c->session,5000,5000,15000,90000);
            c->connection=WinHttpConnect(c->session,c->whost,c->port,0);
        }
        char registration[48];sprintf(registration,"%s|%s",c->boot,pairPin);
        int code=c->connection?cloud_call(c,"connect",registration,100,&data,&len):0;
        if(code==200&&data&&ishexstr((char *)data,32)){memcpy(c->epoch,data,33);connected=1;}free(data);
        if(connected)start_file_receiver(c);
        uint64_t repliesAt=0;int legacyChat=0,pagedChat=1;
        while(connected&&c->generation==__atomic_load_n(&cloudGeneration,__ATOMIC_ACQUIRE)){
            BoardEvent event={0};
            event.wire[1]=(char)c->messageBlocked;
            while(SendMessageW(home,APP_OUTBOX,c->generation,(IP)&event)){
                int feedback=event.wire[33]==1;
                if(feedback)memmove(event.wire+33,event.wire+34,strlen(event.wire+34)+1);
                code=cloud_call(c,feedback?"taskfeedback":"event",event.wire,48,&data,&len);
                free(data);data=0;
                if(feedback&&code==404){
                    code=cloud_call(c,"event",event.wire,48,&data,&len);
                    free(data);data=0;
                }
                if(code==423){
                    c->messageBlocked=1;
                    SendMessageW(home,CLOUD_MESSAGE_POLICY,c->generation,1);
                }
                if(code!=200)break;
                if(!SendMessageW(home,APP_OUTBOX,c->generation,(IP)&event))break;
                event.wire[0]=0;
                event.wire[1]=(char)c->messageBlocked;
            }
            uint64_t tick=GetTickCount64();
            if(tick>=repliesAt){
                repliesAt=tick+2400;
                if(!legacyChat){
                    char cursor[40]={0};
                    if(SendMessageW(home,CLOUD_CHAT_CLEAR,c->generation,(IP)cursor)){
                        code=cloud_call(c,"chatclear",cursor,32,&data,&len);
                        cursor[0]=(code==200&&len==7&&bytes_eq(data,"cleared",7))?'Y':'N';
                        free(data);data=0;
                        SendMessageW(home,CLOUD_CHAT_CLEAR,c->generation,(IP)cursor);
                    }
                    ChatReceipts receipt={0};
                    SendMessageW(home,CLOUD_CHAT_READ,c->generation,(IP)&receipt);
                    if(receipt.count){
                        code=cloud_call(c,"replyread",receipt.ids,32,&data,&len);
                        if(code==200)SendMessageW(home,CLOUD_CHAT_READ,c->generation,(IP)&receipt);
                        free(data);data=0;
                    }
                }
                if(SendMessageW(home,CLOUD_COMPOSER_VISIBLE,c->generation,0)){
                    char page[48]="";
                    if(!legacyChat&&pagedChat)SendMessageW(home,CLOUD_CHAT_PAGE,c->generation,(IP)page);
                    code=cloud_call(c,legacyChat?"replies":"conversation",page,32768,&data,&len);
                    if(code==400&&page[0]){
                        pagedChat=0;page[0]=0;free(data);data=0;
                        code=cloud_call(c,"conversation","",32768,&data,&len);
                    }
                    if(code==404&&!legacyChat){
                        legacyChat=1;
                        free(data);data=0;
                        code=cloud_call(c,"replies","",16384,&data,&len);
                    }
                    if(code==200){
                        ChatFeed feed={(const char *)data,legacyChat,legacyChat?"":page};
                        SendMessageW(home,CLOUD_TEACHER_REPLIES,c->generation,(IP)&feed);
                    }else if(code==404){
                        SendMessageW(home,CLOUD_TEACHER_REPLIES,c->generation,0);
                        repliesAt=tick+60000;
                    }
                    free(data);data=0;
                }
            }
            Command state={0};state.action=A_STATUS;if(dispatch(&state)!=200)break;
            uint64_t began=GetTickCount64();data=0;
            code=cloud_call(c,"poll",state.result,LIMIT_DATA+100,&data,&len);
            if(code!=204&&code!=200){free(data);break;}
            if(last!=1){PostMessageW(home,CLOUD_UPDATE,c->generation,1);last=1;}
            if(code==200){
                /* 复用单块回执缓冲，避免每次指令/预览帧都反复申请释放 2 MiB 内存。 */
                if(!ackBuf)ackBuf=malloc(2097216);
                int ackLen=ackBuf?cloud_apply(c,data,len,began,ackBuf):0;free(data);
                if(ackLen<=0)break;
                code=cloud_call_n(c,"ack",ackBuf,ackLen,48,&data,&len);free(data);if(code!=200)break;
            }
            retryStep=0;
        }
        lan_reset(c->generation);
        if(c->epoch[0]&&c->generation!=__atomic_load_n(&cloudGeneration,__ATOMIC_ACQUIRE)){
            cloud_call(c,"bye","",64,&data,&len);free(data);
        }
        if(c->connection){WinHttpCloseHandle(c->connection);c->connection=0;}
        if(c->session){WinHttpCloseHandle(c->session);c->session=0;}
        int status=code==403?3:code==409?4:2;
        if(last!=status){PostMessageW(home,CLOUD_UPDATE,c->generation,status);last=status;}
        /* 断线重连按 3s -> 6s -> 12s -> 20s 指数退避，连上后立即归零。 */
        static const int waitTicks[]={15,30,60,100};
        int ticks=waitTicks[retryStep<4?retryStep:3];
        if(retryStep<3)retryStep++;
        for(int i=0;i<ticks&&c->generation==__atomic_load_n(&cloudGeneration,__ATOMIC_ACQUIRE);i++)Sleep(200);
    }
    free(ackBuf);
    free(c);return 0;
}
static void toggle_cloud(void){
    if(cloudGeneration&1){
        __atomic_add_fetch(&cloudGeneration,1,__ATOMIC_RELEASE);cloudStatus=0;
        SetWindowTextW(cloudButton,L"连接我的服务器");
    }else{
        CloudClient *c=malloc(sizeof(*c));if(!c)return;memset(c,0,sizeof(*c));
        if(!config(c)){free(c);MessageBoxW(home,L"请先用白板账号登录学校服务器。",L"服务器配置",0x40);return;}
        unsigned char random[16];if(BCryptGenRandom(0,random,16,2)<0){free(c);return;}
        for(int i=0;i<16;i++)sprintf(c->boot+2*i,"%02x",random[i]);
        if(c->port==443)sprintf(cloudAddress,"https://%s/b/%s",c->host,c->room);
        else sprintf(cloudAddress,"https://%s:%u/b/%s",c->host,(unsigned)c->port,c->room);
        c->generation=__atomic_add_fetch(&cloudGeneration,1,__ATOMIC_RELEASE);
        H thread=CreateThread(0,0,cloud_thread,c,0,0);
        if(!thread){__atomic_add_fetch(&cloudGeneration,1,__ATOMIC_RELEASE);free(c);return;}
        CloseHandle(thread);cloudStatus=0;SetWindowTextW(cloudButton,L"断开服务器");
    }
    update_address();InvalidateRect(home,0,0);
    if(messageWindow)InvalidateRect(messageWindow,0,0);
}
