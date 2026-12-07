/* Serialized publishing; the live ZIP and its digest are one atomically replaced file. */
#include <openssl/evp.h>
#include <unistd.h>
#define UPDATE_CHUNK (1024u*1024u)
#define UPDATE_LIMIT (128u*UPDATE_CHUNK)
#define ASR_LIMIT (320u*UPDATE_CHUNK)
static pthread_mutex_t release_lock=PTHREAD_MUTEX_INITIALIZER;
typedef struct { char id[33]; size_t bytes; } ReleaseUpload;
static ReleaseUpload receiver_upload, server_upload, teacher_upload, asr_upload;
static unsigned short zip16(const unsigned char *p){return p[0]|p[1]<<8;}
static unsigned zip32(const unsigned char *p){return zip16(p)|((unsigned)zip16(p+2)<<16);}
static int full_zip(FILE *f,long size,int server){
    /* The first 64 bytes of our storage file hold its SHA-256. */
    unsigned char end[22],head[46];char name[512];int exe=0,asr_tok=0,asr_mdl=0;
    if(size<22||fseek(f,64+size-22,SEEK_SET)||fread(end,1,22,f)!=22||
       memcmp(end,"PK\5\6",4)||zip32(end+4)||zip16(end+20)||
       zip16(end+8)!=zip16(end+10)||zip16(end+10)>2048||
       (uint64_t)zip32(end+16)+zip32(end+12)!=(unsigned long)size-22)return 0;
    if(fseek(f,64+zip32(end+16),SEEK_SET))return 0;
    for(unsigned i=0;i<zip16(end+10);i++){
        if(fread(head,1,46,f)!=46||memcmp(head,"PK\1\2",4))return 0;
        unsigned n=zip16(head+28);
        if(!n||n>=sizeof name||fread(name,1,n,f)!=n||memchr(name,0,n))return 0;
        name[n]=0;
        if(server==3){
            const char *base=strrchr(name,'/');base=base?base+1:name;
            if(!strcmp(base,"tokens.txt"))asr_tok++;
            if(!strcmp(base,"sensevoice.onnx")||!strcmp(base,"model.int8.onnx")||!strcmp(base,"model.onnx")||!strcmp(base,"paraformer.onnx"))asr_mdl++;
        }else if(server==2 ? !strcmp(name,"ClassBoardTeacher.exe") : server==1 ? !strcmp(name,"Linux/deploy.sh") :
           (!strcmp(name,"白板端/ClassBoard.exe")||!strcmp(name,"ClassBoard.exe")))exe++;
        if(fseek(f,zip16(head+30)+zip16(head+32),SEEK_CUR))return 0;
    }
    return (server==3?(asr_tok>=1&&asr_mdl>=1):exe==1)&&ftell(f)==64+size-22;
}
static Reply upload_release(Request *r,const char *op,int server){
    ReleaseUpload *upload=server==3?&asr_upload:server==2?&teacher_upload:server?&server_upload:&receiver_upload;
    const char *tmp=server==3?"state/db/asr.part":server==2?"state/db/teacher.part":server?"state/db/server.part":"state/db/receiver.part";
    const char *live=server==3?"state/db/asr.release":server==2?"state/db/teacher.release":server?"state/db/server.release":"state/db/receiver.release";
    size_t limit=server==3?ASR_LIMIT:UPDATE_LIMIT;
    if(!strcmp(op,"begin")){
        FILE *f=fopen(tmp,"wb");if(!f)return message(500,"storage");
        char blank[64]={0};int ok=fwrite(blank,1,64,f)==64;if(fclose(f)||!ok)return message(500,"storage");
        random_hex(upload->id,16);upload->bytes=0;return message(200,upload->id);
    }
    if(!is_hex(r->epoch,32)||!constant_equal(r->epoch,upload->id))return message(409,"upload-replaced");
    if(!strcmp(op,"chunk")){
        char pos[32];snprintf(pos,sizeof pos,"%zu",upload->bytes);
        if(strcmp(pos,r->rev)||!r->length||r->length>UPDATE_CHUNK||upload->bytes+r->length>limit)return message(409,"offset");
        FILE *f=fopen(tmp,"rb+");if(!f)return message(500,"storage");
        int ok=!fseek(f,64+upload->bytes,SEEK_SET)&&fwrite(r->body,1,r->length,f)==r->length;
        if(fclose(f)||!ok)return message(500,"storage");
        upload->bytes+=r->length;return message(200,"ok");
    }
    if(strcmp(op,"publish")||r->length!=64||!is_hex((char*)r->body,64))return message(400,"digest");
    FILE *f=fopen(tmp,"rb+");if(!f)return message(500,"storage");
    int ok=full_zip(f,(long)upload->bytes,server)&&!fseek(f,64,SEEK_SET);
    EVP_MD_CTX *ctx=EVP_MD_CTX_new();ok=ok&&ctx&&EVP_DigestInit_ex(ctx,EVP_sha256(),NULL);
    unsigned char buf[32768],md[32];char hex[65];size_t n;
    while(ok&&(n=fread(buf,1,sizeof buf,f)))ok=EVP_DigestUpdate(ctx,buf,n);
    ok=ok&&!ferror(f)&&EVP_DigestFinal_ex(ctx,md,NULL);EVP_MD_CTX_free(ctx);
    if(ok){for(int i=0;i<32;i++)sprintf(hex+2*i,"%02x",md[i]);ok=!strcmp(hex,(char*)r->body);}
    if(!ok){fclose(f);return message(400,"invalid-package");}
    rewind(f);ok=fwrite(hex,1,64,f)==64&&!fflush(f)&&!fsync(fileno(f));if(fclose(f)||!ok||rename(tmp,live))return message(500,"storage");
    upload->id[0]=0;return message(200,hex);
}
static Reply read_release(Request *r,int meta,int slot){
    const char *path=slot==2?"state/db/asr.release":slot==1?"state/db/teacher.release":"state/db/receiver.release";
    FILE *f=fopen(path,"rb");if(!f)return message(404,"no-release");
    char hash[65]={0};long size;
    if(fread(hash,1,64,f)!=64||fseek(f,0,SEEK_END)||(size=ftell(f)-64)<=0){fclose(f);return message(500,"storage");}
    if(meta){char line[96];snprintf(line,sizeof line,"%s|%ld",hash,size);fclose(f);return message(200,line);}
    if(r->length!=64||memcmp(hash,r->body,64)){fclose(f);return message(409,"release-changed");}
    char *end;long off=strtol(r->rev,&end,10);if(!*r->rev||*end||off<0||off>=size||fseek(f,64+off,SEEK_SET)){fclose(f);return message(400,"offset");}
    size_t n=(size-off)>UPDATE_CHUNK?UPDATE_CHUNK:(size_t)(size-off);unsigned char *b=malloc(n);
    if(!b||fread(b,1,n,f)!=n){free(b);fclose(f);return message(500,"storage");}
    fclose(f);return (Reply){.code=200,.type="application/octet-stream",.data=b,.length=n};
}
