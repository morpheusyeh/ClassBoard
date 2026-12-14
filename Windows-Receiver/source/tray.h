// 托盘图标与管理面板分别控制显示状态。恢复图标不应顺带打开主窗口。
/* Legacy callback format also supports the keyboard context menu. */
typedef struct {
    U size;H window;U id,flags,message;H icon;W tip[128];U state,mask;
    W info[256];U version;W title[64];U infoFlags;Guid guid;H balloonIcon;
} TrayIcon;
_Static_assert(sizeof(TrayIcon)==976,"NOTIFYICONDATAW x64");
extern int Shell_NotifyIconW(U,TrayIcon *);
extern U RegisterWindowMessageW(const W *);
extern H CreatePopupMenu(void);
extern int AppendMenuW(H,U,UP,const W *);
extern int TrackPopupMenu(H,U,int,int,int,H,const Rect *);
extern int GetCursorPos(Point *);
extern int DestroyMenu(H);
extern int BringWindowToTop(H);
enum {TRAY_EVENT=0x8051,TRAY_OPEN=0x8052};
static TrayIcon tray;
static U shellRestart;
static int trayHidden;
/* 将隐藏或后台的主程序窗口稳定恢复到屏幕最前并移除托盘图标。 */
static void tray_restore(void){
    trayHidden=0;
    ShowWindow(home,9);
    ShowWindow(home,5);
    /* 短暂置顶再恢复常规层级，避免关闭无父密码框后被系统压在其他窗口后面。 */
    SetWindowPos(home,(H)(IP)-1,0,0,0,0,0x43);
    SetWindowPos(home,(H)(IP)-2,0,0,0,0,0x43);
    BringWindowToTop(home);
    SetForegroundWindow(home);
    UpdateWindow(home);
    Shell_NotifyIconW(2,&tray);
}
static void tray_hide(void){
    Shell_NotifyIconW(0,&tray);
    trayHidden=1;ShowWindow(home,0);
}
#include "traylock.h"
static void tray_menu(void){
    H menu=CreatePopupMenu();if(!menu)return;
    AppendMenuW(menu,0,1,L"打开课堂白板");
    AppendMenuW(menu,0,4,L"发给教师…");
    AppendMenuW(menu,0,5,L"检查并安装更新…");
    AppendMenuW(menu,slideCount?0:3,6,L"清空白板图片…");
    AppendMenuW(menu,0,3,L"隐藏托盘图标…");
    AppendMenuW(menu,0,2,L"退出接收端（需要密码）…");
    Point at={0};GetCursorPos(&at);SetForegroundWindow(home);
    int choice=TrackPopupMenu(menu,0x102,at.x,at.y,0,home,0);
    DestroyMenu(menu);PostMessageW(home,0,0,0);
    if(choice==1)management(RESTORE_WINDOW);else if(choice==4)open_message_window();else if(choice==5)check_release();else if(choice==6){
        if(MessageBoxW(home,L"清空本次收到的图片并退出图片展示？",L"清空白板图片",0x40000|0x24|0x100)==6){
            unsigned char clear='J';
            Command command={.action=A_SCENE,.revision=revision,.data=&clear,.size=1};
            handle_request(&command);
        }
    }else if(choice==3)management(HIDE_ICON);else if(choice==2)management(EXIT_RECEIVER);
}
static void tray_init(H icon){
    tray.size=sizeof tray;tray.window=home;tray.id=1;tray.flags=7;
    tray.message=TRAY_EVENT;tray.icon=icon;
    const W tip[]=L"课堂白板 · 点击打开接收端";memcpy(tray.tip,tip,sizeof tip);
    shellRestart=RegisterWindowMessageW(L"TaskbarCreated");
}
