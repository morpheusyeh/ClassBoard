// 文件接收使用独立线程，避免大文件下载阻塞白板轮询。只有落盘完成后才能向教师报告保存成功。
/* Authenticated file delivery runs off the playback and UI threads. */
extern L SHGetKnownFolderPath(const Guid *,U,H,W **);
extern void CoTaskMemFree(void *);
static volatile U savingDownloads;
static const Guid downloadsFolder={0x374de290,0x123f,0x4565,{0x91,0x64,0x39,0xc4,0x92,0x5e,0x46,0x7b}};

static int file_name_valid(const W *name){
    int length=0,stem=0;
    for(;name[length];length++){
        W c=name[length];
        if(c<32||c==127||c=='<'||c=='>'||c==':'||c=='"'||c=='/'||c=='\\'||c=='|'||c=='?'||c=='*')return 0;
    }
    if(!length||name[0]=='.'||name[0]==' '||name[length-1]=='.'||name[length-1]==' ')return 0;
    while(name[stem]&&name[stem]!='.')stem++;
    while(stem&&name[stem-1]==' ')stem--;
    if(stem>=3&&stem<=7){
        char upper[8]={0};
        for(int i=0;i<stem;i++){
            W c=name[i];
            upper[i]=c>127?'?':(c>='a'&&c<='z'?(char)(c-32):(char)c);
        }
        if(!strcmp(upper,"CON")||!strcmp(upper,"PRN")||!strcmp(upper,"AUX")||!strcmp(upper,"NUL")||!strcmp(upper,"CONIN$")||!strcmp(upper,"CONOUT$"))return 0;
        if(stem==4&&(!strncmp(upper,"COM",3)||!strncmp(upper,"LPT",3))&&
           ((name[3]>='1'&&name[3]<='9')||name[3]==0xb9||name[3]==0xb2||name[3]==0xb3))return 0;
    }
    return 1;
}

static void file_mark_download(const W *path){
    W stream[1024];
    int length=_snwprintf(stream,1024,L"%ls:Zone.Identifier",path);
    if(length<0||length>=1024)return;
    H zone=CreateFileW(stream,0x40000000,0,0,2,0x80,0);
    if(zone==(H)(IP)-1)return;
    const char mark[]="[ZoneTransfer]\r\nZoneId=3\r\n";
    U written;
    WriteFile(zone,mark,sizeof mark-1,&written,0);
    CloseHandle(zone);
}

// saved 非空时写回最终文件名（同名时带“ (n)”后缀），供回执告诉教师实际保存的名字。
static int save_download_name(const W *temporary,const W *directory,const W *name,W saved[260]){
    const W *ext=name;
    for(const W *p=name;*p;p++)if(*p=='.')ext=p;
    const W *end=name;
    while(*end)end++;
    if(ext==name)ext=end;
    W base[241],path[1024];
    size_t stem=(size_t)(ext-name);
    memcpy(base,name,stem*sizeof(W));base[stem]=0;
    for(int suffix=0;suffix<100;suffix++){
        int n=suffix?_snwprintf(path,1024,L"%ls\\%ls (%d)%ls",directory,base,suffix,ext):
            _snwprintf(path,1024,L"%ls\\%ls",directory,name);
        if(n<0||n>=1024)return 0;
        if(MoveFileExW(temporary,path,8)){
            if(saved){
                int m=suffix?_snwprintf(saved,260,L"%ls (%d)%ls",base,suffix,ext):_snwprintf(saved,260,L"%ls",name);
                if(m<0||m>=260)saved[0]=0;
            }
            return 1;
        }
        U error=GetLastError();
        if(error!=80&&error!=183)return 0;
    }
    return 0;
}

// 生成回执详情：成功时为最终文件名（UTF-8，按字符边界截断），失败时为原因代码
// disk-full / denied / name / write，由控制端翻译成中文。
static void file_detail(int saved,const W *leaf,U error,char *out,int cap){
    out[0]=0;
    if(saved){
        char full[800];
        if(!leaf||!leaf[0]||WideCharToMultiByte(65001,0,leaf,-1,full,sizeof full,0,0)<=0)return;
        int n=0;
        while(full[n]&&n<cap-1)n++;
        while(n>0&&full[n]&&(full[n]&0xc0)==0x80)n--;
        memcpy(out,full,n);out[n]=0;return;
    }
    sprintf(out,"%s",error==112||error==39?"disk-full":error==5||error==32?"denied":error==123?"name":"write");
}

#include "file_chunk.h"

/* -1 means the transport can retry, 0 means the file could not be saved, 1 means saved. */
// 分块先写临时文件，完整写入并关闭后再确定最终文件名，避免半成品出现在下载目录。
// detail 写回保存结果详情（见 file_detail），只在返回 0/1 时有效。
static int fetch_download(CloudClient *c,const char *id,int size,const W *name,char detail[160]){
    W *directory=0,temporary[1024],wideId[33],leaf[260]={0};
    U error=0;
    if(!file_name_valid(name)){file_detail(0,0,123,detail,160);return 0;}
    if(SHGetKnownFolderPath(&downloadsFolder,0x8000,0,&directory)<0||!directory){file_detail(0,0,3,detail,160);return 0;}
    wide(id,wideId,33);
    int length=_snwprintf(temporary,1024,L"%ls\\.ClassBoard-%ls.part",directory,wideId);
    if(length<0||length>=1024){CoTaskMemFree(directory);file_detail(0,0,123,detail,160);return 0;}
    H file=CreateFileW(temporary,0x40000000,0,0,2,0x80,0);
    if(file==(H)(IP)-1){file_detail(0,0,GetLastError(),detail,160);CoTaskMemFree(directory);return 0;}
    int result=-1,offset=0;
    while(offset<size&&c->generation==__atomic_load_n(&cloudGeneration,__ATOMIC_ACQUIRE)){
        int wanted=size-offset>1048576?1048576:size-offset;
        unsigned char *data=read_file_chunk(c,id,offset,wanted);
        if(!data)break;
        U written;
        int ok=WriteFile(file,data,(U)wanted,&written,0)&&written==(U)wanted;
        free(data);
        if(!ok){error=GetLastError();result=0;break;}
        offset+=wanted;
    }
    int flushed=offset==size&&FlushFileBuffers(file);
    int closed=CloseHandle(file);
    if(offset==size&&c->generation==__atomic_load_n(&cloudGeneration,__ATOMIC_ACQUIRE)){
        if(flushed&&closed){
            file_mark_download(temporary);
            result=save_download_name(temporary,directory,name,leaf);
            if(!result)error=GetLastError();
        }else{error=GetLastError();result=0;}
    }
    if(result!=1)DeleteFileW(temporary);
    if(result>=0)file_detail(result,leaf,error,detail,160);
    CoTaskMemFree(directory);
    return result;
}

static U file_receiver_thread(void *arg){
    CloudClient *c=arg;
    c->session=WinHttpOpen(L"ClassBoard/2.0",4,0,0,0);
    if(c->session){
        WinHttpSetTimeouts(c->session,3500,3500,12000,12000);
        c->connection=WinHttpConnect(c->session,c->whost,c->port,0);
    }
    // ack = id + '1'/'0' + 可选 "\n详情"。旧服务端只接受 33 字节，收到 400 时去掉详情重发。
    char ack[34+160]="";
    while(c->connection&&c->generation==__atomic_load_n(&cloudGeneration,__ATOMIC_ACQUIRE)){
        unsigned char *data=0;int size=0;
        int code=cloud_call(c,ack[0]?"fileack":"fileoffer",ack,310,&data,&size);
        if(code==403||code==410||(code==404&&!ack[0])){free(data);break;}
        if(ack[0]){
            if(code==200||code==404)ack[0]=0;
            else if(code==400&&ack[33])ack[33]=0;
        }else if(code==200&&data){
            char *id=(char *)data,*len=strchr(id,'\n');
            char *name=len?strchr(len+1,'\n'):0;
            int bytes=0;
            if(name){
                *len++=0;*name++=0;
                if(ishexstr(id,32)&&decimal(len,&bytes)&&bytes>0&&bytes<=512*1024*1024){
                    W decoded[241]={0};
                    __atomic_add_fetch(&savingDownloads,1,__ATOMIC_RELEASE);
                    char detail[160]="name";
                    int saved=MultiByteToWideChar(65001,8,name,-1,decoded,241)?fetch_download(c,id,bytes,decoded,detail):0;
                    __atomic_sub_fetch(&savingDownloads,1,__ATOMIC_RELEASE);
                    if(saved>=0)sprintf(ack,detail[0]?"%s%c\n%s":"%s%c",id,saved?'1':'0',detail);
                }
            }
        }
        free(data);
        for(int i=0;i<(ack[0]?2:12)&&c->generation==__atomic_load_n(&cloudGeneration,__ATOMIC_ACQUIRE);i++)Sleep(250);
    }
    if(c->connection)WinHttpCloseHandle(c->connection);
    if(c->session)WinHttpCloseHandle(c->session);
    free(c);return 0;
}

static void start_file_receiver(const CloudClient *source){
    CloudClient *c=malloc(sizeof *c);if(!c)return;
    *c=*source;c->connection=0;c->session=0;
    H thread=CreateThread(0,0,file_receiver_thread,c,0,0);
    if(thread)CloseHandle(thread);else free(c);
}
