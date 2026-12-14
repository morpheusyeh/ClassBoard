// 管理面板和托盘管理共用教师密码。学生发件入口保持独立，不在此处处理学校登录。
/* Optional classroom lock. Only the receiver's management window uses this state. */
extern L BCryptOpenAlgorithmProvider(H *,const W *,const W *,U);
extern L BCryptDeriveKeyPBKDF2(H,unsigned char *,U,unsigned char *,U,uint64_t,unsigned char *,U,U);
extern L BCryptCloseAlgorithmProvider(H,U);
extern IP DialogBoxIndirectParamW(H,const void *,H,IP (*)(H,U,UP,IP),IP);
extern int EndDialog(H,IP);
extern H GetDlgItem(H,int);
extern int GetWindowTextW(H,W *,int);
extern H SetFocus(H);
extern int MapDialogRect(H,Rect *);
extern U GetCurrentThreadId(void);
extern int AttachThreadInput(U,U,int);

typedef struct {unsigned char salt[16],digest[32];} LockRecord;
static LockRecord lockRecord;
enum { SET_PASSWORD, RESTORE_WINDOW, EXIT_RECEIVER };
static int hiddenSaved, classroomLocked,lockPrompt,hasPassword,lockAction;
static void load_management(void){
    if(!planReady)return;
    LockRecord old;
    int hidden=read_file("tray-lock.dat",&old,sizeof old);
    hiddenSaved=classroomLocked=hidden!=0;
    hasPassword=read_file("teacher-pass.dat",&lockRecord,sizeof lockRecord);
    if(hasPassword==0&&hidden==1){
        lockRecord=old;
        /* Keep the legacy marker until the verifier has been saved independently. */
        hasPassword=write_atomic("teacher-pass.dat",&old,sizeof old)?1:-1;
    }
}
static H lockWindow;
static uint64_t retryAfter;

/* 点击托盘图标时前台焦点常停留在任务栏，临时附加输入队列以确保密码框直接获焦可输入。 */
static void focus_lock_dialog(H dlg,H input){
    H fg=GetForegroundWindow();
    U fgTid=fg?GetWindowThreadProcessId(fg,0):0,curTid=GetCurrentThreadId();
    int attached=fgTid&&fgTid!=curTid&&AttachThreadInput(curTid,fgTid,1);
    ShowWindow(dlg,5);
    SetWindowPos(dlg,(H)(IP)-1,0,0,0,0,0x43);
    SetWindowPos(dlg,(H)(IP)-2,0,0,0,0,0x43);
    BringWindowToTop(dlg);
    SetForegroundWindow(dlg);
    if(input)SetFocus(input);
    if(attached)AttachThreadInput(curTid,fgTid,0);
}

static int password_digest(const W *word,int length,unsigned char salt[16],unsigned char out[32]){
    H provider=0;
    if(BCryptOpenAlgorithmProvider(&provider,L"SHA256",0,8)<0)return 0;
    L result=BCryptDeriveKeyPBKDF2(provider,(unsigned char*)word,(U)length*sizeof(W),salt,16,180000,out,32,0);
    BCryptCloseAlgorithmProvider(provider,0);
    return result>=0;
}
static int change_lock(W *input,int length,const W *again,int repeatLength){
    if(!planReady||hasPassword<0)return -1;
    if(!length)return 0;
    LockRecord next=lockRecord;
    if(!hasPassword){
        if((lockAction!=SET_PASSWORD&&lockAction!=RESTORE_WINDOW)||length<6||repeatLength!=length||
           !bytes_eq((unsigned char*)input,(const char*)again,length*sizeof(W)))return 0;
        if(BCryptGenRandom(0,next.salt,sizeof next.salt,2)<0||
           !password_digest(input,length,next.salt,next.digest)||
           !write_atomic("teacher-pass.dat",&next,sizeof next))return -1;
        lockRecord=next;hasPassword=1;
    }else{
        if(!password_digest(input,length,next.salt,next.digest))return -1;
        unsigned int diff=0;
        for(unsigned i=0;i<sizeof next.digest;i++)diff|=next.digest[i]^lockRecord.digest[i];
        if(diff){retryAfter=GetTickCount64()+2000;return 0;}
    }
    return 1;
}
static H lock_control(H dlg,const W *cls,const W *caption,U style,int x,int y,int width,int height,int id){
    Rect box={x,y,x+width,y+height};MapDialogRect(dlg,&box);
    H control=CreateWindowExW(0,cls,caption,style|0x50000000,box.left,box.top,box.right-box.left,box.bottom-box.top,dlg,(H)(UP)id,instance,0);
    SendMessageW(control,0x30,(UP)displayFont,1);return control;
}
static IP lock_dialog(H dlg,U msg,UP wp,IP lp){
    static H background;
    (void)lp;
    if((msg==0x136||msg==0x138)&&background){
        if(msg==0x138){SetBkMode((H)wp,1);SetTextColor((H)wp,UI_INK);}
        return (IP)background;
    }
    if(msg==2&&background){DeleteObject(background);background=0;}

    if(msg==0x110){
        background=CreateSolidBrush(UI_CANVAS);
        lockWindow=dlg;
        SetWindowTextW(dlg,!hasPassword||lockAction==SET_PASSWORD?L"设置教师管理密码":lockAction==EXIT_RECEIVER?L"退出白板接收端":L"恢复白板管理窗口");
        lock_control(dlg,L"STATIC",hasPassword?L"请输入本机教师管理密码。":L"设置教师管理密码，用于退出接收端和恢复管理窗口。",0,9,7,200,28,0);
        H first=lock_control(dlg,L"EDIT",L"",0x8100a0,9,37,200,15,301);
        SendMessageW(first,0xc5,64,0);
        if(!hasPassword){
            lock_control(dlg,L"STATIC",L"再次输入密码（6 至 64 个字符）",0,9,56,200,16,0);
            H second=lock_control(dlg,L"EDIT",L"",0x8100a0,9,73,200,15,302);
            SendMessageW(second,0xc5,64,0);
        }
        lock_control(dlg,L"STATIC",L"",0,9,92,200,18,303);
        lock_control(dlg,L"BUTTON",L"确认",0x10001,65,113,74,18,1);
        lock_control(dlg,L"BUTTON",L"取消",0x10000,145,113,64,18,2);
        focus_lock_dialog(dlg,first);return 0;
    }
    if(msg==0x10||(msg==0x111&&(wp&65535)==2)){EndDialog(dlg,0);return 1;}
    if(msg==0x111&&(wp&65535)==1){
        H feedback=GetDlgItem(dlg,303);
        if(hasPassword&&GetTickCount64()<retryAfter){SetWindowTextW(feedback,L"请稍等两秒再试。");return 1;}
        W first[65]={0},again[65]={0};
        int n=GetWindowTextW(GetDlgItem(dlg,301),first,65);
        int second=hasPassword?0:GetWindowTextW(GetDlgItem(dlg,302),again,65);
        int result=change_lock(first,n,again,second);
        volatile W *a=first,*b=again;for(int i=0;i<65;i++){a[i]=0;b[i]=0;}
        if(result==1){
            /* 模态框关闭前先显示主窗口，让系统将前台焦点直接交接给主程序窗口。 */
            if((lockAction==RESTORE_WINDOW||lockAction==SET_PASSWORD)&&!classroomLocked)ShowWindow(home,5);
            EndDialog(dlg,1);
        }
        else SetWindowTextW(feedback,result<0?L"保存失败，请检查本机存储。":hasPassword?L"密码有误，请重试。":L"请两次输入相同的密码，至少 6 个字符。");
        return 1;
    }
    return 0;
}
// 只隐藏图标，不授权管理操作。没有有效密码或保存失败时仅本次隐藏，避免写入空密码记录。
static void hide_tray_icon(void){
    if(lockPrompt||classroomLocked)return;
    hiddenSaved=hasPassword==1&&write_atomic("tray-lock.dat",&lockRecord,sizeof lockRecord);
    classroomLocked=1;
    Shell_NotifyIconW(2,&tray);
    trayHidden=1;
    ShowWindow(home,0);
}
static void management(int action){
    if(lockPrompt){if(lockWindow)focus_lock_dialog(lockWindow,GetDlgItem(lockWindow,301));return;}
    if(action==SET_PASSWORD&&hasPassword==1){
        MessageBoxW(home,L"本机已设置教师管理密码。",L"管理密码",0x40);return;
    }
    if(action!=SET_PASSWORD&&action!=RESTORE_WINDOW&&!hasPassword){
        MessageBoxW(home,L"请先打开主程序设置教师管理密码。",L"管理密码",0x30);
        return;
    }
    lockAction=action;
    /* Empty, DWORD-aligned standard DLGTEMPLATE; controls are created at WM_INITDIALOG. */
    static const struct {U style,extended;unsigned short count,x,y,w,h,menu,cls,title;} dlg={
        0x80c80a80,0,0,0,0,219,139,0,0,0};
    lockPrompt=1;
    IP rc=DialogBoxIndirectParamW(instance,&dlg,(trayHidden||classroomLocked)?0:home,lock_dialog,0);
    lockWindow=0;lockPrompt=0;
    if(rc!=1)return;
    if(action==EXIT_RECEIVER){DestroyWindow(home);return;}
    if(action==SET_PASSWORD){
        /* 初始教师管理密码设置完成后立即弹出并置前主程序窗口。 */
        tray_restore();
    }else if(action==RESTORE_WINDOW){
        if(hiddenSaved){
            W path[455];task_path(path,"tray-lock.dat");
            if(!DeleteFileW(path)){MessageBoxW(0,L"无法保存恢复状态。",L"课堂白板",0x30);return;}
        }
        hiddenSaved=classroomLocked=0;tray_restore();
    }
}
