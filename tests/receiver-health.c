// 替代 Win32 进程与文件操作，直接运行更新器的启动判定和回滚逻辑。
#include <assert.h>
#include <stdio.h>
#include <wchar.h>
typedef unsigned U;
typedef wchar_t W;
typedef int H;
typedef struct {U size,mask;const W *verb,*file,*parameters,*directory;int show;H process;} UpdateShell;
typedef struct {int changed,installed,exists;const W *dest,*old,*fresh;} UpdatePart;
#define PARTS 2
#define _snwprintf swprintf
static UpdatePart partsList[PARTS];
static int keepBackup,updateRestoreWindow,starts,ticks,readyAt,exitAt,moves,recorded,failStart;
static const W *mainExe=L"main",*installDir=L"dir";
static void AllowSetForegroundWindow(U id){(void)id;}
static U GetCurrentProcessId(void){return 9;}
static U GetProcessId(H handle){return handle;}
static H CreateEventW(void *s,int m,int v,W *n){(void)s;(void)m;(void)v;(void)n;return 1;}
static H OpenEventW(U a,int b,W *n){(void)a;(void)b;(void)n;return ticks>=readyAt;}
static void CloseHandle(H h){(void)h;}
static int ShellExecuteExW(UpdateShell *launch){
    assert(!wcscmp(launch->parameters,updateRestoreWindow?L"--reconnect":L"--autostart"));
    launch->process=9;
    return ++starts!=1||!failStart;
}
static U WaitForSingleObject(H h,U ms){
    if(h==1)return 0;
    assert(h==9&&ms==100);
    return ++ticks==exitAt?0:258;
}
static void update_status(const W *s){(void)s;}
static int SetEvent(H h){return h;}
static void ResetEvent(H h){(void)h;}
static int CopyFileW(const W *a,const W *b,U c){(void)a;(void)b;(void)c;return 1;}
static int MoveFileExW(const W *a,const W *b,U c){(void)a;(void)b;(void)c;moves++;return 1;}
static int DeleteFileW(const W *p){(void)p;return 1;}
static int record_release(const W *name,const char *hash){(void)name;(void)hash;return ++recorded;}
static int blocked_release(const char *hash){return hash[0]=='f';}
static int same_file(const W *name,const unsigned char *hash,U n){(void)name;(void)n;return hash[0]=='i';}
#include "../Windows-Receiver/source/receiver_health.h"
static void scenario(int ready,int stop,int launchError,int success,int backup,int rollback){
    int applied=0;
    keepBackup=starts=ticks=moves=recorded=0;
    readyAt=ready;exitAt=stop;failStart=launchError;
    for(U i=0;i<PARTS;i++)partsList[i]=(UpdatePart){.changed=1,.exists=1};
    apply_update(1,2,&applied,"fixture");
    assert(applied==success&&keepBackup==backup&&recorded==!success);
    assert(starts==1+rollback&&moves==PARTS*(1+rollback));
}
int main(void){
    assert(skip_release("failed",1)&&!skip_release("failed",0));
    assert(skip_release("installed",1)&&!skip_release("installed",0));
    assert(!skip_release("new",1)&&!skip_release("new",0));
    announce_receiver_ready();
    for(updateRestoreWindow=0;updateRestoreWindow<=1;updateRestoreWindow++){
        scenario(3,0,0,1,0,0);
        scenario(3,9,0,0,0,1);
        scenario(300,0,0,0,1,0);
        scenario(3,0,1,0,0,1);
    }
    puts("PASS: update boot, early exit, timeout, launch failure and window restoration");
}
