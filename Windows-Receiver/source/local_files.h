// 直传文件按偏移写入临时文件。2 GiB 的结束偏移超出有符号 32 位范围，比较时须保留完整数值。
/* LAN uploads use the same Downloads finalization as cloud delivery. */
typedef struct {
    char id[33];
    W name[241],partial[1024];
    W *directory;
    H file;
    unsigned size,offset; /* The final offset can equal 2^31. */
    int saved;
    char detail[150]; /* 保存后的文件名或失败原因代码，供 fileinfo 回执。 */
    uint64_t expires;
} LocalFile;
static UP localFileLock;
static LocalFile localFiles[4];
extern unsigned char TryAcquireSRWLockExclusive(void *);
extern char *strcpy(char *,const char *);

static void local_file_drop(LocalFile *transfer){
    if(transfer->file){
        CloseHandle(transfer->file);
        __atomic_sub_fetch(&savingDownloads,1,__ATOMIC_RELEASE);
    }
    if(transfer->partial[0])DeleteFileW(transfer->partial);
    if(transfer->directory)CoTaskMemFree(transfer->directory);
    memset(transfer,0,sizeof *transfer);
}
static void expire_local_files(uint64_t tick){
    for(size_t i=0;i<sizeof localFiles/sizeof *localFiles;i++)
        if(localFiles[i].expires&&tick>=localFiles[i].expires)local_file_drop(localFiles+i);
}
static void poll_local_files(void){
    if(!TryAcquireSRWLockExclusive(&localFileLock))return;
    expire_local_files(GetTickCount64());
    ReleaseSRWLockExclusive(&localFileLock);
}
static int local_file_begin(unsigned char *body,int size,char result[160]){
    char *text=(char*)body,*line=strchr(text,'\n');
    unsigned length;
    if(!line||strlen(text)!=(size_t)size){sprintf(result,"file-size");return 400;}
    *line++=0;
    if(!unsigned_limit(text,LAN_FILE_LIMIT,&length)||length<1){sprintf(result,"file-size");return 400;}
    W name[241];
    if(strlen(line)>240||!MultiByteToWideChar(65001,8,line,-1,name,241)||!file_name_valid(name)){
        sprintf(result,"file-name");return 400;
    }
    LocalFile *transfer=0;
    for(size_t i=0;i<sizeof localFiles/sizeof *localFiles;i++){
        if(localFiles[i].file){sprintf(result,"file-busy");return 409;}
        if(!transfer||localFiles[i].expires<transfer->expires)transfer=localFiles+i;
    }
    local_file_drop(transfer);
    W *directory=0;
    unsigned char bytes[16];
    if(BCryptGenRandom(0,bytes,sizeof bytes,2)<0||SHGetKnownFolderPath(&downloadsFolder,0x8000,0,&directory)<0||!directory){
        sprintf(result,"storage");return 503;
    }
    transfer->directory=directory;
    lan_hex(bytes,sizeof bytes,transfer->id);
    W wideId[33];wide(transfer->id,wideId,33);
    int n=_snwprintf(transfer->partial,1024,L"%ls\\.ClassBoard-%ls.part",directory,wideId);
    if(n<0||n>=1024){
        transfer->partial[0]=0;local_file_drop(transfer);sprintf(result,"storage");return 503;
    }
    H file=CreateFileW(transfer->partial,0x40000000,0,0,1,0x80,0);
    if(file==(H)(IP)-1){
        transfer->partial[0]=0;local_file_drop(transfer);sprintf(result,"storage");return 503;
    }
    transfer->file=file;transfer->size=length;
    __atomic_add_fetch(&savingDownloads,1,__ATOMIC_RELEASE);
    transfer->expires=GetTickCount64()+1800000;
    for(size_t i=0;;i++){transfer->name[i]=name[i];if(!name[i])break;}
    strcpy(result,transfer->id);return 200;
}
static int local_file_operation(const char *route,unsigned char *body,int size,int offset,char result[160]){
    if(!strcmp(route,"filefeatures")){strcpy(result,"file1");return 200;}
    if(!strcmp(route,"filebegin"))return local_file_begin(body,size,result);
    int chunk=!strcmp(route,"filechunk");
    if(size<32||(!chunk&&size!=32)){strcpy(result,"file-id");return 400;}
    char id[33];memcpy(id,body,32);id[32]=0;
    if(!ishexstr(id,32)){strcpy(result,"file-id");return 400;}
    LocalFile *t=0;
    for(size_t i=0;i<sizeof localFiles/sizeof *localFiles;i++)
        if(!strcmp(localFiles[i].id,id)){t=localFiles+i;break;}
    if(!t){strcpy(result,"file-missing");return 404;}
    if(chunk){
        int bytes=size-32;
        if(!t->file||offset<0||(unsigned)offset!=t->offset||bytes<=0||(unsigned)bytes>t->size-t->offset){strcpy(result,"file-offset");return 409;}
        U written;
        if(!WriteFile(t->file,body+32,(U)bytes,&written,0)||written!=(U)bytes){
            local_file_drop(t);strcpy(result,"storage");return 503;
        }
        t->offset+=bytes;t->expires=GetTickCount64()+1800000;
    }else if(!strcmp(route,"filefinish")){
        if(t->file){
            if(t->offset!=t->size){strcpy(result,"file-incomplete");return 409;}
            int flushed=FlushFileBuffers(t->file),closed=CloseHandle(t->file);
            t->file=0;
            W leaf[260]={0};U error=0;
            if(flushed&&closed){
                file_mark_download(t->partial);
                t->saved=save_download_name(t->partial,t->directory,t->name,leaf);
                if(!t->saved)error=GetLastError();
            }else error=GetLastError();
            file_detail(t->saved,leaf,error,t->detail,sizeof t->detail);
            if(!t->saved)DeleteFileW(t->partial);
            t->partial[0]=0;t->expires=GetTickCount64()+600000;
            __atomic_sub_fetch(&savingDownloads,1,__ATOMIC_RELEASE);
        }
        if(!t->saved){strcpy(result,"storage");return 503;}
    }else if(!strcmp(route,"filecancel")){
        if(t->file)local_file_drop(t);
    }else if(!strcmp(route,"filestatus")){
        strcpy(result,t->file?"uploading":t->saved?"saved":"failed");return 200;
    }else if(!strcmp(route,"fileinfo")){
        /* 扩展状态：“状态\n详情”，详情不超过 149 字节，result 缓冲区为 160。 */
        sprintf(result,"%s\n%s",t->file?"uploading":t->saved?"saved":"failed",t->file?"":t->detail);return 200;
    }
    strcpy(result,"ok");return 200;
}
static int local_file_action(const char *route,unsigned char *body,int size,int offset,char result[160]){
    AcquireSRWLockExclusive(&localFileLock);
    expire_local_files(GetTickCount64());
    int code=local_file_operation(route,body,size,offset,result);
    ReleaseSRWLockExclusive(&localFileLock);
    return code;
}
