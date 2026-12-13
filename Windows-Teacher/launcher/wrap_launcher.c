// 原生外壳与内部程序使用不同的文件路径，释放负载时不能覆盖当前正在运行的启动器。
#include "../../Windows-Receiver/source/win.h"
#include "tag.h"

typedef struct {U cb;W *reserved,*desktop,*title;U x,y,width,height,xchars,ychars,fill,flags;unsigned short show,count;void *bytes;H in,out,err;} Startup;
typedef struct {H process,thread;U pid,tid;} Process;

extern int SHGetFolderPathW(H,int,H,U,W *);
extern U GetFileAttributesW(const W *);
extern int CreateDirectoryW(const W *,void *);
extern U GetCurrentProcessId(void);
extern U GetModuleFileNameW(H,W *,U);
extern int SetEnvironmentVariableW(const W *,const W *);
extern H CreateFileW(const W *,U,U,void *,U,U,H);
extern int WriteFile(H,const void *,U,U *,void *);
extern int FlushFileBuffers(H);
extern int DeleteFileW(const W *);
extern int MoveFileExW(const W *,const W *,U);
extern int CreateProcessW(const W *,W *,void *,void *,int,U,void *,const W *,Startup *,Process *);

extern const unsigned char app_data[];
extern const UP app_size;

static W selfPath[1024],cache[540],target[660],tempFile[700],cmdLine[800];
static Startup si;
static Process pi;

static void fail(const W *s){MessageBoxW(0,s,L"课堂白板教师端",0x10);ExitProcess(1);}
static int exists(const W *p){return GetFileAttributesW(p)!=(U)-1;}
static U wlen(const W *s){U n=0;while(s[n])n++;return n;}
static int wappend(W *dst,U cap,const W *src){
    U d=wlen(dst),i=0;
    while(src[i]){if(d+1>=cap){dst[d]=0;return 0;}dst[d++]=src[i++];}
    dst[d]=0;return 1;
}
static int wappend_u32(W *dst,U cap,U v){
    W rev[16],buf[16];U n=0;
    do{rev[n++]=(W)(L'0'+(v%10));v/=10;}while(v);
    for(U i=0;i<n;i++)buf[i]=rev[n-1-i];
    buf[n]=0;
    return wappend(dst,cap,buf);
}

void entry(void){
    U len=GetModuleFileNameW(0,selfPath,1024);
    if(len&&len<1024)SetEnvironmentVariableW(L"CLASSBOARD_TEACHER_LAUNCHER",selfPath);
    if(SHGetFolderPathW(0,0x801c,0,0,cache)<0)fail(L"无法打开当前用户的应用数据目录。");
    if(!wappend(cache,540,L"\\ClassBoardTeacher"))fail(L"应用数据目录路径过长。");
    CreateDirectoryW(cache,0);
    if(!wappend(cache,540,TAG))fail(L"应用数据目录路径过长。");
    CreateDirectoryW(cache,0);
    target[0]=0;
    if(!wappend(target,660,cache)||!wappend(target,660,L"\\ClassBoardTeacher.exe"))fail(L"程序路径过长。");
    if(!exists(target)){
        tempFile[0]=0;
        if(!wappend(tempFile,700,cache)||!wappend(tempFile,700,L"\\ClassBoardTeacher-")||
           !wappend_u32(tempFile,700,GetCurrentProcessId())||!wappend(tempFile,700,L".tmp"))
            fail(L"临时文件路径过长。");
        H h=CreateFileW(tempFile,0x40000000,0,0,2,0x80,0);
        if(h==(H)(IP)-1)fail(L"无法写入教师端程序。");
        UP pos=0;
        while(pos<app_size){
            U chunk=(app_size-pos)>1048576u?1048576u:(U)(app_size-pos),written=0;
            if(!WriteFile(h,app_data+pos,chunk,&written,0)||written!=chunk){
                CloseHandle(h);DeleteFileW(tempFile);fail(L"教师端程序写入失败，请检查磁盘空间。");
            }
            pos+=written;
        }
        int ok=FlushFileBuffers(h);
        CloseHandle(h);
        if(!ok||(!MoveFileExW(tempFile,target,8)&&!exists(target))){
            DeleteFileW(tempFile);fail(L"无法保存教师端程序。");
        }
        DeleteFileW(tempFile);
    }
    si.cb=sizeof(si);
    cmdLine[0]=0;
    if(!wappend(cmdLine,800,L"\"")||!wappend(cmdLine,800,target)||!wappend(cmdLine,800,L"\""))
        fail(L"启动命令过长。");
    if(!CreateProcessW(target,cmdLine,0,0,0,0,0,cache,&si,&pi))
        fail(L"无法启动教师端。请确认已安装 .NET Framework 4.8。");
    CloseHandle(pi.thread);CloseHandle(pi.process);
    ExitProcess(0);
}
