// 后台按软件槽位分开暂存更新。先核对上传摘要及包内元数据，再替换下载中心当前可见的包。
/* Serialized publishing; the live ZIP and its digest are one atomically replaced file. */
#include <openssl/evp.h>
#include <unistd.h>
#include <sys/stat.h>
#include "package_version_command.h"
#define UPDATE_CHUNK (1024u*1024u)
#define UPDATE_LIMIT (128u*UPDATE_CHUNK)
#define ASR_LIMIT (320u*UPDATE_CHUNK)
#define SCRIPT_LIMIT (2u*UPDATE_CHUNK)
static pthread_mutex_t release_lock=PTHREAD_MUTEX_INITIALIZER;
// 发布线程可在持有 release_lock 时写入摘要，轮询线程只取摘要锁，不等待整个包的校验。
static pthread_mutex_t receiver_hash_lock=PTHREAD_MUTEX_INITIALIZER;
static char cached_receiver_hash[65];
static int cached_receiver_loaded;
typedef struct { char id[33]; size_t bytes; } ReleaseUpload;
typedef struct {
    const char *id;
    const char *admin_prefix;
    const char *part_path;
    const char *live_path;
    const char *filename;
    const char *mime;
    size_t limit;
    const char *version_member;
} ReleaseSlot;
static const ReleaseSlot release_slots[]={
    {"receiver","release-","state/db/receiver.part","state/db/receiver.release","ClassBoard-Windows-Receiver.zip","application/zip",UPDATE_LIMIT,"ClassBoard.VERSION"},
    {"server","server-","state/db/server.part","state/db/server.release","ClassBoard-Linux-Server.zip","application/zip",UPDATE_LIMIT,"Linux/VERSION"},
    {"teacher","teacher-","state/db/teacher.part","state/db/teacher.release","ClassBoard-Windows-Teacher.zip","application/zip",UPDATE_LIMIT,"ClassBoard.VERSION"},
    {"asr","asr-","state/db/asr.part","state/db/asr.release","ClassBoard-ASR-Model.zip","application/zip",ASR_LIMIT,NULL},
    {"android","android-","state/db/android.part","state/db/android.release","ClassBoardTeacher-android.apk","application/vnd.android.package-archive",UPDATE_LIMIT,NULL},
    {"ios","ios-","state/db/ios.part","state/db/ios.release","ClassBoardTeacher-ios.ipa","application/octet-stream",UPDATE_LIMIT,NULL},
    {"scriptable","scriptable-","state/db/scriptable.part","state/db/scriptable.release","ClassBoard-iPhone-HD.scriptable","application/json; charset=utf-8",SCRIPT_LIMIT,NULL}
};
#define RELEASE_SLOT_COUNT ((int)(sizeof release_slots / sizeof release_slots[0]))
static ReleaseUpload slot_uploads[RELEASE_SLOT_COUNT];
static unsigned short zip16(const unsigned char *p){return p[0]|p[1]<<8;}
static unsigned zip32(const unsigned char *p){return zip16(p)|((unsigned)zip16(p+2)<<16);}
/* Inspect version metadata without expanding the archive. */
static int zip_package_version(FILE *f,const unsigned char *entry,unsigned directory,const char *member,char version[32]){
    size_t member_len=strlen(member);
    unsigned offset=zip32(entry+42),size=zip32(entry+24);
    unsigned char local[30];char name[64];
    if(zip16(entry+10)!=0||(zip16(entry+8)&1)||size==0||size>31||zip32(entry+20)!=size||
       (uint64_t)offset+sizeof local+member_len>directory||
       fseek(f,64L+offset,SEEK_SET)||fread(local,1,sizeof local,f)!=sizeof local||
       memcmp(local,"PK\3\4",4)||zip16(local+8)!=0||(zip16(local+6)&1)||
       zip16(local+26)!=member_len||fread(name,1,member_len,f)!=member_len||
       memcmp(name,member,member_len))return 0;
    unsigned extra=zip16(local+28);
    if((uint64_t)offset+sizeof local+member_len+extra+size>directory||
       fseek(f,extra,SEEK_CUR)||fread(version,1,size,f)!=size)return 0;
    while(size&&(version[size-1]=='\r'||version[size-1]=='\n'))size--;
    version[size]=0;
    return size>0&&version[0]>='0'&&version[0]<='9'&&
        strspn(version,"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-")==size;
}
/* Embed the parser so an existing server auto-updater needs only the new binary. */
static int read_mobile_or_model_version(int slot,char version[32]){
    static const char *const commands[]={
        PACKAGE_VERSION_COMMAND " asr", PACKAGE_VERSION_COMMAND " android",
        PACKAGE_VERSION_COMMAND " ios", PACKAGE_VERSION_COMMAND " scriptable"
    };
    FILE *reader=popen(commands[slot-3],"r");
    if(!reader)return 0;
    size_t n=fread(version,1,32,reader);
    int ok=pclose(reader)==0&&n<32;
    version[ok?n:0]=0;
    return ok;
}
static int full_zip(FILE *f,long size,int slot,char version[32]){
    if(slot==6)return size>0&&size<=(long)SCRIPT_LIMIT;
    const char *version_member=release_slots[slot].version_member;
    /* The first 64 bytes of our storage file hold its SHA-256. */
    unsigned char end[22],head[46];char name[512];
    int version_found=0,exe=0,asr_tok=0,asr_mdl=0,apk_man=0,apk_dex=0,ipa_app=0;
    if(size<22||fseek(f,64+size-22,SEEK_SET)||fread(end,1,22,f)!=22||
       memcmp(end,"PK\5\6",4)||zip32(end+4)||zip16(end+20)||
       zip16(end+8)!=zip16(end+10)||zip16(end+10)>4096||
       (uint64_t)zip32(end+16)+zip32(end+12)!=(unsigned long)size-22)return 0;
    if(fseek(f,64+zip32(end+16),SEEK_SET))return 0;
    for(unsigned i=0;i<zip16(end+10);i++){
        if(fread(head,1,46,f)!=46||memcmp(head,"PK\1\2",4))return 0;
        unsigned n=zip16(head+28);
        if(!n||n>=sizeof name||fread(name,1,n,f)!=n||memchr(name,0,n))return 0;
        name[n]=0;
        if(version_member&&!strcmp(name,version_member)){
            long position=ftell(f);
            if(version_found++||position<0||!zip_package_version(f,head,zip32(end+16),version_member,version)||
               fseek(f,position,SEEK_SET))return 0;
        }
        if(slot==3){
            const char *base=strrchr(name,'/');base=base?base+1:name;
            if(!strcmp(base,"tokens.txt"))asr_tok++;
            if(!strcmp(base,"sensevoice.onnx")||!strcmp(base,"model.int8.onnx")||!strcmp(base,"model.onnx")||!strcmp(base,"paraformer.onnx"))asr_mdl++;
        }else if(slot==4){
            if(!strcmp(name,"AndroidManifest.xml"))apk_man++;
            if(!strcmp(name,"classes.dex"))apk_dex++;
        }else if(slot==5){
            if(!strncmp(name,"Payload/",8))ipa_app++;
        }else if(slot==2 ? !strcmp(name,"ClassBoardTeacher.exe") : slot==1 ? !strcmp(name,"Linux/deploy.sh") :
           (!strcmp(name,"白板端/ClassBoard.exe")||!strcmp(name,"ClassBoard.exe")))exe++;
        if(fseek(f,zip16(head+30)+zip16(head+32),SEEK_CUR))return 0;
    }
    if(ftell(f)!=64+size-22)return 0;
    if(slot==3)return asr_tok>=1&&asr_mdl>=1;
    if(slot==4)return apk_man>=1&&apk_dex>=1;
    if(slot==5)return ipa_app>=1;
    return exe==1;
}
static int match_admin_slot(const char *action,const char **op_out){
    for(int i=0;i<RELEASE_SLOT_COUNT;i++){
        size_t plen=strlen(release_slots[i].admin_prefix);
        if(!strncmp(action,release_slots[i].admin_prefix,plen)){*op_out=action+plen;return i;}
    }
    return -1;
}
// 会话编号区分并行打开的上传页面，偏移用于核对分块顺序。发布阶段才校验整包。
static Reply upload_release(Request *r,const char *op,int slot){
    if(slot<0||slot>=RELEASE_SLOT_COUNT)return message(404,"route");
    ReleaseUpload *upload=&slot_uploads[slot];
    const ReleaseSlot *s=&release_slots[slot];
    if(!strcmp(op,"begin")){
        FILE *f=fopen(s->part_path,"wb");if(!f)return message(500,"storage");
        char blank[64]={0};int ok=fwrite(blank,1,64,f)==64;if(fclose(f)||!ok)return message(500,"storage");
        random_hex(upload->id,16);upload->bytes=0;return message(200,upload->id);
    }
    if(!is_hex(r->epoch,32)||!constant_equal(r->epoch,upload->id))return message(409,"upload-replaced");
    if(!strcmp(op,"chunk")){
        char pos[32];snprintf(pos,sizeof pos,"%zu",upload->bytes);
        if(strcmp(pos,r->rev)||!r->length||r->length>UPDATE_CHUNK||upload->bytes+r->length>s->limit)return message(409,"offset");
        FILE *f=fopen(s->part_path,"rb+");if(!f)return message(500,"storage");
        int ok=!fseek(f,64+upload->bytes,SEEK_SET)&&fwrite(r->body,1,r->length,f)==r->length;
        if(fclose(f)||!ok)return message(500,"storage");
        upload->bytes+=r->length;return message(200,"ok");
    }
    if(strcmp(op,"publish")||r->length!=64||!is_hex((char*)r->body,64))return message(400,"digest");
    FILE *f=fopen(s->part_path,"rb+");if(!f)return message(500,"storage");
    char ver[32]="";
    int ok=full_zip(f,(long)upload->bytes,slot,ver)&&!fseek(f,64,SEEK_SET);
    EVP_MD_CTX *ctx=EVP_MD_CTX_new();ok=ok&&ctx&&EVP_DigestInit_ex(ctx,EVP_sha256(),NULL);
    unsigned char buf[32768],md[32];char hex[65];size_t n;
    while(ok&&(n=fread(buf,1,sizeof buf,f)))ok=EVP_DigestUpdate(ctx,buf,n);
    ok=ok&&!ferror(f)&&EVP_DigestFinal_ex(ctx,md,NULL);EVP_MD_CTX_free(ctx);
    if(ok){for(int i=0;i<32;i++)sprintf(hex+2*i,"%02x",md[i]);ok=!strcmp(hex,(char*)r->body);}
    if(!ok){fclose(f);return message(400,"invalid-package");}
    if(slot>=3&&!read_mobile_or_model_version(slot,ver)){
        fclose(f);return message(400,slot==5?"ipa-version":"package-metadata");
    }
    rewind(f);ok=fwrite(hex,1,64,f)==64&&!fflush(f)&&!fsync(fileno(f));if(fclose(f)||!ok||rename(s->part_path,s->live_path))return message(500,"storage");
    if(slot==0){
        pthread_mutex_lock(&receiver_hash_lock);
        memcpy(cached_receiver_hash,hex,65);
        cached_receiver_loaded=1;
        pthread_mutex_unlock(&receiver_hash_lock);
    }
    if(slot==1){upload->id[0]=0;return message(200,hex);}
    char vpath[64];
    snprintf(vpath,sizeof vpath,"state/db/%s.ver",s->id);
    FILE *vf=fopen(vpath,"wb");if(vf){fwrite(ver,1,strlen(ver),vf);fclose(vf);}
    upload->id[0]=0;return message(200,hex);
}
/* 缓存当前已发布的白板更新包 SHA-256，首次查询从已发布文件读取，此后由发布线程更新。 */
int receiver_release_hash(char out[65]){
    pthread_mutex_lock(&receiver_hash_lock);
    if(!cached_receiver_loaded){
        cached_receiver_loaded=1;
        FILE *f=fopen(release_slots[0].live_path,"rb");
        if(f){
            char h[65]={0};
            if(fread(h,1,64,f)==64&&is_hex(h,64))memcpy(cached_receiver_hash,h,65);
            fclose(f);
        }
    }
    int ok=cached_receiver_hash[0]!=0;
    if(ok)memcpy(out,cached_receiver_hash,65);
    pthread_mutex_unlock(&receiver_hash_lock);
    return ok;
}
static Reply read_release(Request *r,int meta,int slot_idx){
    /* Legacy slot_idx mapping: 0=receiver(0), 1=teacher(2), 2=asr(3) */
    int idx=slot_idx==2?3:slot_idx==1?2:0;
    FILE *f=fopen(release_slots[idx].live_path,"rb");if(!f)return message(404,"no-release");
    char hash[65]={0};long size;
    if(fread(hash,1,64,f)!=64||fseek(f,0,SEEK_END)||(size=ftell(f)-64)<=0){fclose(f);return message(500,"storage");}
    if(meta){char line[96];snprintf(line,sizeof line,"%s|%ld",hash,size);fclose(f);return message(200,line);}
    if(r->length!=64||memcmp(hash,r->body,64)){fclose(f);return message(409,"release-changed");}
    char *end;long off=strtol(r->rev,&end,10);if(!*r->rev||*end||off<0||off>=size||fseek(f,64+off,SEEK_SET)){fclose(f);return message(400,"offset");}
    size_t n=(size-off)>UPDATE_CHUNK?UPDATE_CHUNK:(size_t)(size-off);unsigned char *b=malloc(n);
    if(!b||fread(b,1,n,f)!=n){free(b);fclose(f);return message(500,"storage");}
    fclose(f);return (Reply){.code=200,.type="application/octet-stream",.data=b,.length=n};
}
// 下载卡片显示槽位中的安装包版本，服务进程实际版本另由 /version 报告。
static Reply downloads_list_json(void){
    char out[4096];int pos=0;
    pos+=snprintf(out+pos,sizeof out-pos,"{\"items\":[");
    for(int i=0;i<RELEASE_SLOT_COUNT;i++){
        const ReleaseSlot *s=&release_slots[i];
        char hash[65]="",ver[32]="",vpath[64];long size=0;long long updated=0;int ready=0;
        FILE *f=fopen(s->live_path,"rb");
        if(f){
            struct stat st;
            if(fread(hash,1,64,f)==64&&!fseek(f,0,SEEK_END)){size=ftell(f)-64;if(size>0){hash[64]=0;ready=1;}}
            if(ready&&!fstat(fileno(f),&st))updated=(long long)st.st_mtime;
            if(ready&&s->version_member&&!full_zip(f,size,i,ver))ver[0]=0;
            fclose(f);
        }
        if(ready&&!ver[0]&&i!=1){
            snprintf(vpath,sizeof vpath,"state/db/%s.ver",s->id);
            FILE *vf=fopen(vpath,"rb");
            if(vf){
                size_t vn=fread(ver,1,sizeof ver-1,vf);fclose(vf);
                while(vn&&(ver[vn-1]=='\n'||ver[vn-1]=='\r'||ver[vn-1]==' '))vn--;
                ver[vn]=0;
                if(strspn(ver,"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-")!=vn)ver[0]=0;
            }
        }
        /* updated 为槽位文件最近上架时间戳（Unix 秒），供下载中心展示新版本上架时间。 */
        pos+=snprintf(out+pos,sizeof out-pos,"%s{\"id\":\"%s\",\"filename\":\"%s\",\"ready\":%s,\"size\":%ld,\"sha256\":\"%s\",\"version\":\"%s\",\"updated\":%lld}",
            i?",":"",s->id,s->filename,ready?"true":"false",ready?size:0L,ready?hash:"",ready?ver:"",ready?updated:0LL);
    }
    pos+=snprintf(out+pos,sizeof out-pos,"]}");
    return bytes(200,"application/json; charset=utf-8",out,(size_t)pos);
}
// 按块发送已打开的文件，控制并发下载时的内存占用。
static Reply stream_download(const char *id){
    for(int i=0;i<RELEASE_SLOT_COUNT;i++){
        const ReleaseSlot *s=&release_slots[i];
        if(strcmp(id,s->id))continue;
        FILE *f=fopen(s->live_path,"rb");if(!f)return message(404,"not-uploaded");
        char hash[65]={0};long size=0;
        if(fread(hash,1,64,f)!=64||fseek(f,0,SEEK_END)||(size=ftell(f)-64)<=0){fclose(f);return message(500,"storage");}
        fclose(f);
        Reply res={.code=200,.type=(char *)s->mime,.data=NULL,.length=(size_t)size,.file_offset=64};
        snprintf(res.file_path,sizeof res.file_path,"%s",s->live_path);
        snprintf(res.extra,sizeof res.extra,"Content-Disposition: attachment; filename=\"%s\"\r\n",s->filename);
        return res;
    }
    return message(404,"route");
}
