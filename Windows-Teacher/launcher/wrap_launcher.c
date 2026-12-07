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
extern W *wcscat(W *,const W *);
extern int _snwprintf(W *,size_t,const W *,...);

extern const unsigned char app_data[];
extern const UP app_size;

static W selfPath[1024],cache[540],target[660],tempFile[700],cmdLine[800];

static void fail(const W *s){MessageBoxW(0,s,L"课堂白板教师端",0x10);ExitProcess(1);}
static int exists(const W *p){return GetFileAttributesW(p)!=(U)-1;}

void entry(void){
    U len=GetModuleFileNameW(0,selfPath,1024);
    if(len&&len<1024)SetEnvironmentVariableW(L"CLASSBOARD_TEACHER_LAUNCHER",selfPath);
    if(SHGetFolderPathW(0,0x801c,0,0,cache)<0)fail(L"无法打开当前用户的应用数据目录。");
    wcscat(cache,L"\\ClassBoardTeacher");CreateDirectoryW(cache,0);
    wcscat(cache,TAG);CreateDirectoryW(cache,0);
    _snwprintf(target,659,L"%ls\\ClassBoardTeacher.exe",cache);target[659]=0;
    if(!exists(target)){
        _snwprintf(tempFile,699,L"%ls\\ClassBoardTeacher-%u.tmp",cache,GetCurrentProcessId());tempFile[699]=0;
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
    Startup si={0};Process pi={0};si.cb=sizeof(si);
    _snwprintf(cmdLine,799,L"\"%ls\"",target);cmdLine[799]=0;
    if(!CreateProcessW(target,cmdLine,0,0,0,0,0,cache,&si,&pi))
        fail(L"无法启动教师端。请确认已安装 .NET Framework 4.8。");
    CloseHandle(pi.thread);CloseHandle(pi.process);
    ExitProcess(0);
}
