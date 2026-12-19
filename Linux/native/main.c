// HTTPS 入口同时承载普通请求和拖图长连接。升级连接后，读写边界由 WebSocket 帧决定。
#include "board.h"
#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <openssl/err.h>
#include <openssl/evp.h>
#include <openssl/sha.h>
#include <openssl/ssl.h>
#include <poll.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <unistd.h>

Network network;
pthread_mutex_t settings_lock=PTHREAD_MUTEX_INITIALIZER;
static int listener=-1;
static SSL_CTX *tls;
static double service_started;
static const char *pem="tls/server.pem";
static volatile sig_atomic_t reload_cert;
static pthread_mutex_t budget_lock=PTHREAD_MUTEX_INITIALIZER;
static size_t reserved_bytes,workers,photo_sockets;
// 指标按需采样，连接锁只保护内存快照，文件系统和数据库查询在释放锁之后执行。
Reply runtime_summary(void){
    pthread_mutex_lock(&budget_lock);
    size_t active=workers,photos=photo_sockets,bytes=reserved_bytes;
    pthread_mutex_unlock(&budget_lock);
    struct statvfs disk;
    struct stat data;
    long long available=statvfs("state/db",&disk)?-1:(long long)disk.f_bavail*(long long)disk.f_frsize;
    long long size=stat("state/db/classboard.db",&data)?-1:(long long)data.st_size;
    // CLOCK_PROCESS_CPUTIME_ID 汇总全部线程。以单核为 100%，启动以来的平均值允许超过 100%。
    struct timespec cpu;
    double uptime=now()-service_started;
    long long tenths=-1,rss=-1,total=-1;
    if(uptime>0&&!clock_gettime(CLOCK_PROCESS_CPUTIME_ID,&cpu))
        tenths=(long long)(1000.0*(cpu.tv_sec+cpu.tv_nsec/1e9)/uptime);
    FILE *stats=fopen("/proc/self/statm","r");
    if(stats){
        long pages=0,pageSize=sysconf(_SC_PAGESIZE);
        if(pageSize>0&&fscanf(stats,"%*u %ld",&pages)==1)rss=(long long)pages*pageSize;
        fclose(stats);
    }
    if(available>=0)total=(long long)disk.f_blocks*(long long)disk.f_frsize;
    char line[320];
    snprintf(line,sizeof line,"%zu %zu %zu %lld %lld %d %lld %lld %lld %lld",
        active,photos,bytes,available,size,bark_backlog(),(long long)uptime,tenths,rss,total);
    return message(200,line);
}
typedef struct {int fd;SSL *ssl;char peer[48];} Client;

double now(void){struct timespec t;clock_gettime(CLOCK_MONOTONIC,&t);return t.tv_sec+t.tv_nsec/1e9;}
Reply bytes(int code,const char *type,const void *data,size_t n){
    Reply r={.code=code,.type=(char*)type,.length=n};
    if(n){r.data=malloc(n);if(!r.data){r.code=503;r.length=0;}else memcpy(r.data,data,n);}
    return r;
}
Reply message(int code,const char *text){return bytes(code,"text/plain; charset=utf-8",text,strlen(text));}
Reply asset(const char *name){
    FILE *f=fopen(name,"rb");if(!f)return message(500,"missing-page");
    if(fseek(f,0,SEEK_END)){fclose(f);return message(500,"page");}
    long n=ftell(f);rewind(f);if(n<1||n>200000){fclose(f);return message(500,"page");}
    Reply r={.code=200,.type="text/html; charset=utf-8",.length=(size_t)n,.data=malloc(n)};
    if(!r.data||fread(r.data,1,n,f)!=(size_t)n){free(r.data);r=message(500,"page");}
    fclose(f);return r;
}
static int ipv4(const char *s){struct in_addr a;return inet_pton(AF_INET,s,&a)==1;}
static int port_value(const char *s){
    if(!*s||strlen(s)>5||strspn(s,"0123456789")!=strlen(s))return 0;
    int n=atoi(s);return n>0&&n<=65535&&n!=80?n:0;
}
static int open_socket(const Network *cfg){
    int fd=socket(AF_INET,SOCK_STREAM|SOCK_NONBLOCK|SOCK_CLOEXEC,0);if(fd<0)return -1;
    int yes=1;setsockopt(fd,SOL_SOCKET,SO_REUSEADDR,&yes,sizeof yes);
    struct sockaddr_in a={.sin_family=AF_INET,.sin_port=htons(cfg->port)};
    if(inet_pton(AF_INET,cfg->ip,&a.sin_addr)!=1||bind(fd,(void*)&a,sizeof a)||listen(fd,128)){
        int saved=errno;close(fd);errno=saved;return -1;
    }
    return fd;
}
// 更换监听地址时先验证新套接字可用，避免配置失败后学校后台也无法连接。
int change_listener(const char *ip,const char *port,char *why,size_t size){
    if(!ipv4(ip)||!port_value(port)){snprintf(why,size,"invalid-network");return 400;}
    pthread_mutex_lock(&settings_lock);
    Network next=network;strcpy(next.ip,ip);next.port=port_value(port);
    int code=200;
    if(strcmp(next.ip,network.ip)||next.port!=network.port){
        int fd=open_socket(&next);
        if(fd<0){snprintf(why,size,"bind-failed");code=409;}
        else if(!config_store(&next)){close(fd);snprintf(why,size,"storage");code=500;}
        else{int old=listener;listener=fd;network=next;close(old);}
    }
    if(code==200)snprintf(why,size,"https://%s:%d/admin",network.public_ip,network.port);
    pthread_mutex_unlock(&settings_lock);return code;
}
static SSL_CTX *certificate(void){
    SSL_CTX *ctx=SSL_CTX_new(TLS_server_method());
    if(!ctx)return NULL;
    if(!SSL_CTX_set_min_proto_version(ctx,TLS1_2_VERSION)||SSL_CTX_use_certificate_chain_file(ctx,pem)!=1||
       SSL_CTX_use_PrivateKey_file(ctx,pem,SSL_FILETYPE_PEM)!=1||!SSL_CTX_check_private_key(ctx)){
        SSL_CTX_free(ctx);return NULL;
    }
    SSL_CTX_set_options(ctx,SSL_OP_NO_COMPRESSION|SSL_OP_NO_RENEGOTIATION);return ctx;
}
static void hup(int sig){(void)sig;reload_cert=1;}
static int ready(Client *c,int ret,double deadline){
    int e=SSL_get_error(c->ssl,ret);
    if(e!=SSL_ERROR_WANT_READ&&e!=SSL_ERROR_WANT_WRITE)return 0;
    struct pollfd f={c->fd,e==SSL_ERROR_WANT_READ?POLLIN:POLLOUT,0};
    while(now()<deadline){
        int remaining=(int)((deadline-now())*1000)+1;if(remaining<=0)return 0;
        int rc=poll(&f,1,remaining);if(rc>=0)return rc>0;if(errno!=EINTR)return 0;
    }
    return 0;
}
// TLS 一次读取可能只得到部分正文。调用方按协议声明的长度累计，不能把短读当成消息结束。
static int receive(Client *c,void *buf,int n,double deadline){
    while(now()<deadline){int got=SSL_read(c->ssl,buf,n);if(got>0)return got;if(!ready(c,got,deadline))break;}
    return -1;
}
static int send_data(Client *c,const void *buf,size_t n,double deadline){
    const unsigned char *p=buf;
    while(n&&now()<deadline){int sent=SSL_write(c->ssl,p,(int)n);if(sent>0){p+=sent;n-=sent;}else if(!ready(c,sent,deadline))break;}
    return n==0;
}
static int is_keepalive_path(const char *path){
    return !strncmp(path,"/b/",3)||!strncmp(path,"/account/",9);
}
/* 并发连接未紧张时将 Keep-Alive 空闲超时延长至 30 秒，覆盖控制端 5-15 秒级轮询并减少 TLS 重建握手。 */
static int keepalive_timeout_sec(void){
    pthread_mutex_lock(&budget_lock);
    int sec=workers<256?30:10;
    pthread_mutex_unlock(&budget_lock);
    return sec;
}
static int respond(Client *c,Reply *res,int keep_alive){
    char headers[1600];
    char ka_hdr[40]="close";
    if(keep_alive)snprintf(ka_hdr,sizeof ka_hdr,"keep-alive\r\nKeep-Alive: timeout=%d",keepalive_timeout_sec());
    int n=snprintf(headers,sizeof headers,"HTTP/1.1 %d %s\r\nConnection: %s\r\nContent-Type: %s\r\n%s"
        "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n"
        "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'%s; img-src 'self' blob: data:; media-src blob:; connect-src 'self'; worker-src 'self'; manifest-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'\r\n%s",
        res->code,res->code<300?"OK":"Error",ka_hdr,res->type,res->extra,res->allow_worklet?" 'self'":"",res->code==204?"\r\n":"");
    if(res->code!=204)n+=snprintf(headers+n,sizeof headers-n,"Content-Length: %zu\r\n\r\n",res->length);
    double deadline=now()+(res->file_path[0]?600:(res->length>1048576?120:18));
    int ok=1;
    /* 小响应将头部与正文合并为单次 TLS 写出，避免 TCP_NODELAY 下拆成两个小包。 */
    if(!res->file_path[0]&&res->length>0&&res->length<=16384&&(size_t)n+res->length<=18000){
        unsigned char packet[18000];
        memcpy(packet,headers,(size_t)n);
        memcpy(packet+n,res->data,res->length);
        ok=send_data(c,packet,(size_t)n+res->length,deadline);
    }else{
        ok=send_data(c,headers,(size_t)n,deadline);
        if(ok&&res->file_path[0]){
            FILE *f=fopen(res->file_path,"rb");
            if(!f||fseek(f,(long)res->file_offset,SEEK_SET))ok=0;
            else{
                unsigned char buf[65536];size_t left=res->length;
                while(ok&&left){
                    size_t want=left>sizeof buf?sizeof buf:left;
                    size_t got=fread(buf,1,want,f);
                    if(!got){ok=0;break;}
                    ok=send_data(c,buf,got,deadline);
                    left-=got;
                }
            }
            if(f)fclose(f);
        }else if(ok&&res->length){
            ok=send_data(c,res->data,res->length,deadline);
        }
    }
    free(res->data);
    return ok;
}
static int capture(char *to,size_t capacity,const char *v){
    size_t n=strlen(v);if(*to||!n||n>=capacity)return 0;memcpy(to,v,n+1);return 1;
}
typedef struct {char upgrade[24], key[40], version[8], protocol[100];int connection;} WebSocketHeaders;
#define HEADER(name,member) if(!strcasecmp(key,name)){if(!capture(r->member,sizeof r->member,v))return 400;continue;}
// 先解析请求头再为正文分配空间，上传接口和普通指令使用不同的大小限制。
static int headers(Request *r,WebSocketHeaders *ws,char *buf){
    char *line=strstr(buf,"\r\n");if(!line)return 400;*line=0;
    char version[12],extra;
    if(sscanf(buf,"%7s %159s %11s%c",r->method,r->path,version,&extra)!=3||strcmp(version,"HTTP/1.1")||
       r->path[0]!='/'||(strcmp(r->method,"POST")&&strcmp(r->method,"GET")))return 400;
    int has_length=0;
    for(char *key=line+2;*key;key=line+2){
        line=strstr(key,"\r\n");if(!line)return 400;*line=0;
        char *v=strchr(key,':');if(!v||key==v)return 400;*v++=0;
        if(strspn(key,"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-")!=strlen(key))return 400;
        while(*v==' '||*v=='\t')v++;
        char *end=v+strlen(v);while(end>v&&(end[-1]==' '||end[-1]=='\t'))*--end=0;
        if(!strcasecmp(key,"Transfer-Encoding"))return 400;
        if(!strcasecmp(key,"Connection")){char *save=NULL;
            for(char *tag=strtok_r(v,",",&save);tag;tag=strtok_r(NULL,",",&save)){
                while(*tag==' '||*tag=='\t')tag++;
                char *last=tag+strlen(tag);while(last>tag&&(last[-1]==' '||last[-1]=='\t'))*--last=0;
                if(!strcasecmp(tag,"close"))r->close_conn=1;
                if(!strcasecmp(tag,"Upgrade"))ws->connection=1;
            }
            continue;}
        if(!strcasecmp(key,"Content-Length")){
            if(has_length++||!*v||strlen(v)>9||strspn(v,"0123456789")!=strlen(v))return 400;
            r->length=strtoul(v,NULL,10);if(r->length>MEDIA_LIMIT)return 413;continue;
        }
        #define WS_HEADER(name,member) if(!strcasecmp(key,name)){if(!capture(ws->member,sizeof ws->member,v))return 400;continue;}
        WS_HEADER("Upgrade",upgrade)
        WS_HEADER("Sec-WebSocket-Key",key)
        WS_HEADER("Sec-WebSocket-Version",version)
        WS_HEADER("Sec-WebSocket-Protocol",protocol)
#undef WS_HEADER
        HEADER("Host",host) HEADER("Origin",origin) HEADER("Cookie",cookie)
        HEADER("X-Board-Client",client) HEADER("X-Board-Key",token) HEADER("X-Board-Revision",rev)
        HEADER("X-Board-Features",features) HEADER("X-Board-Composer",composer) HEADER("X-Board-Version",board_version) HEADER("X-Device-Key",device) HEADER("X-ClassBoard-Admin",admin_header)
        if(!strcasecmp(key,"X-Device-Session")&&!*v)continue;
        HEADER("X-Device-Session",epoch)
        if(!strcasecmp(key,"X-Real-IP")&&!*v)continue;
        HEADER("X-Real-IP",real_ip)
    }
    if(!*r->host||(!strcmp(r->method,"GET")&&r->length))return 400;
    return 200;
}
static int valid_ip(const char *s){
    struct in_addr a4;struct in6_addr a6;
    return inet_pton(AF_INET,s,&a4)==1||inet_pton(AF_INET6,s,&a6)==1;
}
static int ws_read(Client *c,void *out,size_t count,double deadline){
    unsigned char *p=out;
    while(count){
        int n=receive(c,p,(int)count,deadline);
        if(n<=0)return 0;
        p+=n;count-=(size_t)n;
    }
    return 1;
}
static int ws_send(Client *c,unsigned char opcode,const void *body,size_t count){
    unsigned char head[]={0x80|opcode,(unsigned char)count};
    double deadline=now()+3;
    return count<=125&&send_data(c,head,sizeof head,deadline)&&send_data(c,body,count,deadline);
}
// 长连接只传图片位置变化，不能把建立连接时的展示版本当作后续帧始终有效的版本。
static void photo_socket(Client *c,Request *r,const char *room,const char *key,int browser){
    char source[64],accept[32],head[200];
    unsigned char digest[SHA_DIGEST_LENGTH];
    int n=snprintf(source,sizeof source,"%s258EAFA5-E914-47DA-95CA-C5AB0DC85B11",key);
    SHA1((unsigned char*)source,(size_t)n,digest);
    EVP_EncodeBlock((unsigned char*)accept,digest,sizeof digest);
    n=snprintf(head,sizeof head,"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: %s\r\n%s\r\n",accept,
        browser?"Sec-WebSocket-Protocol: cb-photo-v1\r\n":"");
    if(!send_data(c,head,(size_t)n,now()+3)||!ws_send(c,1,"photo1",6))return;
    strcpy(r->client,"1");
    double expires=now()+300;
    while(now()<expires){
        unsigned char frame[2],mask[4],body[126];
        double idle=now()+25;if(idle>expires)idle=expires;
        if(!ws_read(c,frame,2,idle))break;
        double deadline=now()+3;
        unsigned opcode=frame[0]&15,count=frame[1]&127;
        if((frame[0]&0xf0)!=0x80||!(frame[1]&128)||count>125||
           (opcode!=8&&opcode!=9&&opcode!=10&&(opcode!=2||count!=9))||
           !ws_read(c,mask,4,deadline)||!ws_read(c,body,count,deadline))break;
        for(unsigned i=0;i<count;i++)body[i]^=mask[i&3];
        if(opcode==8){ws_send(c,8,body,count);return;}
        if(opcode==9){if(!ws_send(c,10,body,count))return;continue;}
        if(opcode==10)continue;
        uint32_t revision=(uint32_t)body[0]<<24|(uint32_t)body[1]<<16|(uint32_t)body[2]<<8|body[3];
        if(revision==0||revision>999999999||body[4]!='P')break;
        snprintf(r->rev,sizeof r->rev,"%u",revision);
        r->body=body+4;r->length=5;
        Reply result=room_request(r,room,"api","scene");
        char status[8];n=snprintf(status,sizeof status,"%d|",result.code);
        char response[125];
        size_t size=(size_t)n+(result.length<=sizeof response-(size_t)n?result.length:0);
        memcpy(response,status,(size_t)n);
        if(size>(size_t)n)memcpy(response+n,result.data,size-(size_t)n);
        free(result.data);
        if(!ws_send(c,1,response,size)||result.code==403)return;
    }
    const unsigned char close_normal[]={3,232};
    ws_send(c,8,close_normal,sizeof close_normal);
}
static int upgrade_photo(Client *c,Request *r,WebSocketHeaders *ws,size_t extra,Reply *out){
    if(strncmp(r->path,"/b/",3))return 0;
    const char *slash=strchr(r->path+3,'/');
    if(!slash||strcmp(slash,"/api/photo-ws"))return 0;
    size_t length=(size_t)(slash-r->path-3);
    char room[32];
    if(!length||length>=sizeof room){*out=message(404,"route");return 1;}
    memcpy(room,r->path+3,length);room[length]=0;
    unsigned char raw[24],encoded[28];
    if(strcmp(r->method,"GET")||r->length||extra||!room_id(room)||!ws->connection||
       strcasecmp(ws->upgrade,"websocket")||strcmp(ws->version,"13")||strlen(ws->key)!=24||
       EVP_DecodeBlock(raw,(unsigned char*)ws->key,24)!=18||EVP_EncodeBlock(encoded,raw,16)!=24||
       strcmp((char*)encoded,ws->key)){
        *out=message(400,"websocket");return 1;
    }
    if(r->origin[0]){
        char expected[140];snprintf(expected,sizeof expected,"https://%s",r->host);
        if(strcasecmp(expected,r->origin)){*out=message(403,"origin");return 1;}
    }
    if(ws->protocol[0]){
        const char prefix[]="cb-photo-v1,";
        const char *credential=ws->protocol+sizeof prefix-1;
        if(!r->origin[0]||strncmp(ws->protocol,prefix,sizeof prefix-1)||r->token[0]){
            *out=message(403,"protocol");return 1;
        }
        while(*credential==' '||*credential=='\t')credential++;
        if(!is_hex(credential,32)){*out=message(403,"account");return 1;}
        memcpy(r->token,credential,33);
    }
    if(!permitted(r->token,room,0,NULL)){*out=message(403,"account");return 1;}
    pthread_mutex_lock(&budget_lock);
    int full=photo_sockets>=64;if(!full)photo_sockets++;
    pthread_mutex_unlock(&budget_lock);
    if(full){*out=message(503,"busy");return 1;}
    photo_socket(c,r,room,ws->key,ws->protocol[0]!=0);
    pthread_mutex_lock(&budget_lock);photo_sockets--;pthread_mutex_unlock(&budget_lock);
    return -1;
}
static int handle(Client *c,int reuse,Reply *out,int *keep_alive){
    *keep_alive=0;
    char head[16385];size_t used=0;char *end=NULL;double deadline=now()+(reuse?keepalive_timeout_sec():12);
    while(!end&&used<sizeof head-1){
        int n=receive(c,head+used,(int)(sizeof head-1-used),deadline);
        if(n<=0){
            if(reuse&&used==0)return 0;
            *out=message(408,"timeout");return 1;
        }
        used+=n;head[used]=0;end=memmem(head,used,"\r\n\r\n",4);
    }
    if(!end||memchr(head,0,(size_t)(end-head))){*out=message(400,"header");return 1;}
    size_t offset=(size_t)(end-head)+4;end[2]=0;
    Request r={0};snprintf(r.peer,sizeof r.peer,"%s",c->peer);
    WebSocketHeaders ws={0};int status=headers(&r,&ws,head);if(status!=200){*out=message(status,"header");return 1;}
    // 仅在本地回环反代（IPv4/IPv6 loopback）转发时信任已校验格式的 X-Real-IP，确保限流按真实来源 IP 隔离。
    if((!strcmp(c->peer,"127.0.0.1")||!strcmp(c->peer,"::1")||!strcmp(c->peer,"::ffff:127.0.0.1"))&&r.real_ip[0]&&valid_ip(r.real_ip))
        snprintf(r.peer,sizeof r.peer,"%s",r.real_ip);
    int upgraded=upgrade_photo(c,&r,&ws,used-offset,out);
    if(upgraded)return upgraded>0;
    if(r.length>8192&&!allowed_large(&r)){*out=message(403,"denied");return 1;}
    size_t got=used-offset;if(got>r.length){*out=message(400,"length");return 1;}
    pthread_mutex_lock(&budget_lock);
    if(reserved_bytes+r.length>128*1024*1024){pthread_mutex_unlock(&budget_lock);*out=message(503,"busy");return 1;}
    reserved_bytes+=r.length;pthread_mutex_unlock(&budget_lock);
    r.body=malloc(r.length+1);
    if(!r.body)*out=message(503,"busy");
    else{
        memcpy(r.body,head+offset,got);deadline=now()+(r.length>1048576?120:25);
        while(got<r.length){int n=receive(c,r.body+got,(int)(r.length-got),deadline);if(n<=0)break;got+=n;}
        r.body[r.length]=0;*out=got==r.length?dispatch(&r):message(408,"timeout");
        OPENSSL_cleanse(r.body,r.length);free(r.body);
    }
    pthread_mutex_lock(&budget_lock);reserved_bytes-=r.length;pthread_mutex_unlock(&budget_lock);
    if(got==r.length&&!r.close_conn&&is_keepalive_path(r.path)&&out->code>=200&&out->code<400)*keep_alive=1;
    return 1;
}
static void *serve(void *arg){
    Client *c=arg;double deadline=now()+7;
    while(now()<deadline){
        int ret=SSL_accept(c->ssl);
        if(ret==1){
            for(int reuse=0;reuse<2000;reuse++){
                Reply r={0};int keep_alive=0;
                if(!handle(c,reuse,&r,&keep_alive))break;
                int sent=respond(c,&r,keep_alive);
                if(!sent||!keep_alive)break;
            }
            SSL_shutdown(c->ssl);break;
        }
        if(!ready(c,ret,deadline))break;
    }
    SSL_free(c->ssl);close(c->fd);free(c);
    pthread_mutex_lock(&budget_lock);workers--;pthread_mutex_unlock(&budget_lock);return NULL;
}
static int run(void){
    int guard=open("state/db/service.lock",O_CREAT|O_RDWR|O_CLOEXEC,0600);
    if(guard<0||flock(guard,LOCK_EX|LOCK_NB)){fprintf(stderr,"Another service owns the state directory.\n");return 1;}
    if(!config_load(&network)||(listener=open_socket(&network))<0){perror("listen/config");return 1;}
    if(!(tls=certificate())){ERR_print_errors_fp(stderr);return 1;}
    signal(SIGPIPE,SIG_IGN);signal(SIGHUP,hup);
    pthread_attr_t attr;pthread_attr_init(&attr);pthread_attr_setdetachstate(&attr,PTHREAD_CREATE_DETACHED);
    pthread_attr_setstacksize(&attr,512*1024);
    double file_cleanup=0;
    for(;;){
        double time=now();
        if(time>=file_cleanup){expire_classroom_files(time);file_cleanup=time+15;}
        if(reload_cert){reload_cert=0;SSL_CTX *next=certificate();if(next){SSL_CTX_free(tls);tls=next;}else ERR_print_errors_fp(stderr);}
        pthread_mutex_lock(&settings_lock);struct pollfd waiting={listener,POLLIN,0};pthread_mutex_unlock(&settings_lock);
        if(poll(&waiting,1,250)<=0)continue;
        struct sockaddr_in peer;socklen_t n=sizeof peer;
        pthread_mutex_lock(&settings_lock);int fd=accept4(listener,(void*)&peer,&n,SOCK_NONBLOCK|SOCK_CLOEXEC);pthread_mutex_unlock(&settings_lock);
        if(fd<0)continue;
        int opt1=1;setsockopt(fd,IPPROTO_TCP,TCP_NODELAY,&opt1,sizeof opt1);setsockopt(fd,SOL_SOCKET,SO_KEEPALIVE,&opt1,sizeof opt1);
        pthread_mutex_lock(&budget_lock);int full=workers>=384;if(!full)workers++;pthread_mutex_unlock(&budget_lock);
        if(full){close(fd);continue;}
        Client *c=calloc(1,sizeof *c);pthread_t thread;
        if(c && (c->ssl=SSL_new(tls))){
            c->fd=fd;inet_ntop(AF_INET,&peer.sin_addr,c->peer,sizeof c->peer);SSL_set_fd(c->ssl,fd);
            if(!pthread_create(&thread,&attr,serve,c))continue;
            SSL_free(c->ssl);
        }
        free(c);close(fd);pthread_mutex_lock(&budget_lock);workers--;pthread_mutex_unlock(&budget_lock);
    }
}
int main(int argc,char **argv){
    service_started=now();
    umask(0077);
    // 在线服务、常规命令和备份共享维护锁。恢复独占该锁，必须在开库或迁移之前获取。
    int maintenance=open("state/db/maintenance.lock",O_CREAT|O_RDWR|O_CLOEXEC,0600);
    int restoring=argc>=2&&!strcmp(argv[1],"restore-db");
    if(maintenance<0||flock(maintenance,(restoring?LOCK_EX:LOCK_SH)|LOCK_NB)){
        fprintf(stderr,"Database maintenance lock unavailable.\n");return 1;
    }
    // 维护命令不执行服务启动时的建表和迁移，参数错误时也不得创建空库。
    if(argc>=2&&!strcmp(argv[1],"backup-db"))return argc==3?database_command(NULL,argv[2]):2;
    if(argc>=2&&!strcmp(argv[1],"restore-db"))return argc==4?database_command(argv[2],argv[3]):2;
    if(!storage_open()){fprintf(stderr,"Cannot open state/db/classboard.db\n");return 1;}
    if(argc==2&&!strcmp(argv[1],"serve"))return run();
    Network cfg={0};
    if(argc==5&&!strcmp(argv[1],"init")){
        if(!ipv4(argv[2])||!strcmp(argv[2],"0.0.0.0")||!ipv4(argv[3])||!port_value(argv[4]))return 2;
        if(!config_load(&cfg)){
            strcpy(cfg.public_ip,argv[2]);strcpy(cfg.ip,argv[3]);cfg.port=port_value(argv[4]);if(!config_store(&cfg))return 1;
        }
        char password[33];random_hex(password,16);
        int rc=account_save("admin",password,"",1,1,1);
        if(rc==200)printf("管理员 admin 的初始密码（仅显示一次）  %s\n",password);
        return (rc==200||rc==409)?0:1;
    }
    if(argc==2&&!strcmp(argv[1],"reset-admin")){
        char *password=getpass("管理员新密码（10 至 128 字节） ");if(!password)return 1;
        return account_save("admin",password,"",1,0,1)==200?0:1;
    }
    if(argc==2&&!strcmp(argv[1],"show-network")&&config_load(&cfg)){printf("%s %d %s\n",cfg.ip,cfg.port,cfg.public_ip);return 0;}
    if(argc==4&&!strcmp(argv[1],"set-network")&&config_load(&cfg)&&ipv4(argv[2])&&port_value(argv[3])){
        strcpy(cfg.ip,argv[2]);cfg.port=port_value(argv[3]);return config_store(&cfg)?0:1;
    }
    if(argc==4&&!strcmp(argv[1],"import-room")){
        FILE *f=fopen(argv[3],"r");char key[68];if(!f)return 1;
        int ok=fgets(key,sizeof key,f)!=NULL;fclose(f);if(!ok)return 1;key[strcspn(key,"\r\n")]=0;
        char existing[65];if(room_key(argv[2],existing))return constant_equal(existing,key)?0:1;
        return room_save(argv[2],argv[2],key,1)==200?0:1;
    }
    fprintf(stderr,"classboard backup-db NAME | restore-db SOURCE RESCUE | serve | init PUBLIC_IPV4 BIND_IPV4 PORT | reset-admin | show-network | set-network BIND_IPV4 PORT | import-room ID KEYFILE\n");return 2;
}
