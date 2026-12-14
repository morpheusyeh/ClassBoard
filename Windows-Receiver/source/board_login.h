// 教室密码用于换取设备凭据。保存与恢复设备身份时要保持服务器、教室和本机用户的对应关系。
/* School account enrollment. Only a per-user DPAPI-protected device credential persists. */
typedef struct {U size;unsigned char *data;} LoginBlob;
extern int CryptProtectData(LoginBlob *,const W *,LoginBlob *,void *,void *,U,LoginBlob *);
extern int CryptUnprotectData(LoginBlob *,W **,LoginBlob *,void *,void *,U,LoginBlob *);
extern H ShellExecuteW(H,const W *,const W *,const W *,const W *,int);
extern int EnableWindow(H,int);
extern H SetFocus(H);
#define APP_BOARD_LOGIN 0x8061
typedef struct {
    char host[40],room[32],key[65];
    unsigned short port;
} BoardLogin;
_Static_assert(offsetof(BoardLogin,port)==138&&sizeof(BoardLogin)==140,"ClassBoard call credential layout");
typedef struct {BoardLogin grant;char password[129];} BoardLoginJob;
static H loginWindow,loginHost,loginRoom,loginPassword,loginSubmit,loginNote;
static int loginBusy,loginRestartPending;

static void wipe_login(void *memory,size_t size){
    volatile unsigned char *p=memory;
    while(size--)*p++=0;
}
static int login_path(W path[420],W temp[420]){
    if(SHGetFolderPathW(0,0x801c,0,0,path)<0||!append_path(path,420,L"ClassBoard")||!folder(path))return 0;
    if(temp){memcpy(temp,path,420*sizeof(W));if(!append_path(temp,420,L"board-login.tmp"))return 0;}
    return append_path(path,420,L"board-login.bin");
}
static int login_room_valid(const char *room){
    int n=0;
    for(;room[n];n++){
        char c=room[n];
        if((c<'a'||c>'z')&&(c<'0'||c>'9')&&(c!='-'||!n))return 0;
    }
    return n>0&&n<32;
}
static int save_board_login(BoardLogin *login){
    W path[420]={0},temp[420]={0};
    if(!login_path(path,temp))return 0;
    LoginBlob clear={sizeof *login,(unsigned char*)login},encrypted={0};
    if(!CryptProtectData(&clear,L"ClassBoard device credential",0,0,0,1,&encrypted))return 0;
    H f=CreateFileW(temp,0x40000000,0,0,2,0x80,0);
    int saved=0;U written;
    if(f!=(H)(IP)-1){
        saved=WriteFile(f,encrypted.data,encrypted.size,&written,0)&&written==encrypted.size&&FlushFileBuffers(f);
        if(!CloseHandle(f))saved=0;
        saved=saved&&MoveFileExW(temp,path,1|8);
        if(!saved)DeleteFileW(temp);
    }
    LocalFree(encrypted.data);
    return saved;
}
static int read_board_login(CloudClient *c){
    W path[420]={0};
    if(!login_path(path,0))return 0;
    H f=CreateFileW(path,0x80000000,1,0,3,0x80,0);
    if(f==(H)(IP)-1)return GetLastError()==2?0:-1;
    unsigned char bytes[1024];U high=0,got=0,size=GetFileSize(f,&high);
    int loaded=!high&&size&&size<=sizeof bytes&&ReadFile(f,bytes,size,&got,0)&&got==size;
    CloseHandle(f);if(!loaded)return -1;
    LoginBlob encrypted={size,bytes},clear={0};
    if(!CryptUnprotectData(&encrypted,0,0,0,0,1,&clear))return -1;
    BoardLogin login={0};
    int valid=clear.size==sizeof login;
    if(valid){
        memcpy(&login,clear.data,sizeof login);
        valid=!login.host[39]&&!login.room[31]&&!login.key[64]&&login.port&&
            cloud_host_valid(login.host)&&login_room_valid(login.room)&&ishexstr(login.key,64);
    }
    wipe_login(clear.data,clear.size);LocalFree(clear.data);
    if(valid){
        memcpy(c->host,login.host,sizeof c->host);memcpy(c->room,login.room,sizeof c->room);
        memcpy(c->key,login.key,sizeof c->key);c->port=login.port;wide(c->host,c->whost,40);
    }
    wipe_login(&login,sizeof login);return valid?1:-1;
}
static int login_address(const char *input,BoardLogin *login){
    if(!strncmp(input,"https://",8))input+=8;
    size_t length=strlen(input);
    if(length&&input[length-1]=='/')length--;
    if(!length||length>=sizeof login->host)return 0;
    memcpy(login->host,input,length);login->host[length]=0;
    char *port=strchr(login->host,':');
    int value=443;
    if(port){
        *port++=0;
        if(!decimal(port,&value)||value<1||value>65535)return 0;
    }
    if(!cloud_host_valid(login->host))return 0;
    login->port=(unsigned short)value;return 1;
}
static int board_login_exchange(BoardLoginJob *job){
    W host[40];wide(job->grant.host,host,40);
    H session=WinHttpOpen(L"ClassBoard device login",4,0,0,0);
    H connection=0,request=0;U status=0;
    if(session){
        WinHttpSetTimeouts(session,5000,5000,8000,8000);
        connection=WinHttpConnect(session,host,job->grant.port,0);
    }
    if(connection)request=WinHttpOpenRequest(connection,L"POST",L"/board-login",0,0,0,0x00800000);
    if(request){
        char body[430];
        int n=sprintf(body,"user=%s&password=",job->grant.room);
        static const char digits[]="0123456789ABCDEF";
        for(const unsigned char *p=(const unsigned char*)job->password;*p;p++){
            body[n++]='%';body[n++]=digits[*p>>4];body[n++]=digits[*p&15];
        }
        U never=0,sz=4;
        const W *headers=L"X-Board-Client: 1\r\nContent-Type: application/x-www-form-urlencoded\r\n";
        if(WinHttpSetOption(request,88,&never,4)&&WinHttpSendRequest(request,headers,(U)-1,body,(U)n,(U)n,0)&&
           WinHttpReceiveResponse(request,0)&&WinHttpQueryHeaders(request,0x20000013,0,&status,&sz,0)&&status==200){
            unsigned char buffer[65];U received=0,part=0;
            while(received<sizeof buffer){
                if(!WinHttpReadData(request,buffer+received,sizeof buffer-received,&part)){received=0;break;}
                if(!part)break;
                received+=part;
            }
            if(received==64){
                memcpy(job->grant.key,buffer,64);job->grant.key[64]=0;
                if(!ishexstr(job->grant.key,64))status=502;
            }else status=502;
            wipe_login(buffer,sizeof buffer);
        }
        wipe_login(body,sizeof body);WinHttpCloseHandle(request);
    }
    if(connection)WinHttpCloseHandle(connection);
    if(session)WinHttpCloseHandle(session);
    return (int)status;
}
// 在窗口线程之外完成学校请求，避免服务器不可达时阻塞输入。
static U board_login_worker(void *value){
    BoardLoginJob *job=value;
    int status=board_login_exchange(job);
    if(status==200&&!save_board_login(&job->grant))status=500;
    wipe_login(job,sizeof *job);free(job);
    PostMessageW(home,APP_BOARD_LOGIN,(UP)status,0);return 0;
}
static void login_field(H field,char *out,int capacity){
    W value[256]={0};
    int length=GetWindowTextW(field,value,256);
    out[0]=0;
    if(length<255&&!WideCharToMultiByte(65001,0,value,-1,out,capacity,0,0))out[0]=0;
    wipe_login(value,sizeof value);
}
extern int IsChild(H,H);
extern int IsWindowVisible(H);
extern int IsDialogMessageW(H,Msg *);
/* 拦截白板登录窗口的 Tab / Shift+Tab / 回车 / Esc 键盘导航，使键盘可直接切换输入框并提交。 */
static int login_keyboard(Msg *msg){
    if(!loginWindow||!IsWindowVisible(loginWindow))return 0;
    if(msg->hwnd!=loginWindow&&!IsChild(loginWindow,msg->hwnd))return 0;
    return IsDialogMessageW(loginWindow,msg);
}
static IP board_login_window(H hwnd,U message,UP wp,IP lp){
    if(message==0x10){if(!loginBusy)DestroyWindow(hwnd);return 0;}
    if(message==2){loginWindow=0;return 0;}
    if(message==0x111&&(wp&65535)==2){if(!loginBusy)DestroyWindow(hwnd);return 0;}
    if(message==0x111&&(wp&65535)==1&&!loginBusy){
        BoardLoginJob *job=malloc(sizeof *job);if(!job)return 0;
        memset(job,0,sizeof *job);char address[80];
        login_field(loginHost,address,sizeof address);
        login_field(loginRoom,job->grant.room,sizeof job->grant.room);
        login_field(loginPassword,job->password,sizeof job->password);
        SetWindowTextW(loginPassword,L"");
        if(!login_address(address,&job->grant)||!login_room_valid(job->grant.room)||!job->password[0]){
            SetWindowTextW(loginNote,L"请输入学校 HTTPS 地址、教室编号和白板密码。");
            wipe_login(job,sizeof *job);free(job);return 0;
        }
        H thread=CreateThread(0,0,board_login_worker,job,0,0);
        if(!thread){wipe_login(job,sizeof *job);free(job);return 0;}
        CloseHandle(thread);loginBusy=1;
        EnableWindow(loginSubmit,0);SetWindowTextW(loginNote,L"正在验证白板账号…");return 0;
    }
    return DefWindowProcW(hwnd,message,wp,lp);
}
static H board_login_control(const W *type,const W *text,U style,int x,int y,int w,int h,int id){
    H control=CreateWindowExW(0,type,text,style,dp(x),dp(y),dp(w),dp(h),loginWindow,(H)(UP)id,instance,0);
    SendMessageW(control,0x30,(UP)displayFont,1);return control;
}
static void open_board_login(void){
    if(loginWindow){ShowWindow(loginWindow,5);return;}
    static int registered;
    const W *name=L"ClassBoardReceiverAccount";
    if(!registered){
        WClass cls={0};cls.size=sizeof cls;cls.proc=board_login_window;cls.instance=instance;cls.name=name;
        cls.cursor=LoadCursorW(0,(const W *)(UP)32512);cls.brush=(H)(UP)6;
        if(!RegisterClassExW(&cls))return;
        registered=1;
    }
    loginWindow=CreateWindowExW(0,name,L"白板账号登录",0x00ca0000,0x80000000,0x80000000,dp(535),dp(340),home,0,instance,0);
    if(!loginWindow)return;
    board_login_control(L"STATIC",L"学校 HTTPS 地址",0x50000000,20,18,470,24,0);
    loginHost=board_login_control(L"EDIT",L"",0x50810080,20,45,470,29,0);
    board_login_control(L"STATIC",L"白板账号（教室编号）",0x50000000,20,83,210,24,0);
    board_login_control(L"STATIC",L"白板密码",0x50000000,260,83,230,24,0);
    loginRoom=board_login_control(L"EDIT",L"",0x50810080,20,110,220,29,0);
    loginPassword=board_login_control(L"EDIT",L"",0x508100A0,260,110,230,29,0);
    loginNote=board_login_control(L"STATIC",L"请在学校后台的教室列表设置白板密码。",0x50000000,20,159,470,52,0);
    loginSubmit=board_login_control(L"BUTTON",L"登录并连接",0x50010001,20,218,158,40,1);
    SendMessageW(loginHost,0xc5,79,0);SendMessageW(loginRoom,0xc5,31,0);SendMessageW(loginPassword,0xc5,128,0);
    CloudClient previous={0};
    if(config(&previous)){
        W address[80],room[32];
        _snwprintf(address,80,L"https://%ls:%u",previous.whost,(U)previous.port);wide(previous.room,room,32);
        SetWindowTextW(loginHost,address);SetWindowTextW(loginRoom,room);
        wipe_login(&previous,sizeof previous);
    }
    ShowWindow(loginWindow,5);SetFocus(loginHost);
}
static int restart_after_board_login(void){
    W exe[1024];U length=GetModuleFileNameW(0,exe,1024);
    /* 允许重启后的接收端进程将主程序窗口带到前台。 */
    AllowSetForegroundWindow((U)-1);
    if(length&&length<1024&&(IP)ShellExecuteW(home,L"open",exe,L"--reconnect",0,0)>32){
        if(loginWindow)ShowWindow(loginWindow,0);
        DestroyWindow(home);return 1;
    }
    const W *message=L"白板账号已保存。请重新启动接收端以连接教室。";
    if(loginWindow)SetWindowTextW(loginNote,message);
    else MessageBoxW(home,message,L"白板账号登录",0x40);
    return 0;
}
static void finish_board_login(int status){
    loginBusy=0;
    if(!loginWindow)return;
    EnableWindow(loginSubmit,1);
    if(status==200){
        if(__atomic_load_n(&savingDownloads,__ATOMIC_ACQUIRE)){
            loginRestartPending=1;EnableWindow(loginSubmit,0);
            SetWindowTextW(loginNote,L"白板账号已保存。当前文件保存后将重新连接。");
        }else restart_after_board_login();
        return;
    }
    SetWindowTextW(loginNote,status==403?L"白板账号或密码不正确，请核对学校后台的教室设置。":
        status==404?L"学校服务器需要升级才能使用白板账号登录。":
        status==429?L"登录尝试过多，请稍后重试。":
        status==500?L"无法保存设备凭据，请检查 Windows 用户目录权限。":
        L"无法完成登录，请核对服务器地址、证书和网络。");
}
