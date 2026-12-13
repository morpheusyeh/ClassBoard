// 登录自启与桌面发件入口是两种快捷方式。切换自启状态时不要一并移除发件入口。
/* Per-user shortcuts in the Startup folder and on the desktop. */
extern L SHGetFolderPathW(H,int,H,U,W *);
extern U GetFileAttributesW(const W *);
extern int DeleteFileW(const W *);
extern int MoveFileExW(const W *,const W *,U);
extern int lstrcmpiW(const W *,const W *);
extern W *GetCommandLineW(void);
extern W **CommandLineToArgvW(const W *,int *);
extern H LocalFree(H);
extern H CreateMutexW(void *,int,const W *);
extern H FindWindowW(const W *,const W *);
extern int SetForegroundWindow(H);
extern U GetWindowThreadProcessId(H,U *);
extern int AllowSetForegroundWindow(U);
typedef struct ShellLink ShellLink;
typedef struct PersistFile PersistFile;
struct ShellLink { struct {
    L (*query)(ShellLink*,const Guid*,void**);void *add;U (*release)(ShellLink*);
    L (*getPath)(ShellLink*,W*,int,void*,U);void *getId,*setId,*getDescription;
    L (*setDescription)(ShellLink*,const W*);void *getDirectory;
    L (*setDirectory)(ShellLink*,const W*);L (*getArguments)(ShellLink*,W*,int);
    L (*setArguments)(ShellLink*,const W*);void *getHotkey,*setHotkey,*getShowCmd,*setShowCmd;
    L (*getIcon)(ShellLink*,W*,int,int*);L (*setIcon)(ShellLink*,const W*,int);
    void *relative,*resolve;L (*setPath)(ShellLink*,const W*);
} *vt;};
struct PersistFile {struct {
    void *query,*add;U (*release)(PersistFile*);void *classId,*dirty;
    L (*load)(PersistFile*,const W*,U);L (*save)(PersistFile*,const W*,int);
} *vt;};
static const Guid linkClass={0x00021401,0,0,{0xc0,0,0,0,0,0,0,0x46}};
static const Guid linkInterface={0x000214f9,0,0,{0xc0,0,0,0,0,0,0,0x46}};
static const Guid fileInterface={0x0000010b,0,0,{0xc0,0,0,0,0,0,0,0x46}};
static H startupButton;
static int shortcut_path(W out[320],int folder,int create,const W *leaf){
    if(SHGetFolderPathW(0,folder|(create?0x8000:0),0,0,out)<0)return 0;
    int n=0;while(n<260&&out[n])n++;if(!n||n>=260)return 0;
    do{out[n++]=*leaf;}while(*leaf++);
    return 1;
}
static int startup_path(W out[320],int create){
    return shortcut_path(out,7,create,L"\\ClassBoard-Receiver.lnk");
}
static int shell_shortcut(const W *shortcut,int write,const W *arguments,const W *description,int explicitIcon){
    W exe[1024],directory[1024];int ok=0;
    if(!comReady||(!write&&GetFileAttributesW(shortcut)==(U)-1))return 0;
    U n=GetModuleFileNameW(0,exe,1024);if(!n||n>=1024)return 0;
    ShellLink *link=0;PersistFile *file=0;
    if(CoCreateInstance(&linkClass,0,1,&linkInterface,(void**)&link)<0)return 0;
    if(link->vt->query(link,&fileInterface,(void**)&file)>=0){
        if(write){
            memcpy(directory,exe,(n+1)*sizeof(W));
            while(n&&directory[n-1]!='\\'&&directory[n-1]!='/')n--;
            directory[n]=0;
            W temp[332];int at=0;while(shortcut[at]){temp[at]=shortcut[at];at++;}
            const W *suffix=L".new.lnk";do{temp[at++]=*suffix;}while(*suffix++);
            ok=link->vt->setPath(link,exe)>=0 && link->vt->setDirectory(link,directory)>=0 &&
                link->vt->setArguments(link,arguments)>=0 && link->vt->setDescription(link,description)>=0 &&
                (!explicitIcon||link->vt->setIcon(link,exe,-1)>=0) &&
                file->vt->save(file,temp,1)>=0 && MoveFileExW(temp,shortcut,1|8);
            if(!ok)DeleteFileW(temp);
        }else{
            W target[1024]={0},actual[32]={0};
            ok=file->vt->load(file,shortcut,0)>=0 && link->vt->getPath(link,target,1024,0,0)>=0 &&
                !lstrcmpiW(target,exe) && link->vt->getArguments(link,actual,32)>=0 &&
                !lstrcmpiW(actual,arguments);
            if(ok&&explicitIcon){
                int index=0;
                ok=link->vt->getIcon(link,target,1024,&index)>=0&&index==-1&&!lstrcmpiW(target,exe);
            }
        }
        file->vt->release(file);
    }
    link->vt->release(link);return ok;
}
static int startup_shortcut(int write){
    W shortcut[320];
    return startup_path(shortcut,write)&&shell_shortcut(shortcut,write,L"--autostart",L"课堂白板接收端：登录后自动连接教室",0);
}
enum { MESSAGE_SHORTCUT_TIMER = 0x4353 };
extern void SHChangeNotify(L,U,const void *,const void *);
static int message_shortcut(void){
    W shortcut[320];
    if(!shortcut_path(shortcut,0x10,1,L"\\课堂白板 - 发给教师.lnk"))return 0;
    if(shell_shortcut(shortcut,0,L"--message",L"",1))return 1;
    int existed=GetFileAttributesW(shortcut)!=(U)-1;
    if(!shell_shortcut(shortcut,1,L"--message",L"向本教室教师发送消息",1))return 0;
    SHChangeNotify(existed?0x2000:2,5,shortcut,0); /* UPDATEITEM / CREATE, PATHW */
    return 1;
}
enum LaunchMode { LAUNCH_HOME, LAUNCH_LOGIN, LAUNCH_MESSAGE, LAUNCH_RECONNECT };
static enum LaunchMode launch_mode(void){
    int argc=0;W **argv=CommandLineToArgvW(GetCommandLineW(),&argc);
    enum LaunchMode mode=LAUNCH_HOME;
    if(argv&&argc==2){
        if(!lstrcmpiW(argv[1],L"--autostart"))mode=LAUNCH_LOGIN;
        if(!lstrcmpiW(argv[1],L"--message"))mode=LAUNCH_MESSAGE;
        if(!lstrcmpiW(argv[1],L"--reconnect"))mode=LAUNCH_RECONNECT;
    }
    if(argv)LocalFree(argv);
    return mode;
}
static void set_startup_caption(void){
    SetWindowTextW(startupButton,startup_shortcut(0)?L"关闭开机自启":L"启用开机自启");
}
static void toggle_startup(void){
    int enabled=startup_shortcut(0);W shortcut[320];
    int ok=enabled?(startup_path(shortcut,0)&&DeleteFileW(shortcut)):startup_shortcut(1);
    set_startup_caption();
    if(!ok){MessageBoxW(home,L"无法更新当前账户的启动文件夹。请确认已解压到固定目录，或联系管理这台电脑的老师。",L"开机自启",0x30);return;}
    if(!enabled){
        CloudClient configured={0};
        if(!(cloudGeneration&1)&&config(&configured))toggle_cloud();
    }
    MessageBoxW(home,enabled?L"已关闭此账户的开机自启。":L"已启用。下次登录此 Windows 账户后，接收端会自动启动。有本教室配置文件时会自动连接服务器。",L"课堂白板",0x40);
}
