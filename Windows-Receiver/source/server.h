// 本地 HTTP 服务把配对控制和授权直连转换成白板命令。解析正文前按操作类型限制允许的长度。
/* Shared transport: serialized display commands are handled on the GUI thread. */
#define LIMIT_DATA (64*1024*1024)
#define HEADER_LIMIT 8192
enum Action {A_PAIR,A_STATUS,A_TEXT,A_READ,A_PHOTO,A_AUDIO,A_HIDE,A_PLAN,A_ADDTASK,A_SCENE,A_READN};
typedef struct {enum Action action;unsigned char *data;int size,revision;char result[160];uint64_t remoteLease,deadline;U cloudLease;char *details;int detailsLen;} Command;
static char sessionKey[33], pairPin[9];
static int dispatch(Command *c);
static int local_file_action(const char *,unsigned char *,int,int,char [160]);
#include "lan_route.h"
static const unsigned char phonePage[]={
#include "phone.inc"
};
static int match_ci(const char *a,const char *b){
    while(*a&&*b){int x=*a++,y=*b++;if(x>='A'&&x<='Z')x+=32;if(y>='A'&&y<='Z')y+=32;if(x!=y)return 0;}
    return *a==*b;
}
#include "transfer_limits.h"
static int decimal(const char *p,int *v){return decimal_limit(p,999999999,v);}
static int jpeg_size(const unsigned char *p,int n,int *w,int *h){
    if(n<12||p[0]!=255||p[1]!=216)return 0;
    int i=2;
    while(i+4<=n){
        if(p[i++]!=255)return 0;
        while(i<n&&p[i]==255)i++;
        if(i+3>n)return 0;
        int kind=p[i++];if(kind==0xda||kind==0xd9)return 0;
        int sz=p[i]*256+p[i+1];if(sz<2||sz>n-i)return 0;
        if(kind==0xc0||kind==0xc1||kind==0xc2){
            if(sz<8)return 0;
            *h=p[i+3]*256+p[i+4];*w=p[i+5]*256+p[i+6];
            return *w>0&&*h>0&&*w<=4096&&*h<=4096;
        }
        i+=sz;
    }
    return 0;
}
static unsigned int le32(const unsigned char *p){
    return (unsigned)p[0]|((unsigned)p[1]<<8)|((unsigned)p[2]<<16)|((unsigned)p[3]<<24);
}
static void put_le32(unsigned char *p,unsigned int v){
    p[0]=(unsigned char)(v&255);p[1]=(unsigned char)((v>>8)&255);p[2]=(unsigned char)((v>>16)&255);p[3]=(unsigned char)((v>>24)&255);
}
static int bytes_eq(const unsigned char *a,const char *s,int n){
    for(int i=0;i<n;i++)if(a[i]!=(unsigned char)s[i])return 0;
    return 1;
}
static int valid_wav(const unsigned char *p,int n){
    return n>44&&n<=LIMIT_DATA&&!(n&1)&&bytes_eq(p,"RIFF",4)&&le32(p+4)==(unsigned)n-8
        &&bytes_eq(p+8,"WAVEfmt ",8)&&le32(p+16)==16&&le32(p+20)==0x00010001
        &&le32(p+24)==24000&&le32(p+28)==48000&&le32(p+32)==0x00100002
        &&bytes_eq(p+36,"data",4)&&le32(p+40)==(unsigned)n-44;
}
static int valid_cbad(const unsigned char *p,int n){
    if(n<16||n>LIMIT_DATA||!bytes_eq(p,"CBAD",4))return 0;
    unsigned rate=le32(p+4),samples=le32(p+8);
    if(rate!=24000||!samples||samples>(unsigned)((LIMIT_DATA-44)/2))return 0;
    if(p[14]>88||p[15]!=0)return 0;
    return (unsigned)n==16u+(samples/2u);
}
static int valid_audio(const unsigned char *p,int n){
    return valid_wav(p,n)||valid_cbad(p,n);
}
static unsigned char *decode_audio_wav(const unsigned char *p,int n,int *outLen){
    if(valid_wav(p,n)){
        unsigned char *w=malloc((size_t)n);if(!w)return 0;
        memcpy(w,p,(size_t)n);if(outLen)*outLen=n;return w;
    }
    if(!valid_cbad(p,n))return 0;
    static const int idxTab[16]={-1,-1,-1,-1,2,4,6,8,-1,-1,-1,-1,2,4,6,8};
    static const int stepTab[89]={
        7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,
        50,55,60,66,73,80,88,97,107,118,130,143,157,173,190,209,230,253,279,307,
        337,371,408,449,494,544,598,658,724,796,876,963,1060,1166,1282,1411,1552,1707,1878,2066,
        2272,2499,2749,3024,3327,3660,4026,4428,4871,5358,5894,6484,7132,7845,8630,9493,10442,11487,12635,13899,
        15289,16818,18500,20350,22385,24623,27086,29794,32767
    };
    unsigned samples=le32(p+8);
    int wavLen=44+(int)(samples*2u);
    unsigned char *w=malloc((size_t)wavLen);if(!w)return 0;
    memcpy(w,"RIFF",4);put_le32(w+4,(unsigned)wavLen-8u);
    memcpy(w+8,"WAVEfmt ",8);put_le32(w+16,16);put_le32(w+20,0x00010001u);
    put_le32(w+24,24000);put_le32(w+28,48000);put_le32(w+32,0x00100002u);
    memcpy(w+36,"data",4);put_le32(w+40,samples*2u);
    int pred=(int)(int16_t)(p[12]|(p[13]<<8)),idx=p[14];
    w[44]=(unsigned char)(pred&255);w[45]=(unsigned char)((pred>>8)&255);
    for(unsigned i=1;i<samples;i++){
        unsigned byteIdx=16u+((i-1u)>>1);
        int nib=((i-1u)&1u)?(p[byteIdx]>>4):(p[byteIdx]&15);
        int step=stepTab[idx];
        int diff=step>>3;
        if(nib&1)diff+=step>>2;
        if(nib&2)diff+=step>>1;
        if(nib&4)diff+=step;
        pred=(nib&8)?(pred-diff):(pred+diff);
        if(pred>32767)pred=32767;else if(pred<-32768)pred=-32768;
        idx+=idxTab[nib&15];
        if(idx<0)idx=0;else if(idx>88)idx=88;
        size_t off=44u+(size_t)i*2u;
        w[off]=(unsigned char)(pred&255);w[off+1]=(unsigned char)((pred>>8)&255);
    }
    if(outLen)*outLen=wavLen;
    return w;
}
static int send_all(Socket s,const char *p,int n){
    while(n>0){int k=net_send(s,p,n);if(k<=0)return 0;p+=k;n-=k;}
    return 1;
}
static int reply_extra(Socket s,int code,const char *type,const char *body,int len,const char *extra,int keep){
    char h[1536];
    const char *reason=code==200?"OK":code==400?"Bad Request":code==403?"Forbidden":code==404?"Not Found":code==409?"Conflict":code==413?"Payload Too Large":code==429?"Too Many Requests":code==415?"Unsupported Media Type":"Service Unavailable";
    int k=sprintf(h,"HTTP/1.1 %d %s\r\nContent-Type: %s\r\nContent-Length: %d\r\nConnection: %s\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\nContent-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self' blob: data:; media-src blob:; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'\r\n%s\r\n",code,reason,type,len,keep?"keep-alive":"close",extra);
    // 分块回执、状态等短消息一次写出，避免第二次小包等待 TCP 确认。
    if(len<=(int)sizeof(h)-k){
        if(len)memcpy(h+k,body,(size_t)len);
        return send_all(s,h,k+len);
    }
    return send_all(s,h,k)&&send_all(s,body,len);
}
static void reply(Socket s,int code,const char *type,const char *body,int len){
    reply_extra(s,code,type,body,len,"",0);
}
static void error_reply(Socket s,int code,const char *why){reply(s,code,"text/plain; charset=utf-8",why,(int)strlen(why));}
// 上限为 12 个工作线程，最多 6 个保留给后续请求。连接只复用传输层，逐条检查来源与签名。
static volatile int idleSlots;
static void serve_one(Socket s,int index,int *again){
    char h[HEADER_LIMIT+1];int got=0;char *end=0;
    if(index){
        got=next_request(s,h,HEADER_LIMIT);
        __atomic_sub_fetch(&idleSlots,1,__ATOMIC_SEQ_CST);
        if(got<=0)return;
        h[got]=0;end=strstr(h,"\r\n\r\n");
    }
    uint64_t lease=0;
    if(!connection_route(s,&lease))return;
    while(!end&&got<HEADER_LIMIT){
        int k=net_recv(s,h+got,HEADER_LIMIT-got);if(k<=0)return;
        got+=k;h[got]=0;end=strstr(h,"\r\n\r\n");if(end)break;
    }
    if(!end){error_reply(s,400,"headers");return;}
    int headerSize=(int)(end-h)+4;end[2]=0;
    char *line=strstr(h,"\r\n");if(!line){error_reply(s,400,"request");return;}
    *line=0;char *fields=line+2;
    if(!strcmp(h,"GET / HTTP/1.1")||!strcmp(h,"GET / HTTP/1.0")){
        reply(s,200,"text/html; charset=utf-8",(const char *)phonePage,(int)sizeof(phonePage)-1);return;
    }
    /* 局域网直连模式同步暴露 GET /version 与下方鉴权 POST /api/boardversion，与服务端接口保持一致。 */
    if(!strcmp(h,"GET /version HTTP/1.1")||!strcmp(h,"GET /version HTTP/1.0")){
#ifdef CB_VERSION
        const char *ver=CB_VERSION;
#else
        const char *ver="unknown";
#endif
        reply(s,200,"text/plain; charset=utf-8",ver,(int)strlen(ver));return;
    }
    if(strncmp(h,"POST /api/",10)){error_reply(s,404,"path");return;}
    char *route=h+10,*sp=strchr(route,' ');if(!sp||strncmp(sp," HTTP/1.",8)){error_reply(s,400,"request");return;}*sp=0;
    int keep=index<63&&!lease&&!strcmp(sp+1,"HTTP/1.1"),expect=0;
    Command cmd={0};cmd.remoteLease=lease;
    int uploadFeatures=!strcmp(route,"uploadfeatures");
    int boardVersion=!strcmp(route,"boardversion");
    int fileChunk=!strcmp(route,"filechunk");
    int localFile=!strcmp(route,"filefeatures")||!strcmp(route,"filebegin")||fileChunk||
        !strcmp(route,"filefinish")||!strcmp(route,"filecancel")||!strcmp(route,"filestatus")||!strcmp(route,"fileinfo");
    if(uploadFeatures||localFile||boardVersion)cmd.action=A_PLAN;
    else if(!strcmp(route,"pair"))cmd.action=A_PAIR;else if(!strcmp(route,"status"))cmd.action=A_STATUS;
    else if(!strcmp(route,"text"))cmd.action=A_TEXT;else if(!strcmp(route,"read"))cmd.action=A_READ;
    else if(!strcmp(route,"photo"))cmd.action=A_PHOTO;else if(!strcmp(route,"audio"))cmd.action=A_AUDIO;
    else if(!strcmp(route,"plan"))cmd.action=A_PLAN;else if(!strcmp(route,"addtask"))cmd.action=A_ADDTASK;
    else if(!strcmp(route,"readn"))cmd.action=A_READN;
    else if(!strcmp(route,"scene"))cmd.action=A_SCENE;
    else if(!strcmp(route,"hide"))cmd.action=A_HIDE;else{error_reply(s,404,"route");return;}
    int len=-1,rev=-1,client=0,sequence=0;char *key=0,*lan=0,*mac=0;
    char *p=fields;
    while(*p){
        char *next=strstr(p,"\r\n");if(!next){error_reply(s,400,"headers");return;}
        *next=0;char *sep=strchr(p,':');if(!sep){error_reply(s,400,"headers");return;}
        *sep++=0;while(*sep==' '||*sep=='\t')sep++;
        if(match_ci(p,"Content-Length")){if(len>=0||!decimal(sep,&len)){error_reply(s,400,"length");return;}}
        else if(match_ci(p,"Connection")&&!match_ci(sep,"keep-alive"))keep=0;
        else if(match_ci(p,"Expect"))expect=match_ci(sep,"100-continue");
        else if(match_ci(p,"Transfer-Encoding")){error_reply(s,400,"encoding");return;}
        else if(match_ci(p,"X-Board-Client"))client=!strcmp(sep,"1");
        else if(match_ci(p,"X-Board-Key"))key=sep;
        else if(match_ci(p,"X-Lan-Grant")){
            if(lan||strlen(sep)!=32){error_reply(s,400,"grant");return;}
            lan=sep;
        }
        else if(match_ci(p,"X-Lan-Mac")){
            if(mac||strlen(sep)!=64){error_reply(s,400,"grant");return;}
            mac=sep;
        }
        else if(match_ci(p,"X-Lan-Sequence")){
            if(sequence||!decimal(sep,&sequence)||!sequence){error_reply(s,400,"sequence");return;}
        }
        else if(match_ci(p,"X-Board-Revision")&&!decimal_limit(sep,fileChunk?LAN_FILE_LIMIT-1:999999999,&rev)){error_reply(s,400,"revision");return;}
        p=next+2;
    }
    if(!client||(cmd.action!=A_PAIR&&(!lan&&(!key||strcmp(key,sessionKey))))){error_reply(s,403,"pair");return;}
    if(len<0)len=0;
    int max=localFile?(fileChunk?LAN_FILE_CHUNK+32:!strcmp(route,"filebegin")?251:
                      !strcmp(route,"filefeatures")?0:32):(uploadFeatures||boardVersion)?0:cmd.action==A_SCENE?LIMIT_DATA:cmd.action==A_PLAN?100:cmd.action==A_ADDTASK?LIMIT_DATA:cmd.action==A_AUDIO||cmd.action==A_PHOTO?LIMIT_DATA:cmd.action==A_READN||cmd.action==A_READ||cmd.action==A_TEXT?4000:cmd.action==A_PAIR?8:0;
    if(len>max){error_reply(s,413,"limit");return;}
    if((cmd.action==A_PAIR&&len!=8)||(cmd.action>=A_TEXT&&cmd.action<=A_AUDIO&&(rev<0||len==0))){error_reply(s,400,"input");return;}
    int initial=got-headerSize;
    if(initial>len){error_reply(s,400,"length");return;}
    // Windows HTTP 客户端可能先等待 100 Continue，再发送分块正文。
    if(expect&&len>0&&!initial&&!send_all(s,"HTTP/1.1 100 Continue\r\n\r\n",25))return;
    unsigned char *body=malloc((size_t)len+1);if(!body){error_reply(s,503,"memory");return;}
    memcpy(body,h+headerSize,(size_t)initial);
    for(int at=initial;at<len;){int k=net_recv(s,(char *)body+at,len-at);if(k<=0){free(body);return;}at+=k;}
    body[len]=0;cmd.data=body;cmd.size=len;cmd.revision=rev;
    unsigned char responseKey[32];
    if(lan){
        U generation=__atomic_load_n(&cloudGeneration,__ATOMIC_ACQUIRE);
        if(!(generation&1)||lease||key||!mac||cmd.action==A_PAIR||
           !lan_signature(lan,sequence,route,rev,body,len,mac,generation,responseKey)){
            free(body);error_reply(s,403,"grant");return;
        }
        cmd.cloudLease=generation;
        // 短时交互过期即丢弃，避免窗口繁忙后执行老点击。
        cmd.deadline=GetTickCount64()+((cmd.action==A_SCENE&&len&&body[0]=='M')?1800:5000);
        if(cmd.action==A_PLAN&&len>=5&&bytes_eq(body,"call|",5)){
            free(body);error_reply(s,403,"route");return;
        }
    }
    int width=0,height=0;
    int ok=(cmd.action!=A_PHOTO||jpeg_size(body,len,&width,&height))&&(cmd.action!=A_AUDIO||valid_audio(body,len));
    if((cmd.action==A_TEXT||cmd.action==A_READ)&&(int)strlen((char *)body)!=len)ok=0;
    if(uploadFeatures){cmd.data=(unsigned char*)"upload1";cmd.size=7;}
    int code=boardVersion?200:localFile?local_file_action(route,body,len,rev,cmd.result):ok?dispatch(&cmd):415;
    if(boardVersion){
#ifdef CB_VERSION
        sprintf(cmd.result,"%s",CB_VERSION);
#else
        sprintf(cmd.result,"%s","unknown");
#endif
    }
    const char *result=cmd.details?cmd.details:cmd.result;
    int rlen=cmd.detailsLen>0?cmd.detailsLen:(int)strlen(result);
    char extra[88]="";
    if(lan){
        char prefix[96],signature[65];
        sprintf(prefix,"response|%s|%d|%d|",lan,sequence,code);
        if(lan_sign(responseKey,(unsigned char*)result,(U)rlen,prefix,signature))
            sprintf(extra,"X-Lan-Mac: %s\r\n",signature);
    }
    keep=keep&&code==200&&cmd.action!=A_PAIR;
    if(keep&&__atomic_add_fetch(&idleSlots,1,__ATOMIC_SEQ_CST)>6){
        __atomic_sub_fetch(&idleSlots,1,__ATOMIC_SEQ_CST);
        keep=0;
    }
    int sent=reply_extra(s,code,cmd.detailsLen>0?"application/octet-stream":"text/plain; charset=utf-8",result,rlen,extra,keep);
    if(keep&&!sent)__atomic_sub_fetch(&idleSlots,1,__ATOMIC_SEQ_CST);
    *again=keep&&sent;
    free(cmd.details);
    free(body);
}

// 错误、短读、显式关闭和达到请求上限均不再读取下一条，避免残留正文污染新请求。
static void serve(Socket s){
    int again;
    for(int index=0;;index++){
        again=0;
        serve_one(s,index,&again);
        if(!again)return;
    }
}
