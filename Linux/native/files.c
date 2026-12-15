// 学校中转按传输编号隔离临时文件。上传完成只表示可供白板领取，最终保存结果由设备回执决定。
#include "board.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define FILE_LIMIT (512u*1024u*1024u)
// 暂存预算由全部教室共享，与单个文件的大小限制分别核算。
#define FILE_TOTAL (1024u*1024u*1024u)
#define FILE_SLOTS 16

enum TransferStage {FILE_UNUSED,FILE_UPLOADING,FILE_READY,FILE_SAVED,FILE_FAILED};
typedef struct {
    char room[32], owner[32], id[33], name[241];
    // 白板回执附带的保存文件名或失败原因（UTF-8，无换行）；旧白板只回 1/0 时为空。
    char detail[200];
    enum TransferStage stage;
    size_t size, offset;
    double deadline;
    FILE *data;
} Transfer;

static Transfer transfers[FILE_SLOTS];
static size_t reserved;
static pthread_mutex_t transfer_lock=PTHREAD_MUTEX_INITIALIZER;

// 临时文件和总容量预留一起释放，避免失败的传输永久占用中转配额。
static void drop_data(Transfer *t){
    if(!t->data)return;
    fclose(t->data);
    t->data=NULL;
    reserved-=t->size;
}

static void expire_transfers(double time){
    for(int i=0;i<FILE_SLOTS;i++){
        Transfer *t=&transfers[i];
        if(t->stage!=FILE_UNUSED&&t->deadline<=time){
            drop_data(t);
            memset(t,0,sizeof *t);
        }
    }
}

void expire_classroom_files(double time){
    if(!pthread_mutex_trylock(&transfer_lock)){
        expire_transfers(time);
        pthread_mutex_unlock(&transfer_lock);
    }
}

static int decimal_size(const char *text,size_t len,size_t *out){
    if(!len||len>9)return 0;
    size_t value=0;
    for(size_t i=0;i<len;i++){
        if(text[i]<'0'||text[i]>'9')return 0;
        value=value*10+(unsigned)(text[i]-'0');
    }
    *out=value;
    return 1;
}

static int valid_filename(const char *name,size_t len){
    if(!len||len>240||name[0]==' '||name[0]=='.'||name[len-1]==' '||name[len-1]=='.')return 0;
    for(size_t i=0;i<len;i++){
        unsigned char ch=(unsigned char)name[i];
        if(ch<32||ch==127||strchr("<>:\"/\\|?*",ch))return 0;
    }
    return 1;
}

// 先核对文件名、单文件上限及全局剩余容量，再创建临时文件和传输编号。
static Reply begin_file(Request *r,const char *room,const char *owner){
    const char *body=(const char *)r->body;
    const char *line=memchr(body,'\n',r->length);
    size_t size;
    if(!line||!decimal_size(body,(size_t)(line-body),&size)||!size||size>FILE_LIMIT)
        return message(400,"file-size");
    size_t name_len=r->length-(size_t)(line-body)-1;
    if(!valid_filename(line+1,name_len))return message(400,"file-name");
    Transfer *available=NULL,*oldest=NULL;
    for(int i=0;i<FILE_SLOTS;i++){
        Transfer *t=&transfers[i];
        if(t->stage==FILE_UNUSED){if(!available)available=t;continue;}
        if(!strcmp(t->room,room)&&t->data)return message(409,"file-busy");
        if(!t->data&&(!oldest||t->deadline<oldest->deadline))oldest=t;
    }
    if(!available)available=oldest;
    if(!available||size>FILE_TOTAL-reserved)return message(503,"file-capacity");
    FILE *data=tmpfile();
    if(!data)return message(503,"storage");
    memset(available,0,sizeof *available);
    available->data=data;
    available->size=size;
    available->stage=FILE_UPLOADING;
    available->deadline=now()+1800;
    reserved+=size;
    strcpy(available->room,room);
    strcpy(available->owner,owner);
    memcpy(available->name,line+1,name_len);
    available->name[name_len]=0;
    random_hex(available->id,16);
    return message(200,available->id);
}

static Reply receive_file(Request *r,const char *room){
    if(r->length)return message(400,"file-offer");
    for(int i=0;i<FILE_SLOTS;i++){
        Transfer *t=&transfers[i];
        if(t->stage!=FILE_READY||strcmp(t->room,room))continue;
        char offer[300];
        snprintf(offer,sizeof offer,"%s\n%zu\n%s",t->id,t->size,t->name);
        return message(200,offer);
    }
    return message(204,"");
}

// 同一版本头在文件接口表示绝对字节偏移。设备重复读取同一块时不能依赖上次文件指针位置。
static Reply transfer_chunk(Request *r,Transfer *t,int board){
    size_t offset;
    if(!decimal_size(r->rev,strlen(r->rev),&offset)||offset>=t->size||!t->data)
        return message(409,"file-offset");
    if(board){
        if(r->length!=32||t->stage!=FILE_READY)return message(409,"file-state");
        size_t len=t->size-offset;
        if(len>FILE_CHUNK)len=FILE_CHUNK;
        unsigned char *data=malloc(len);
        if(!data)return message(503,"storage");
        int ok=!fseek(t->data,(long)offset,SEEK_SET)&&fread(data,1,len,t->data)==len;
        if(!ok){free(data);return message(503,"storage");}
        return (Reply){.code=200,.type="application/octet-stream",.data=data,.length=len};
    }
    size_t len=r->length-32;
    if(t->stage!=FILE_UPLOADING||t->offset!=offset||!len||len>FILE_CHUNK||len>t->size-offset)
        return message(409,"file-offset");
    if(fseek(t->data,(long)offset,SEEK_SET)||fwrite(r->body+32,1,len,t->data)!=len||fflush(t->data)){
        drop_data(t);
        t->stage=FILE_FAILED;t->deadline=now()+600;
        return message(503,"storage");
    }
    t->offset+=len;t->deadline=now()+1800;
    return message(200,"ok");
}

static Reply transfer_action(Request *r,const char *room,const char *owner,int board,const char *action){
    if(!board&&!strcmp(action,"filebegin"))return begin_file(r,room,owner);
    if(board&&!strcmp(action,"fileoffer"))return receive_file(r,room);
    if(r->length<32)return message(400,"file-id");
    char id[33];memcpy(id,r->body,32);id[32]=0;
    if(!is_hex(id,32))return message(400,"file-id");
    Transfer *t=NULL;
    for(int i=0;i<FILE_SLOTS;i++){
        Transfer *item=&transfers[i];
        if(!strcmp(item->room,room)&&!strcmp(item->id,id)&&(board||!strcmp(item->owner,owner))){
            t=item;break;
        }
    }
    if(!t)return message(404,"file-missing");
    if(!strcmp(action,board?"fileget":"filechunk"))return transfer_chunk(r,t,board);
    if(board&&!strcmp(action,"fileack")){
        // 回执格式：id + '1'/'0'，可选 "\n详情"。详情只接受可见 UTF-8，超长或含控制字符整条拒绝，
        // 白板收到 400 后会退回只发 33 字节的旧格式，保证状态仍能落定。
        size_t extra=r->length>33?r->length-34:0;
        if(r->length<33||(r->body[32]!='1'&&r->body[32]!='0')||(r->length>33&&(r->body[33]!='\n'||!extra||extra>=sizeof t->detail)))
            return message(400,"file-ack");
        for(size_t i=0;i<extra;i++)if(r->body[34+i]<32||r->body[34+i]==127)return message(400,"file-ack");
        if(t->stage==FILE_READY){
            drop_data(t);
            memcpy(t->detail,r->body+34,extra);t->detail[extra]=0;
            t->stage=r->body[32]=='1'?FILE_SAVED:FILE_FAILED;
            t->deadline=now()+600;
        }
        return t->stage==FILE_SAVED||t->stage==FILE_FAILED?message(200,"ok"):message(409,"file-state");
    }
    if(board||r->length!=32)return message(400,"file-request");
    if(!strcmp(action,"filefinish")){
        if(t->stage==FILE_UPLOADING&&t->offset==t->size){
            t->stage=FILE_READY;t->deadline=now()+7200;
        }
        return t->stage==FILE_READY||t->stage==FILE_SAVED?message(200,"ok"):message(409,"file-incomplete");
    }
    if(!strcmp(action,"filecancel")){
        if(t->stage==FILE_UPLOADING){drop_data(t);memset(t,0,sizeof *t);}
        return message(200,"ok");
    }
    if(!strcmp(action,"filestatus")){
        static const char *const status[]={"","uploading","ready","saved","failed"};
        return message(200,status[t->stage]);
    }
    // fileinfo 是 filestatus 的扩展：返回 "状态\n详情"，详情为白板保存的文件名或失败原因代码。
    // 旧控制端继续用 filestatus 精确比较，不受影响。
    if(!strcmp(action,"fileinfo")){
        static const char *const status[]={"","uploading","ready","saved","failed"};
        char info[220];
        snprintf(info,sizeof info,"%s\n%s",status[t->stage],t->detail);
        return message(200,info);
    }
    return message(404,"route");
}

Reply classroom_file(Request *r,const char *room,int board,const char *action){
    char owner[32]="";
    if(board){
        char key[65];
        if(!room_key(room,key)||!constant_equal(key,r->device))return message(403,"denied");
        if(!active_board_session(room,r->epoch))return message(410,"reconnect");
    }else if(strcmp(r->client,"1")||!permitted(r->token,room,0,owner)||!room_key(room,(char[65]){0}))
        return message(403,"denied");
    pthread_mutex_lock(&transfer_lock);
    expire_transfers(now());
    Reply reply=transfer_action(r,room,owner,board,action);
    pthread_mutex_unlock(&transfer_lock);
    return reply;
}
