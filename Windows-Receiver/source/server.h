/* Shared transport: serialized display commands are handled on the GUI thread. */
#define LIMIT_DATA (7*1024*1024)
#define HEADER_LIMIT 8192
enum Action {A_PAIR,A_STATUS,A_TEXT,A_READ,A_PHOTO,A_AUDIO,A_HIDE,A_PLAN,A_ADDTASK,A_SCENE,A_READN};
typedef struct {enum Action action;unsigned char *data;int size,revision;char result[160];uint64_t remoteLease,deadline;U cloudLease;char *details;} Command;
static char sessionKey[33], pairPin[9];
static int dispatch(Command *c);
static const unsigned char phonePage[]={
#include "phone.inc"
};
static int match_ci(const char *a,const char *b){
    while(*a&&*b){int x=*a++,y=*b++;if(x>='A'&&x<='Z')x+=32;if(y>='A'&&y<='Z')y+=32;if(x!=y)return 0;}
    return *a==*b;
}
static int decimal(const char *p,int *v){
    int n=0;if(!*p)return 0;
    while(*p){if(*p<'0'||*p>'9'||n>99999999)return 0;n=10*n+(*p++-'0');}
    *v=n;return 1;
}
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
static int bytes_eq(const unsigned char *a,const char *s,int n){
    for(int i=0;i<n;i++)if(a[i]!=(unsigned char)s[i])return 0;
    return 1;
}
static int valid_wav(const unsigned char *p,int n){
    return n>44&&n<=44+24000*2*120&&!(n&1)&&bytes_eq(p,"RIFF",4)&&le32(p+4)==(unsigned)n-8
        &&bytes_eq(p+8,"WAVEfmt ",8)&&le32(p+16)==16&&le32(p+20)==0x00010001
        &&le32(p+24)==24000&&le32(p+28)==48000&&le32(p+32)==0x00100002
        &&bytes_eq(p+36,"data",4)&&le32(p+40)==(unsigned)n-44;
}
static void send_all(Socket s,const char *p,int n){
    while(n>0){int k=net_send(s,p,n);if(k<=0)return;p+=k;n-=k;}
}
static void reply(Socket s,int code,const char *type,const char *body,int len){
    char h[560];
    const char *reason=code==200?"OK":code==400?"Bad Request":code==403?"Forbidden":code==404?"Not Found":code==409?"Conflict":code==413?"Payload Too Large":code==429?"Too Many Requests":code==415?"Unsupported Media Type":"Service Unavailable";
    int k=sprintf(h,"HTTP/1.1 %d %s\r\nContent-Type: %s\r\nContent-Length: %d\r\nConnection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\nContent-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self' blob: data:; media-src blob:; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'\r\n\r\n",code,reason,type,len);
    send_all(s,h,k);send_all(s,body,len);
}
static void error_reply(Socket s,int code,const char *why){reply(s,code,"text/plain; charset=utf-8",why,(int)strlen(why));}
static void serve(Socket s){
    uint64_t lease=0;
    if(!connection_route(s,&lease))return;
    char h[HEADER_LIMIT+1];int got=0;char *end=0;
    while(got<HEADER_LIMIT){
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
    if(strncmp(h,"POST /api/",10)){error_reply(s,404,"path");return;}
    char *route=h+10,*sp=strchr(route,' ');if(!sp||strncmp(sp," HTTP/1.",8)){error_reply(s,400,"request");return;}*sp=0;
    Command cmd={0};cmd.remoteLease=lease;
    if(!strcmp(route,"pair"))cmd.action=A_PAIR;else if(!strcmp(route,"status"))cmd.action=A_STATUS;
    else if(!strcmp(route,"text"))cmd.action=A_TEXT;else if(!strcmp(route,"read"))cmd.action=A_READ;
    else if(!strcmp(route,"photo"))cmd.action=A_PHOTO;else if(!strcmp(route,"audio"))cmd.action=A_AUDIO;
    else if(!strcmp(route,"plan"))cmd.action=A_PLAN;else if(!strcmp(route,"addtask"))cmd.action=A_ADDTASK;
    else if(!strcmp(route,"readn"))cmd.action=A_READN;
    else if(!strcmp(route,"scene"))cmd.action=A_SCENE;
    else if(!strcmp(route,"hide"))cmd.action=A_HIDE;else{error_reply(s,404,"route");return;}
    int len=-1,rev=-1,client=0;char *key=0;
    char *p=fields;
    while(*p){
        char *next=strstr(p,"\r\n");if(!next){error_reply(s,400,"headers");return;}
        *next=0;char *sep=strchr(p,':');if(!sep){error_reply(s,400,"headers");return;}
        *sep++=0;while(*sep==' '||*sep=='\t')sep++;
        if(match_ci(p,"Content-Length")){if(len>=0||!decimal(sep,&len)){error_reply(s,400,"length");return;}}
        else if(match_ci(p,"Transfer-Encoding")){error_reply(s,400,"encoding");return;}
        else if(match_ci(p,"X-Board-Client"))client=!strcmp(sep,"1");
        else if(match_ci(p,"X-Board-Key"))key=sep;
        else if(match_ci(p,"X-Board-Revision")&&!decimal(sep,&rev)){error_reply(s,400,"revision");return;}
        p=next+2;
    }
    if(!client||(cmd.action!=A_PAIR&&(!key||strcmp(key,sessionKey)))){error_reply(s,403,"pair");return;}
    if(len<0)len=0;
    int max=cmd.action==A_SCENE?LIMIT_DATA:cmd.action==A_PLAN?100:cmd.action==A_ADDTASK?LIMIT_DATA:cmd.action==A_AUDIO||cmd.action==A_PHOTO?LIMIT_DATA:cmd.action==A_READN||cmd.action==A_READ||cmd.action==A_TEXT?4000:cmd.action==A_PAIR?8:0;
    if(len>max){error_reply(s,413,"limit");return;}
    if((cmd.action==A_PAIR&&len!=8)||(cmd.action>=A_TEXT&&cmd.action<=A_AUDIO&&(rev<0||len==0))){error_reply(s,400,"input");return;}
    int initial=got-headerSize;
    if(initial>len){error_reply(s,400,"length");return;}
    unsigned char *body=malloc((size_t)len+1);if(!body){error_reply(s,503,"memory");return;}
    memcpy(body,h+headerSize,(size_t)initial);
    for(int at=initial;at<len;){int k=net_recv(s,(char *)body+at,len-at);if(k<=0){free(body);return;}at+=k;}
    body[len]=0;cmd.data=body;cmd.size=len;cmd.revision=rev;
    int width=0,height=0;
    int ok=(cmd.action!=A_PHOTO||jpeg_size(body,len,&width,&height))&&(cmd.action!=A_AUDIO||valid_wav(body,len));
    if((cmd.action==A_TEXT||cmd.action==A_READ)&&(int)strlen((char *)body)!=len)ok=0;
    int code=ok?dispatch(&cmd):415;
    const char *result=cmd.details?cmd.details:cmd.result;
    reply(s,code,"text/plain; charset=utf-8",result,(int)strlen(result));free(cmd.details);
    free(body);
}
