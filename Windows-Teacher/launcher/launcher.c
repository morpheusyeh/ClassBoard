// 启动入口负责查找并运行教师端负载，业务界面和账号会话由内部程序维护。
#include "../../Windows-Receiver/source/win.h"
#include "tag.h"
typedef struct {U cb;W *reserved,*desktop,*title;U x,y,width,height,xchars,ychars,fill,flags;unsigned short show,count;void *bytes;H in,out,err;} Startup;
typedef struct {H process,thread;U pid,tid;} Process;
typedef struct {U size;void *descriptor;int inherit;} Security;
extern int SHGetFolderPathW(H,int,H,U,W *);
extern U GetWindowsDirectoryW(W *,U);
extern U GetFileAttributesW(const W *);
extern int CreateDirectoryW(const W *,void *);
extern U GetCurrentProcessId(void);
extern U GetLastError(void);
extern H CreateFileW(const W *,U,U,void *,U,U,H);
extern int WriteFile(H,const void *,U,U *,void *);
extern int DeleteFileW(const W *);
extern int RemoveDirectoryW(const W *);
extern int MoveFileExW(const W *,const W *,U);
extern int CreateProcessW(const W *,W *,void *,void *,int,U,void *,const W *,Startup *,Process *);
extern U WaitForSingleObject(H,U);
extern int GetExitCodeProcess(H,U *);
extern W *_wcscpy(W *,const W *);
extern W *wcscpy(W *,const W *);
extern W *wcscat(W *,const W *);
extern int _snwprintf(W *,size_t,const W *,...);
typedef struct {const W *name;const unsigned char *data;UP size;} Payload;
extern const Payload files[];
static W cache[540],stage[600],target[660],built[660],compiler[540],path[700],logname[660],info[1100],cmd[1600];
static void fail(const W *s){MessageBoxW(0,s,L"课堂白板教师端",0x10);ExitProcess(1);}
static int exists(const W *p){return GetFileAttributesW(p)!=(U)-1;}
static int launch(const W *app,const W *arg,const W *dir,H log){
    Startup si={0};Process pi={0};si.cb=sizeof(si);
    if(log){si.flags=0x100;si.out=si.err=log;}
    _snwprintf(cmd,1600,L"\"%ls\" %ls",app,arg);
    if(!CreateProcessW(app,cmd,0,0,!!log,log?0x08000000:0,0,dir,&si,&pi))return 0;
    CloseHandle(pi.thread);U code=0;
    if(log){WaitForSingleObject(pi.process,(U)-1);if(!GetExitCodeProcess(pi.process,&code))code=1;}
    CloseHandle(pi.process);return !code;
}
extern U GetModuleFileNameW(H,W *,U);
extern int SetEnvironmentVariableW(const W *,const W *);
void entry(void){
    W self[1024];U length=GetModuleFileNameW(0,self,1024);
    if(length&&length<1024)SetEnvironmentVariableW(L"CLASSBOARD_TEACHER_LAUNCHER",self);
    if(SHGetFolderPathW(0,0x801c,0,0,cache)<0)fail(L"无法打开当前用户的应用数据目录。");
    wcscat(cache,L"\\ClassBoardTeacher");CreateDirectoryW(cache,0);
    wcscat(cache,TAG);CreateDirectoryW(cache,0);
    _snwprintf(target,660,L"%ls\\ClassBoardTeacher.exe",cache);
    if(!exists(target)){
        if(!GetWindowsDirectoryW(compiler,260))fail(L"无法读取 Windows 目录。");
        wcscat(compiler,L"\\Microsoft.NET\\Framework64\\v4.0.30319\\csc.exe");
        if(!exists(compiler))fail(L"首次运行需要 Windows x64 的 .NET Framework 4.8 及其 C# 编译器。");
        for(U i=0;;i++){
            _snwprintf(stage,600,L"%ls\\build-%u-%u",cache,GetCurrentProcessId(),i);
            if(CreateDirectoryW(stage,0))break;
            if(GetLastError()!=183||i>=100)fail(L"无法创建教师端的首次运行目录。");
        }
        for(const Payload *p=files;p->name;p++){
            _snwprintf(path,700,L"%ls\\%ls",stage,p->name);
            H h=CreateFileW(path,0x40000000,0,0,1,0x80,0);U n=0;
            if(h==(H)(IP)-1)fail(L"无法写入教师端组件。");
            int ok=WriteFile(h,p->data,(U)p->size,&n,0);CloseHandle(h);
            if(!ok||n!=p->size)fail(L"教师端组件写入失败。");
        }
        _snwprintf(logname,660,L"%ls\\build.log",stage);
        Security security={sizeof(Security),0,1};
        H log=CreateFileW(logname,0x40000000,1,&security,2,0x80,0);
        if(log==(H)(IP)-1)fail(L"无法保存首次启动日志。");
        int ok=launch(compiler,L"/noconfig @teacher.rsp",stage,log);CloseHandle(log);
        if(!ok){_snwprintf(info,1100,L"未能完成首次启动。请确认已安装 .NET Framework 4.8。\r\n编译日志：%ls",logname);fail(info);}
        _snwprintf(built,660,L"%ls\\ClassBoardTeacher.exe",stage);
        if(!MoveFileExW(built,target,8)&&!exists(target))fail(L"无法保存编译后的教师端。");
        DeleteFileW(built);
        for(const Payload *p=files;p->name;p++){_snwprintf(path,700,L"%ls\\%ls",stage,p->name);DeleteFileW(path);}
        DeleteFileW(logname);RemoveDirectoryW(stage);
    }
    if(!launch(target,L"",cache,0))fail(L"无法启动教师端。请检查 .NET Framework 4.8。");
    ExitProcess(0);
}
