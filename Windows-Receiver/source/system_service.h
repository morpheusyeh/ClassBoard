// LocalSystem 桌面输入与锁屏采集服务。主程序仍以普通用户身份运行，保留原有账号凭据与下载目录；
// 安装服务后，仅接受同目录 ClassBoard.exe 通过本机命名管道发来的已鉴权输入和锁屏画面请求。
#ifndef CLASSBOARD_SYSTEM_SERVICE_H
#define CLASSBOARD_SYSTEM_SERVICE_H

typedef struct { const W *name; void (*proc)(U,W **); } SysServiceEntry;
_Static_assert(sizeof(SysServiceEntry)==16,"SERVICE_TABLE_ENTRYW x64");
typedef struct { U type,state,controls,win32Exit,svcExit,checkPoint,waitHint; } SysServiceStatus;
_Static_assert(sizeof(SysServiceStatus)==28,"SERVICE_STATUS x64");
typedef struct { U length; U pad; void *descriptor; int inherit; U pad2; } SysSecAttr;
_Static_assert(sizeof(SysSecAttr)==24,"SECURITY_ATTRIBUTES x64");
typedef struct {
    U cb,pad0;
    W *reserved,*desktop,*title;
    U x,y,xSize,ySize,xCount,yCount,fillAttr,flags;
    unsigned short showWindow,cbReserved2; U pad1;
    unsigned char *lpReserved2;
    H stdIn,stdOut,stdErr;
} SysStartupInfo;
_Static_assert(sizeof(SysStartupInfo)==104,"STARTUPINFOW x64");
typedef struct { H process,thread; U pid,tid; } SysProcInfo;
_Static_assert(sizeof(SysProcInfo)==24,"PROCESS_INFORMATION x64");

extern int StartServiceCtrlDispatcherW(const SysServiceEntry *);
extern H RegisterServiceCtrlHandlerW(const W *,void (*)(U));
extern int SetServiceStatus(H,SysServiceStatus *);
extern U WTSGetActiveConsoleSessionId(void);
extern H GetCurrentProcess(void);
extern int OpenProcessToken(H,U,H *);
extern int DuplicateTokenEx(H,U,void *,int,int,H *);
extern int SetTokenInformation(H,int,void *,U);
extern int CreateProcessAsUserW(H,const W *,W *,void *,void *,int,U,void *,const W *,SysStartupInfo *,SysProcInfo *);
extern int TerminateProcess(H,U);
extern int ConvertStringSecurityDescriptorToSecurityDescriptorW(const W *,U,void **,U *);
extern H CreateNamedPipeW(const W *,U,U,U,U,U,U,SysSecAttr *);
extern int ConnectNamedPipe(H,void *);
extern int DisconnectNamedPipe(H);
extern int FlushFileBuffers(H);
extern int WaitNamedPipeW(const W *,U);
extern int GetNamedPipeClientProcessId(H,U *);
extern H OpenInputDesktop(U,int,U);
extern int SetThreadDesktop(H);
extern int CloseDesktop(H);
extern H GetThreadDesktop(U);
extern U GetCurrentThreadId(void);

static const W sysServiceName[]=L"ClassBoardInputService";
static const W sysPipeName[]=L"\\\\.\\pipe\\ClassBoardSystemInput";
static H sysStatusHandle,sysStopEvent;
static SysServiceStatus sysStatus;

static int pipe_write_all(H pipe,const void *buf,U len){
    const unsigned char *p=(const unsigned char *)buf;
    U done=0;
    while(done<len){
        U got=0;
        if(!WriteFile(pipe,p+done,len-done,&got,0)||!got)return 0;
        done+=got;
    }
    return 1;
}
static int pipe_read_all(H pipe,void *buf,U len){
    unsigned char *p=(unsigned char *)buf;
    U done=0;
    while(done<len){
        U got=0;
        if(!ReadFile(pipe,p+done,len-done,&got,0)||!got)return 0;
        done+=got;
    }
    return 1;
}

/* 客户端（普通用户 ClassBoard.exe）调用：转发已鉴权的输入或锁屏采集请求到 LocalSystem 助手。
   返回 0 表示 LocalSystem 服务未运行，调用方应回退到普通用户模式。 */
static int system_pipe_call(const void *req,U reqLen,unsigned char **outBody,U *outLen){
    if(outBody)*outBody=0;
    if(outLen)*outLen=0;
    if(!WaitNamedPipeW(sysPipeName,120))return 0;
    H pipe=CreateFileW(sysPipeName,0xC0000000u,0,0,3,0,0);
    if(pipe==(H)(IP)-1)return 0;
    U status=0,bodyLen=0;
    int ok=pipe_write_all(pipe,&reqLen,4)&&pipe_write_all(pipe,req,reqLen)&&
        pipe_read_all(pipe,&status,4)&&pipe_read_all(pipe,&bodyLen,4);
    if(ok&&bodyLen){
        if(bodyLen>2097152u||!outBody){ok=0;}
        else{
            unsigned char *buf=malloc(bodyLen);
            if(!buf||!pipe_read_all(pipe,buf,bodyLen)){free(buf);ok=0;}
            else{*outBody=buf;if(outLen)*outLen=bodyLen;}
        }
    }
    CloseHandle(pipe);
    return ok?(int)status:0;
}

static int system_pipe_input(const unsigned char *data,int size){
    if(!data||size<2||size>512||data[0]!='M')return 0;
    return system_pipe_call(data,(U)size,0,0);
}

static int system_pipe_capture(int desktop,unsigned char **outJpeg,U *outLen){
    unsigned char req[2]={'F',(unsigned char)(desktop==3?'3':desktop==2?'2':'1')};
    int rc=system_pipe_call(req,2,outJpeg,outLen);
    if(rc==200&&*outJpeg&&*outLen>2)return 1;
    if(*outJpeg){free(*outJpeg);*outJpeg=0;}
    if(outLen)*outLen=0;
    return 0;
}

/* 仅允许同安装目录下的 ClassBoard.exe 连接命名管道，防止其他普通进程滥用 SYSTEM 输入权限。 */
static int verify_pipe_caller(H pipe,const W *expectedExe){
    U pid=0;
    if(!GetNamedPipeClientProcessId(pipe,&pid)||!pid)return 0;
    H proc=OpenProcess(0x1000,0,pid);
    if(!proc)return 0;
    W actual[1024];U len=1024;
    int ok=QueryFullProcessImageNameW(proc,0,actual,&len)&&!lstrcmpiW(actual,expectedExe);
    CloseHandle(proc);
    return ok;
}

/* 将当前线程临时切换到活动输入桌面（Default / Winlogon 锁屏 / UAC 安全桌面）。 */
static H switch_to_input_desktop(void){
    H desk=OpenInputDesktop(0,0,0x01FFu);
    if(!desk)return 0;
    if(!SetThreadDesktop(desk)){CloseDesktop(desk);return 0;}
    return desk;
}

/* 在 LocalSystem 助手进程中采集当前输入桌面（含锁屏与 UAC 桌面）并编码为 JPEG。 */
static int system_capture_desktop_jpeg(int desktop,unsigned char **outBuf,U *outSize){
    *outBuf=0;*outSize=0;
    int rw=GetSystemMetrics(0),rh=GetSystemMetrics(1);
    if(rw<1||rh<1)return 503;
    if(desktop==3&&(rw>8192||rh>8192||(uint64_t)rw*rh>9000000))desktop=2;
    int limit=desktop==3?8192:desktop==2?1920:800;
    int w=rw>limit?limit:rw,h=(int)((uint64_t)w*rh/rw);
    if(h>limit){h=limit;w=(int)((uint64_t)h*rw/rh);}
    if(h<1)h=1;if(w<1)w=1;
    H target=GetDC(0),small=0,dst=0,bitmap=0,encoded=0,global=0;
    int result=503;
    if(!target)goto done;
    small=CreateCompatibleBitmap(target,w,h);
    if(!bitmap_surface(target,small,&dst))goto done;
    SetStretchBltMode(dst,4);SetBrushOrgEx(dst,0,0,0);
    if(!StretchBlt(dst,0,0,w,h,target,0,0,rw,rh,0x40cc0020))goto done;
    DeleteDC(dst);dst=0;
    static const Guid jpeg={0x557cf401,0x1a04,0x11d3,{0x9a,0x73,0,0,0xf8,0x1e,0xf3,0x2e}};
    if(GdipCreateBitmapFromHBITMAP(small,0,&bitmap))goto done;
    UP count=0,maxBytes=desktop>=2?1572864u:180000u;
    const U qualities[]={75,55,35};
    for(unsigned i=0;i<3;i++){
        if(encode_preview(bitmap,&jpeg,qualities[i],&encoded,&global))count=GlobalSize(global);
        if(count&&count<=maxBytes)break;
        release_stream(encoded);encoded=0;global=0;count=0;
    }
    if(!count)goto done;
    unsigned char *p=GlobalLock(global);if(!p)goto done;
    size_t n=count;
    while(n>2&&!(p[n-2]==255&&p[n-1]==217))n--;
    if(n>2&&n<=1572864u){
        unsigned char *copy=malloc(n);
        if(copy){memcpy(copy,p,n);*outBuf=copy;*outSize=(U)n;result=200;}
    }
    GlobalUnlock(global);
done:
    release_stream(encoded);if(bitmap)GdipDisposeImage(bitmap);
    free_surface(&dst,&small);if(target)ReleaseDC(0,target);
    return result;
}

/* 运行在活动控制台会话中的 LocalSystem 助手：监听本机命名管道并执行输入或锁屏采集。 */
static void run_system_helper(void){
    SetProcessDPIAware();
    H mutex=CreateMutexW(0,0,L"Local\\ClassBoardSystemInputHelper");
    if(!mutex||GetLastError()==183)ExitProcess(0);
    W selfDir[1024],expectedExe[1024];
    U n=GetModuleFileNameW(0,selfDir,980);
    if(!n||n>=980)ExitProcess(1);
    while(n&&selfDir[n-1]!=92)n--;
    if(!n)ExitProcess(1);
    selfDir[n]=0;
    _snwprintf(expectedExe,1024,L"%lsClassBoard.exe",selfDir);
    GdiInit gdi={1,0,0,0};
    if(GdiplusStartup(&gdiToken,&gdi,0))ExitProcess(1);
    void *sd=0;
    if(!ConvertStringSecurityDescriptorToSecurityDescriptorW(L"D:(A;;GRGW;;;AU)(A;;GA;;;SY)",1,&sd,0))ExitProcess(1);
    SysSecAttr sa={sizeof sa,0,sd,0,0};
    H origDesk=GetThreadDesktop(GetCurrentThreadId());
    for(;;){
        H pipe=CreateNamedPipeW(sysPipeName,3,0,4,65536,4096,0,&sa);
        if(pipe==(H)(IP)-1){Sleep(500);continue;}
        int connected=ConnectNamedPipe(pipe,0)||GetLastError()==535;
        if(connected&&verify_pipe_caller(pipe,expectedExe)){
            U reqLen=0;
            unsigned char req[512];
            if(pipe_read_all(pipe,&reqLen,4)&&reqLen>=2&&reqLen<=sizeof req&&pipe_read_all(pipe,req,reqLen)){
                U status=400,bodyLen=0;
                unsigned char *body=0;
                H desk=switch_to_input_desktop();
                if(req[0]=='M'){
                    Command cmd={0};cmd.cloudLease=1;cmd.data=req;cmd.size=(int)reqLen;
                    status=(U)remote_input_local(&cmd);
                }else if(req[0]=='F'&&reqLen==2){
                    int mode=req[1]=='3'?3:req[1]=='2'?2:1;
                    status=(U)system_capture_desktop_jpeg(mode,&body,&bodyLen);
                }
                if(desk){if(origDesk)SetThreadDesktop(origDesk);CloseDesktop(desk);}
                pipe_write_all(pipe,&status,4);
                pipe_write_all(pipe,&bodyLen,4);
                if(body&&bodyLen)pipe_write_all(pipe,body,bodyLen);
                FlushFileBuffers(pipe);
                free(body);
            }
        }
        DisconnectNamedPipe(pipe);
        CloseHandle(pipe);
    }
}

static void sys_service_ctrl(U code){
    if(code==1||code==5){
        sysStatus.state=3;
        SetServiceStatus(sysStatusHandle,&sysStatus);
        if(sysStopEvent)SetEvent(sysStopEvent);
    }
}

static H spawn_session_helper(U sessionId,const W *exe,const W *dir){
    H curTok=0,dupTok=0;
    if(!OpenProcessToken(GetCurrentProcess(),0x000F01FFu,&curTok))return 0;
    int ok=DuplicateTokenEx(curTok,0x02000000u,0,2,1,&dupTok)&&
        SetTokenInformation(dupTok,12,&sessionId,4);
    CloseHandle(curTok);
    if(!ok){if(dupTok)CloseHandle(dupTok);return 0;}
    W cmdLine[1100];
    _snwprintf(cmdLine,1100,L"\"%ls\" --input-helper",exe);
    SysStartupInfo si;memset(&si,0,sizeof si);
    si.cb=sizeof si;si.desktop=L"winsta0\\default";
    SysProcInfo pi;memset(&pi,0,sizeof pi);
    ok=CreateProcessAsUserW(dupTok,exe,cmdLine,0,0,0,0x08000000u,0,dir,&si,&pi);
    CloseHandle(dupTok);
    if(!ok)return 0;
    CloseHandle(pi.thread);
    return pi.process;
}

/* Session 0 LocalSystem 服务主循环：监控活动控制台会话，按需在当前会话拉起 SYSTEM 助手。 */
static void sys_service_main(U argc,W **argv){
    (void)argc;(void)argv;
    sysStatusHandle=RegisterServiceCtrlHandlerW(sysServiceName,sys_service_ctrl);
    if(!sysStatusHandle)return;
    sysStopEvent=CreateEventW(0,1,0,0);
    sysStatus=(SysServiceStatus){0x10,4,1|4,0,0,0,0};
    SetServiceStatus(sysStatusHandle,&sysStatus);
    W exe[1024],dir[1024];
    U n=GetModuleFileNameW(0,exe,1000);
    if(n&&n<1000){
        memcpy(dir,exe,(n+1)*sizeof(W));
        while(n&&dir[n-1]!=92)n--;
        dir[n]=0;
        H helper=0;U helperSession=0xFFFFFFFFu;
        while(sysStopEvent&&WaitForSingleObject(sysStopEvent,1000)==258){
            U active=WTSGetActiveConsoleSessionId();
            if(active==0xFFFFFFFFu)continue;
            int alive=helper&&WaitForSingleObject(helper,0)!=0;
            if(!alive||helperSession!=active){
                if(helper){
                    if(alive)TerminateProcess(helper,0);
                    CloseHandle(helper);helper=0;
                }
                helper=spawn_session_helper(active,exe,dir);
                helperSession=helper?active:0xFFFFFFFFu;
            }
        }
        if(helper){
            if(WaitForSingleObject(helper,0)!=0)TerminateProcess(helper,0);
            CloseHandle(helper);
        }
    }
    if(sysStopEvent){CloseHandle(sysStopEvent);sysStopEvent=0;}
    sysStatus.state=1;
    SetServiceStatus(sysStatusHandle,&sysStatus);
}

/* 检查是否以 LocalSystem 服务或助手模式启动，若是则直接接管进程生命周期。 */
static void system_service_mode(void){
    int argc=0;W **args=CommandLineToArgvW(GetCommandLineW(),&argc);
    int isService=args&&argc==2&&!wcscmp(args[1],L"--input-service");
    int isHelper=args&&argc==2&&!wcscmp(args[1],L"--input-helper");
    if(args)LocalFree(args);
    if(isHelper){run_system_helper();ExitProcess(0);}
    if(isService){
        SysServiceEntry table[2]={{sysServiceName,sys_service_main},{0,0}};
        StartServiceCtrlDispatcherW(table);
        ExitProcess(0);
    }
}

#endif
