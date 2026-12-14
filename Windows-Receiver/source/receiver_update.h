// 更新包可能不带语音模型。先验证程序和更新内容，再替换对应文件，避免轻量包清空已有资源。
/* Updates run from a GUI-mode copy of the receiver, so Windows can replace its image. */
#include "inflate.h"
extern int CopyFileW(const W *,const W *,int);
extern H OpenProcess(U,int,U);
extern int QueryFullProcessImageNameW(H,U,W *,U *);
extern H OpenEventW(U,int,const W *);
extern int SetEvent(H);
extern int ResetEvent(H);
extern int IsWindowVisible(H);
typedef struct {
    U size,mask;H owner;
    const W *verb,*file,*parameters,*directory;
    int show;
    H instance,idList;
    const W *fileClass;
    H classKey;
    U hotKey;
    H icon,process;
} UpdateShell;
extern int ShellExecuteExW(UpdateShell *);
_Static_assert(sizeof(UpdateShell)==112,"SHELLEXECUTEINFOW x64");
static H updateProcess;
static int automaticUpdate;
static U lastUpdateCheck;
static uint64_t nextUpdateAttempt;
extern int RemoveDirectoryW(const W *);
extern int PeekMessageW(Msg *,H,U,U,U);
extern int CryptHashCertificate2(const W *,U,void *,const unsigned char *,U,unsigned char *,U *);
extern int memcmp(const void *,const void *,size_t);
extern int wcscmp(const W *,const W *);
static const char *const allowedFiles[]={
    "ClassBoardCall.py","StartCall.cmd","EnableRecovery.cmd","DisableRecovery.cmd","ReceiverRecovery.ps1",
    "Voices/lexicon.txt","Voices/number.fst","Voices/model.onnx","Voices/sherpa-onnx-c-api.dll","Voices/date.fst",
    "Voices/speakers.txt","Voices/onnxruntime_providers_shared.dll","Voices/tokens.txt","Voices/phone.fst","Voices/onnxruntime.dll",
    "Voices/来源与许可.txt","Voices/Licenses/ONNXRuntime-ThirdPartyNotices.txt","Voices/Licenses/Apache-2.0.txt",
    "Voices/Licenses/model-card.md","Voices/Licenses/ONNXRuntime-MIT.txt","使用说明.txt","启动恢复说明.txt","白板更新说明.txt",
    "ClassBoard.exe"
};
#define PARTS (sizeof(allowedFiles)/sizeof(allowedFiles[0]))
typedef struct {W dest[1024],fresh[1024],old[1024];int seen,changed,exists,installed;} UpdatePart;
static UpdatePart partsList[PARTS];
static W installDir[820],workDir[930],mainExe[1024],stepText[200];
static H progressWindow;
static W progressLabel[200]=L"正在检查白板更新…";
static int keepBackup;
static unsigned z16(const unsigned char *p){return p[0]|((unsigned)p[1]<<8);}
static int base_dir(void){
    U n=GetModuleFileNameW(0,installDir,820);if(!n||n>=800)return 0;
    while(n&&installDir[n-1]!=92)n--;if(!n)return 0;
    installDir[n]=0;_snwprintf(mainExe,1024,L"%lsClassBoard.exe",installDir);return 1;
}
static IP update_window_proc(H hwnd,U msg,UP wp,IP lp){
    if(msg==20)return 1;
    if(msg==15){
        Paint ps;H dc=BeginPaint(hwnd,&ps);Rect r;GetClientRect(hwnd,&r);
        ui_panel(dc,r,dp(51));
        label(dc,L"白板更新",rect(dp(20),0,r.right-dp(20),dp(51)),dp(22),700,UI_INK,4|32);
        label(dc,progressLabel,rect(dp(20),dp(55),r.right-dp(20),r.bottom),dp(17),500,UI_MUTED,4|32);
        EndPaint(hwnd,&ps);
        return 0;
    }
    return DefWindowProcW(hwnd,msg,wp,lp);
}
static void update_status(const W *text){
    if(!progressWindow)return;
    _snwprintf(progressLabel,199,L"%ls",text);progressLabel[199]=0;
    InvalidateRect(progressWindow,0,0);
    Msg m;while(PeekMessageW(&m,0,0,0,1)){TranslateMessage(&m);DispatchMessageW(&m);}
    UpdateWindow(progressWindow);
}
static int sha_bytes(const unsigned char *buf,U n,char hex[65]){
    unsigned char raw[32];U sz=32;
    if(!CryptHashCertificate2(L"SHA256",0,0,buf,n,raw,&sz)||sz!=32)return 0;
    for(int i=0;i<32;i++)sprintf(hex+2*i,"%02x",raw[i]);return 1;
}
static int write_new(const W *p,const void *data,U count){
    H f=CreateFileW(p,0x40000000,0,0,1,0x80,0);if(f==(H)(IP)-1)return 0;
    U got;int ok=WriteFile(f,data,count,&got,0)&&got==count&&FlushFileBuffers(f);
    CloseHandle(f);return ok;
}
static int same_file(const W *p,const unsigned char *data,U count){
    H f=CreateFileW(p,0x80000000,1,0,3,0x80,0);if(f==(H)(IP)-1)return 0;
    U hi=0,lo=GetFileSize(f,&hi),pos=0;int same=hi==0&&lo==count;
    unsigned char *buf=malloc(65536);if(!buf)same=0;
    while(same&&pos<count){U got,n=count-pos;if(n>65536)n=65536;
        same=ReadFile(f,buf,n,&got,0)&&got==n&&!memcmp(buf,data+pos,n);pos+=n;}
    free(buf);CloseHandle(f);return same;
}
static int safe_directory(const W *p){
    U a=GetFileAttributesW(p);if(a==(U)-1){if(!CreateDirectoryW(p,0)&&GetLastError()!=183)return 0;a=GetFileAttributesW(p);}
    return a!=(U)-1&&(a&16)&&!(a&1024);
}
static int valid_pe(const unsigned char *p,U n){
    if(n<128||p[0]!='M'||p[1]!='Z')return 0;
    U at=le32(p+60);return at<=n-96&&le32(p+at)==17744&&z16(p+at+4)==34404&&z16(p+at+24)==523;
}
static const W *unpack(const unsigned char *zip,U size){
    const W *bad=L"更新包结构或文件内容无效。原版本仍可使用。";
    if(size<22)return bad;
    const unsigned char *end=zip+size-22;
    U off=le32(end+16),cd=le32(end+12);
    if(le32(end)!=0x06054b50||le32(end+4)||z16(end+8)!=z16(end+10)||z16(end+20)||off>size-22||cd!=size-22-off)return bad;
    U pos=off;uint64_t total=0;
    for(U i=0;i<z16(end+10);i++){
        if(size-22-pos<46)return bad;
        const unsigned char *h=zip+pos;if(le32(h)!=0x02014b50)return bad;
        U fn=z16(h+28),extra=z16(h+30),comment=z16(h+32),next=46+fn+extra+comment;
        if(next>size-22-pos)return bad;
        pos+=next;const unsigned char *name=h+46;U len=fn;
        const char *prefix="白板端/";U plen=(U)strlen(prefix);
        if(len>=plen&&!memcmp(name,prefix,plen)){name+=plen;len-=plen;}
        U k=0;while(k<PARTS&&(strlen(allowedFiles[k])!=len||memcmp(name,allowedFiles[k],len)))k++;
        if(k==PARTS)continue;
        UpdatePart *p=partsList+k;
        U loc=le32(h+42),compressed=le32(h+20),actual=le32(h+24),meth=z16(h+10);
        if(p->seen++||actual>128u*1024*1024||(total+=actual)>512u*1024*1024||
           loc>off||off-loc<30||le32(zip+loc)!=0x04034b50||
           (z16(h+8)&1)||z16(zip+loc+8)!=meth||z16(zip+loc+26)!=fn)return bad;
        U start=loc+30+fn+z16(zip+loc+28);
        if(start>off||compressed>off-start||memcmp(zip+loc+30,h+46,fn))return bad;
        unsigned char *data=malloc(actual?actual:1);if(!data)return L"内存不足，无法展开更新包。";
        int ok=0;
        if(!meth&&compressed==actual){memcpy(data,zip+start,actual);ok=1;}
        if(meth==8)ok=inflate_raw(zip+start,compressed,data,actual);
        if(!ok||(k==PARTS-1&&!valid_pe(data,actual))){free(data);return bad;}
        W rel[160];wide(allowedFiles[k],rel,160);
        for(int j=0;rel[j];j++)if(rel[j]=='/')rel[j]=92;
        _snwprintf(p->dest,1024,L"%ls%ls",installDir,rel);
        _snwprintf(p->fresh,1024,L"%ls\\new-%u",workDir,k);
        _snwprintf(p->old,1024,L"%ls\\old-%u",workDir,k);
        U a=GetFileAttributesW(p->dest);
        if(a!=(U)-1&&(a&(1024|16))){free(data);return L"安装目标包含重定向路径或同名文件夹。";}
        p->exists=a!=(U)-1;p->changed=!p->exists||!same_file(p->dest,data,actual);
        ok=!p->changed||write_new(p->fresh,data,actual);free(data);
        if(!ok)return L"无法写入临时文件，请检查安装目录权限和磁盘空间。";
        update_status(L"正在核对程序和资源…");
    }
    return pos==size-22&&partsList[PARTS-1].seen?0:bad;
}
extern int GetDiskFreeSpaceExW(const W *,uint64_t *,uint64_t *,uint64_t *);
static const W *fetch_package(CloudClient *c,unsigned char **package,U *size,char hash[65],int automatic){
    unsigned char *meta=0;int n=0,code=cloud_call(c,"release","",99,&meta,&n);
    if(code==404)return L"服务器尚未发布白板更新包。";
    if(code==403)return L"服务器拒绝了本教室设备凭据。";
    if(code!=200)return L"无法读取更新信息，请检查服务器地址、网络和 HTTPS 证书。";
    int len=0;
    if(n<66||meta[64]!='|'||!decimal((char*)meta+65,&len)||len<22||len>134217728){free(meta);return L"服务器返回的更新信息无效。";}
    meta[64]=0;memcpy(hash,meta,65);free(meta);
    if(!ishexstr(hash,64))return L"服务器返回的版本标识无效。";
    W installedHash[1024];
    _snwprintf(installedHash,1024,L"%lsClassBoard-update.sha256",installDir);
    if(automatic&&same_file(installedHash,(const unsigned char *)hash,64))return 0;
    // 预留暂存与回滚空间。实际解包仍逐文件检查写入结果。
    uint64_t available=0;
    if(GetDiskFreeSpaceExW(installDir,&available,0,0)&&available<2ull*(U)len+8388608ull)
        return L"磁盘剩余空间不足，请清理后重试更新。";
    *package=malloc(len);if(!*package)return L"内存不足。";*size=(U)len;
    for(int at=0;at<len;){
        _snwprintf(stepText,200,L"正在下载白板更新　%d%%",(int)(100ull*at/len));update_status(stepText);
        unsigned char *chunk=0;int want=len-at;if(want>1048576)want=1048576;
        c->updateOffset=at;
        code=cloud_call(c,"download",hash,want,&chunk,&n);
        if(code!=200||n!=want){free(chunk);return code==409?L"下载期间服务器发布了另一版本，请重新检查更新。":L"更新包下载中断，原版本仍可使用。";}
        memcpy(*package+at,chunk,n);free(chunk);at+=n;
    }
    char got[65];if(!sha_bytes(*package,*size,got)||strcmp(hash,got))return L"下载内容未通过完整性校验。";
    return 0;
}
static int updateRestoreWindow;
static char pushedReleaseHash[65];
static uint64_t pushedRetryAt;
/* 更新重启时按更新前的主窗口状态选择 --reconnect（恢复主窗）或 --autostart（保持托盘/隐藏锁定）。 */
static int restart_main(void){
    if(updateRestoreWindow)AllowSetForegroundWindow((U)-1);
    return (IP)ShellExecuteW(0,L"open",mainExe,updateRestoreWindow?L"--reconnect":L"--autostart",installDir,1)>32;
}
static const W *apply_update(H parent,H event,int *applied){
    int count=0;for(U i=0;i<PARTS;i++)count+=partsList[i].changed;
    if(!count){*applied=1;return L"当前白板程序和资源已是服务器发布的版本。";}
    update_status(L"正在安装，请稍候…");
    if(!SetEvent(event)||WaitForSingleObject(parent,15000)!=0){ResetEvent(event);return L"白板程序尚未退出，未替换任何文件。";}
    for(U i=0;i<PARTS;i++){
        UpdatePart *p=partsList+i;if(!p->changed)continue;
        if(p->exists&&!CopyFileW(p->dest,p->old,1))goto rollback;
        if(!MoveFileExW(p->fresh,p->dest,1|8))goto rollback;
        p->installed=1;
    }
    if(restart_main()){*applied=1;return L"更新完成，白板程序已重新启动。";}
rollback:
    for(int i=PARTS-1;i>=0;i--){UpdatePart *p=partsList+i;if(!p->installed)continue;
        if(!(p->exists?MoveFileExW(p->old,p->dest,1|8):DeleteFileW(p->dest)))keepBackup=1;
    }
    if(keepBackup)return L"恢复未完全成功，备份保留在安装目录的 ClassBoard-stage 文件夹中。";
    if(!restart_main())return L"已还原文件。请从安装目录重新打开 ClassBoard.exe。";
    return L"安装失败，已恢复先前文件并重新启动。请检查目录权限或被占用的文件。";
}
static const W *run_native_update(U pid,int automatic){
    if(!base_dir())return L"无法定位白板安装目录。";
    H parent=OpenProcess(0x101000,0,pid);
    W path[1024],name[100];U n=1024;
    if(!parent||!QueryFullProcessImageNameW(parent,0,path,&n)||lstrcmpiW(path,mainExe))return L"原白板程序已关闭，请重新打开后更新。";
    _snwprintf(name,100,L"Local\\ClassBoardUpdateExit-%u",pid);
    H event=OpenEventW(2,0,name);if(!event)return L"未能连接白板程序，请从白板更新按钮打开。";
    CloudClient cfg={0};if(!config(&cfg))return L"请先用白板账号连接学校服务器。";
    cfg.session=WinHttpOpen(L"ClassBoard Update",4,0,0,0);
    if(cfg.session){WinHttpSetTimeouts(cfg.session,6000,6000,12000,30000);cfg.connection=WinHttpConnect(cfg.session,cfg.whost,cfg.port,0);}
    if(!cfg.connection)return L"无法连接更新服务。";
    unsigned char *package=0;U size=0;char hash[65];int applied=0;
    const W *result=fetch_package(&cfg,&package,&size,hash,automatic);
    WinHttpCloseHandle(cfg.connection);WinHttpCloseHandle(cfg.session);
    if(!result&&package){
        unsigned char nonce[8];if(BCryptGenRandom(0,nonce,8,2)<0)result=L"无法创建临时目录。";
        else{
            _snwprintf(workDir,930,L"%lsClassBoard-stage-%08x%08x",installDir,le32(nonce),le32(nonce+4));
            if(!CreateDirectoryW(workDir,0))result=L"安装目录不可写或磁盘空间不足。";
            else{
                W voices[1024],licenses[1024];
                _snwprintf(voices,1024,L"%lsVoices",installDir);_snwprintf(licenses,1024,L"%lsVoices\\Licenses",installDir);
                if(!safe_directory(voices)||!safe_directory(licenses))result=L"语音资源目录不可写或含重定向路径。";
                else result=unpack(package,size);
                free(package);package=0;
                if(!result)result=apply_update(parent,event,&applied);
                if(!keepBackup){
                    for(U i=0;i<PARTS;i++){if(partsList[i].fresh[0])DeleteFileW(partsList[i].fresh);if(partsList[i].old[0])DeleteFileW(partsList[i].old);}
                    RemoveDirectoryW(workDir);
                }
            }
        }
    }
    if(applied){
        W stamp[1024],fresh[1024];
        _snwprintf(stamp,1024,L"%lsClassBoard-update.sha256",installDir);
        _snwprintf(fresh,1024,L"%lsClassBoard-update-%u.tmp",installDir,GetCurrentProcessId());
        if(write_new(fresh,(const unsigned char *)hash,64))MoveFileExW(fresh,stamp,1|8);
        DeleteFileW(fresh);
    }
    free(package);CloseHandle(parent);CloseHandle(event);return result;
}
// 替换时需要区分更新辅助进程和正常程序，避免目标文件仍由旧进程占用。
static void update_mode(void){
    int argc=0;W **args=CommandLineToArgvW(GetCommandLineW(),&argc);
    int autoClosed=args&&argc==3&&!wcscmp(args[1],L"--receiver-auto-update");
    int autoOpen=args&&argc==3&&!wcscmp(args[1],L"--receiver-auto-update-open");
    int manualClosed=args&&argc==3&&!wcscmp(args[1],L"--receiver-update");
    int manualOpen=args&&argc==3&&!wcscmp(args[1],L"--receiver-update-open");
    int automatic=autoClosed||autoOpen;
    if(automatic||manualClosed||manualOpen){
        updateRestoreWindow=autoOpen||manualOpen;
        U pid=0;for(W *s=args[2];*s;s++){if(*s<'0'||*s>'9'||pid>429496728)ExitProcess(1);pid=pid*10+*s-'0';}
        H mutex=CreateMutexW(0,0,L"Local\\ClassBoardNativeUpdater");
        if(!mutex||GetLastError()==183)ExitProcess(0);
        if(automatic){run_native_update(pid,1);ExitProcess(0);}
        SetProcessDPIAware();
        H dc=GetDC(0);
        if(dc){int dpi=GetDeviceCaps(dc,88);if(dpi>=72&&dpi<=384)scaleDpi=dpi;ReleaseDC(0,dc);}
        WClass cls={0};cls.size=sizeof cls;cls.proc=update_window_proc;cls.instance=GetModuleHandleW(0);
        cls.name=L"ClassBoardUpdateStatus";cls.cursor=LoadCursorW(0,(W *)(UP)32512);
        cls.icon=LoadIconW(cls.instance,(W *)(UP)1);
        if(RegisterClassExW(&cls)){
            int width=dp(440),height=dp(142);
            progressWindow=CreateWindowExW(0x88,cls.name,L"白板更新",0x90c00000,
                (GetSystemMetrics(0)-width)/2,(GetSystemMetrics(1)-height)/2,width,height,0,0,cls.instance,0);
            if(progressWindow)UpdateWindow(progressWindow);
        }
        const W *message=run_native_update(pid,0);
        MessageBoxW(progressWindow,message,L"白板更新",0x40);ExitProcess(0);
    }
    if(args)LocalFree(args);
}
static int launch_update(int automatic){
    if(updateProcess){
        if(WaitForSingleObject(updateProcess,0)!=0)return 0;
        CloseHandle(updateProcess);updateProcess=0;
    }
    const W *error=L"无法定位程序目录。";
    if(base_dir()){
        W helper[1024],temp[1024],name[100],args[100];
        U pid=GetCurrentProcessId();
        int keepOpen=home&&IsWindowVisible(home);
        _snwprintf(helper,1024,L"%lsClassBoardUpdater.exe",installDir);
        _snwprintf(temp,1024,L"%lsClassBoardUpdater-%u.tmp",installDir,pid);
        _snwprintf(name,100,L"Local\\ClassBoardUpdateExit-%u",pid);
        if(!updateExit)updateExit=CreateEventW(0,0,0,name);
        error=L"无法准备更新组件，请检查安装目录是否可写。";
        if(updateExit&&SetTimer(home,PLAN_TIMER,250,0)){
            ResetEvent(updateExit);DeleteFileW(temp);
            if(CopyFileW(mainExe,temp,1)){
                if(MoveFileExW(temp,helper,1|8)){
                    const W *flag=automatic?(keepOpen?L"--receiver-auto-update-open":L"--receiver-auto-update"):
                        (keepOpen?L"--receiver-update-open":L"--receiver-update");
                    _snwprintf(args,100,L"%ls %u",flag,pid);
                    UpdateShell launch={.size=sizeof launch,.mask=0x40|0x400,.owner=home,.verb=L"open",
                        .file=helper,.parameters=args,.directory=installDir,.show=automatic?0:1};
                    if(ShellExecuteExW(&launch)&&launch.process){
                        updateProcess=launch.process;automaticUpdate=automatic;return 1;
                    }
                    error=L"无法启动白板更新组件。";
                }else DeleteFileW(temp);
            }
        }
    }
    if(!automatic)MessageBoxW(home,error,L"白板更新",0x30);
    return 0;
}

static void check_release(void){
    if(updateProcess&&WaitForSingleObject(updateProcess,0)!=0){
        MessageBoxW(home,L"白板正在检查或安装更新。",L"白板更新",0x40);
        return;
    }
    launch_update(0);
}

static int update_idle(void){
    return !handlingCommand&&showing==A_HIDE&&!liveDevice&&!noticeDevice&&!sound&&
        !__atomic_load_n(&savingDownloads,__ATOMIC_ACQUIRE)&&
        (!messageWindow||!IsWindowVisible(messageWindow))&&!call_is_live();
}

/* 核对本地 ClassBoard-update.sha256 是否已匹配目标哈希，避免重复下载安装同一更新包。 */
static int release_already_installed(const char *hash){
    if(!hash||!ishexstr(hash,64)||!base_dir())return 0;
    W installedHash[1024];
    _snwprintf(installedHash,1024,L"%lsClassBoard-update.sha256",installDir);
    return same_file(installedHash,(const unsigned char *)hash,64);
}

/* 收到服务端 poll 响应头推送的新版本哈希后，记录待更新目标并在白板空闲时自动静默安装重启。 */
static void on_pushed_release(const char *hash){
    if(!hash||!ishexstr(hash,64))return;
    if(release_already_installed(hash)){pushedReleaseHash[0]=0;return;}
    if(strcmp(pushedReleaseHash,hash)){
        memcpy(pushedReleaseHash,hash,65);
        pushedRetryAt=0;
    }
}

/* 优先处理服务端实时推送的新版本，未推送时保留每日一次的兜底检查。 */
static void check_daily_update(void){
    if(updateProcess){
        if(WaitForSingleObject(updateProcess,0)!=0)return;
        CloseHandle(updateProcess);updateProcess=0;automaticUpdate=0;
    }
    uint64_t tick=GetTickCount64();
    if(cloudStatus!=1||!planReady)return;
    if(pushedReleaseHash[0]&&tick>=pushedRetryAt&&update_idle()){
        if(release_already_installed(pushedReleaseHash)){pushedReleaseHash[0]=0;}
        else{
            pushedRetryAt=tick+600000;
            if(launch_update(1)){
                U current=plan_time();
                if(current){lastUpdateCheck=current;write_atomic("update-check.dat",&lastUpdateCheck,sizeof lastUpdateCheck);}
            }
            return;
        }
    }
    if(tick<nextUpdateAttempt)return;
    nextUpdateAttempt=tick+60000;
    U current=plan_time();
    if(!current||(lastUpdateCheck&&current>=lastUpdateCheck&&current-lastUpdateCheck<86400)||!update_idle())return;
    nextUpdateAttempt=tick+300000;
    if(launch_update(1)){
        lastUpdateCheck=current;
        write_atomic("update-check.dat",&lastUpdateCheck,sizeof lastUpdateCheck);
    }
}

static volatile L asrDownloading;
static const W *unpack_asr_zip(const unsigned char *zip,U size,const W *asrDir){
    const W *bad=L"语音模型压缩包格式无效。";
    if(size<22)return bad;
    const unsigned char *end=zip+size-22;
    U off=le32(end+16),cd=le32(end+12);
    if(le32(end)!=0x06054b50||le32(end+4)||z16(end+8)!=z16(end+10)||z16(end+20)||off>size-22||cd!=size-22-off)return bad;
    U pos=off;int gotTok=0,gotMdl=0;
    for(U i=0;i<z16(end+10);i++){
        if(size-22-pos<46)return bad;
        const unsigned char *h=zip+pos;if(le32(h)!=0x02014b50)return bad;
        U fn=z16(h+28),extra=z16(h+30),comment=z16(h+32),next=46+fn+extra+comment;
        if(next>size-22-pos)return bad;
        pos+=next;
        char entry[512];if(!fn||fn>=sizeof entry)continue;
        memcpy(entry,h+46,fn);entry[fn]=0;
        const char *base=entry;for(const char *q=entry;*q;q++)if(*q=='/'||*q=='\\')base=q+1;
        const W *destName=0;
        if(!strcmp(base,"tokens.txt")){destName=L"tokens.txt";gotTok=1;}
        else if(!strcmp(base,"sensevoice.onnx")||!strcmp(base,"model.int8.onnx")||!strcmp(base,"model.onnx")){destName=L"sensevoice.onnx";gotMdl=1;}
        else if(!strcmp(base,"paraformer.onnx")){destName=L"paraformer.onnx";gotMdl=1;}
        if(!destName)continue;
        U loc=le32(h+42),compressed=le32(h+20),actual=le32(h+24),meth=z16(h+10);
        if(actual>320u*1024*1024||loc>off||off-loc<30||le32(zip+loc)!=0x04034b50||
           (z16(h+8)&1)||z16(zip+loc+8)!=meth||z16(zip+loc+26)!=fn)return bad;
        U start=loc+30+fn+z16(zip+loc+28);
        if(start>off||compressed>off-start||memcmp(zip+loc+30,h+46,fn))return bad;
        unsigned char *data=malloc(actual?actual:1);if(!data)return L"内存不足，无法解压语音模型。";
        int ok=0;
        if(!meth&&compressed==actual){memcpy(data,zip+start,actual);ok=1;}
        if(meth==8)ok=inflate_raw(zip+start,compressed,data,actual);
        if(!ok){free(data);return bad;}
        W tmpPath[1024],dstPath[1024];
        _snwprintf(tmpPath,1024,L"%ls\\%ls.tmp",asrDir,destName);
        _snwprintf(dstPath,1024,L"%ls\\%ls",asrDir,destName);
        DeleteFileW(tmpPath);
        ok=write_new(tmpPath,data,actual)&&MoveFileExW(tmpPath,dstPath,1|8);
        free(data);
        if(!ok){DeleteFileW(tmpPath);return L"无法写入语音模型文件，请检查安装目录权限和磁盘空间。";}
    }
    return (gotTok&&gotMdl)?0:bad;
}
static U asr_download_worker(void *unused){
    (void)unused;
    const W *result=0;
    unsigned char *package=0;
    W dir[1024],voicesDir[1024],asrDir[1024],hashPath[1024];
    U nlen=GetModuleFileNameW(0,dir,820);
    if(!nlen||nlen>=800){result=L"无法定位白板安装目录。";goto finish;}
    while(nlen&&dir[nlen-1]!=92)nlen--;
    if(!nlen){result=L"无法定位白板安装目录。";goto finish;}
    dir[nlen]=0;
    _snwprintf(voicesDir,1024,L"%lsVoices",dir);
    _snwprintf(asrDir,1024,L"%lsVoices\\ASR",dir);
    _snwprintf(hashPath,1024,L"%lsVoices\\ASR\\asr.sha256",dir);
    CloudClient cfg={0};
    if(!config(&cfg)){result=L"请先用白板账号连接学校服务器，再下载模型。";goto finish;}
    cfg.session=WinHttpOpen(L"ClassBoard ASR",4,0,0,0);
    if(cfg.session){WinHttpSetTimeouts(cfg.session,6000,6000,15000,45000);cfg.connection=WinHttpConnect(cfg.session,cfg.whost,cfg.port,0);}
    if(!cfg.connection){if(cfg.session)WinHttpCloseHandle(cfg.session);result=L"无法连接学校服务器。";goto finish;}
    unsigned char *meta=0;int n=0,code=cloud_call(&cfg,"asrrelease","",99,&meta,&n);
    if(code==404){result=L"学校服务器尚未上传语音转文字模型。请在管理后台「语音转文字模型」槽位上传。";}
    else if(code==403){result=L"服务器拒绝了本教室设备凭据。";}
    else if(code!=200){result=L"无法读取语音模型信息，请检查网络与服务器版本。";}
    else{
        int len=0;
        if(n<66||meta[64]!='|'||!decimal((char*)meta+65,&len)||len<22||len>335544320){result=L"服务器返回的模型信息无效。";}
        else{
            meta[64]=0;char hash[65];memcpy(hash,meta,65);
            if(!ishexstr(hash,64)){result=L"服务器返回的模型校验码无效。";}
            else if(asr_find_model()&&same_file(hashPath,(const unsigned char *)hash,64)){
                result=L"当前白板已安装服务器最新语音转文字模型，无需重复下载。";
            }else{
                package=malloc((size_t)len);
                if(!package){result=L"内存不足，无法下载语音模型。";}
                else{
                    int ok=1;
                    for(int at=0;at<len;){
                        int pct=(int)(100ull*at/len);
                        PostMessageW(home,APP_ASR_UI,(UP)pct,0);
                        unsigned char *chunk=0;int want=len-at;if(want>1048576)want=1048576;
                        cfg.updateOffset=at;
                        code=cloud_call(&cfg,"asrdownload",hash,want,&chunk,&n);
                        if(code!=200||n!=want){free(chunk);result=code==409?L"下载期间服务器更新了模型，请重试。":L"语音模型下载中断，请检查网络后重试。";ok=0;break;}
                        memcpy(package+at,chunk,(size_t)n);free(chunk);at+=n;
                    }
                    if(ok){
                        PostMessageW(home,APP_ASR_UI,101,0);
                        char got[65];
                        if(!sha_bytes(package,(U)len,got)||strcmp(hash,got)){result=L"语音模型未通过完整性校验，请重试。";}
                        else if(!safe_directory(voicesDir)||!safe_directory(asrDir)){result=L"无法创建 Voices\\ASR 目录，请检查目录权限。";}
                        else{
                            result=unpack_asr_zip(package,(U)len,asrDir);
                            if(!result){
                                DeleteFileW(hashPath);
                                write_new(hashPath,hash,64);
                                result=L"语音转文字模型已下载并安装完成，发送语音时将自动同步展示文字。";
                            }
                        }
                    }
                }
            }
        }
    }
    free(meta);free(package);
    WinHttpCloseHandle(cfg.connection);WinHttpCloseHandle(cfg.session);
finish:
    __atomic_store_n(&asrDownloading,0,__ATOMIC_SEQ_CST);
    PostMessageW(home,APP_ASR_UI,1000,(IP)result);
    return 0;
}
static void start_asr_download(void){
    if(__atomic_exchange_n(&asrDownloading,1,__ATOMIC_SEQ_CST)!=0)return;
    PostMessageW(home,APP_ASR_UI,0,0);
    H th=CreateThread(0,0,asr_download_worker,0,0,0);
    if(!th){__atomic_store_n(&asrDownloading,0,__ATOMIC_SEQ_CST);PostMessageW(home,APP_ASR_UI,1000,(IP)L"无法启动模型下载线程。");return;}
    CloseHandle(th);
}
