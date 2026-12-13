// 独立发件窗口不依赖管理面板。输入权限、图片发送和语音草稿均按当前教室状态更新。
/* The compose window shares the receiver's durable outbox and desktop session. */
extern H SetFocus(H);
extern int SetForegroundWindow(H);
extern int GetWindowTextLengthW(H);
extern int IsChild(H,H);
extern int IsWindowVisible(H);
extern int GetCursorPos(Point *);
extern H MonitorFromPoint(Point,U);
extern int IsDialogMessageW(H,Msg *);
extern short GetKeyState(int);

enum {MSG_EDIT=201,MSG_SEND=202,MSG_CLOSE=203,MSG_VOICE=204,MSG_IMAGE=205,MSG_IMAGE_EDIT=206,MSG_COPY=207,MSG_PASTE=208,MSG_CLEAR=209,MSG_OLDER=210,MSG_LATEST=211};
static H composerEdit;
static char pendingClear[40],chatPage[48]="P",chatNext[48],chatHead[40];
static U clearGeneration;
#include "message_history.h"
static const W *composerFeedback;
static int composerError;
static const W composeClass[]=L"ClassBoardTeacherMessageV1";

static void composer_status(const W *text,int error){
    composerFeedback=text;composerError=error;
    if(messageWindow)InvalidateRect(messageWindow,0,0);
}
#include "message_voice.h"
static void composer_update_policy(void);
#include "message_image.h"
#include "message_image_editor.h"
static void composer_update_policy(void){
    if(!messageWindow)return;
    if(messageBlocked){
        if(imageEditor.window)DestroyWindow(imageEditor.window);
        if(voiceInput)composer_finish_voice(0);
        voiceDecoding=0;
    }
    int enabled=!messageBlocked&&!imageSending;
    EnableWindow(composerEdit,enabled);
    EnableWindow(voiceButton,enabled&&!voiceDecoding);
    EnableWindow(imageButton,enabled&&!voiceInput&&!voiceDecoding);
    if(imageEditButton){
        ShowWindow(imageEditButton,draftImage?5:0);
        EnableWindow(imageEditButton,enabled&&!voiceInput&&!voiceDecoding);
    }
    EnableWindow(sendButton,enabled&&!voiceInput&&!voiceDecoding);
    InvalidateRect(messageWindow,0,0);
}
static void composer_hide(void){
    if(voiceInput||voiceDecoding){
        composer_finish_voice(0);
        voiceDecoding=0;
        EnableWindow(voiceButton,1);
        EnableWindow(sendButton,1);
        composer_status(0,0);
    }
    ShowWindow(messageWindow,0);
}
static void composer_send(void){
    if(messageBlocked||voiceInput||voiceDecoding||imageSending||imageEditor.window)return;
    W text[301];char utf8[1201];int first=0;
    int n=GetWindowTextW(composerEdit,text,301);
    for(int i=0;i<n;i++)if(text[i]<32||text[i]==127)text[i]=' ';
    while(n&&text[n-1]==' ')n--;
    while(first<n&&text[first]==' ')first++;
    if(first==n&&!draftImage){composer_status(L"请先输入消息内容。",1);SetFocus(composerEdit);return;}
    if(!hasServer){composer_status(L"请先在接收端配置学校服务器。",1);return;}
    int bytes=WideCharToMultiByte(65001,0,text+first,n-first,utf8,1200,0,0);
    utf8[bytes]=0;
    if(draftImage){composer_send_image(utf8,bytes);return;}
    if(!planReady){composer_status(L"本机发送队列不可用，请检查白板存储。",1);return;}
    if(outbox.count>=32){composer_status(L"发送队列已满，请稍后重试。",1);return;}
    if(!bytes||!queue_event(utf8,0)){composer_status(L"消息未加入发送队列，请重试。",1);return;}
    SetWindowTextW(composerEdit,L"");
    composer_status(cloudStatus==1?L"已加入发送队列。":L"已保存，服务器连接后自动发送。",0);
    if(!messageBlocked)SetFocus(composerEdit);
}
static int composer_keyboard(Msg *msg){
    if(image_editor_keyboard(msg))return 1;
    if(!messageWindow||(msg->hwnd!=messageWindow&&!IsChild(messageWindow,msg->hwnd)))return 0;
    if(msg->message==0x100){
        if(msg->wp==27){composer_hide();return 1;}
        if(msg->wp==13&&GetKeyState(0x11)<0){composer_send();return 1;}
    }
    if(msg->wp==9&&(msg->message==0x100||msg->message==0x101))
        return IsDialogMessageW(messageWindow,msg);
    return 0;
}
static IP composer_proc(H hwnd,U msg,UP wp,IP lp){
    if(msg==0x10){composer_hide();return 0;}
    if(msg==0x113&&wp==MSG_VOICE_TIMER){
        if(voiceInput&&(__atomic_load_n(&voiceBuffer.flags,__ATOMIC_ACQUIRE)&1)){
            composer_finish_voice(1);composer_update_policy();
        }
        return 0;
    }
    if(msg==2){strcpy(chatPage,"P");chatNext[0]=chatHead[0]=0;if(imageEditor.window)DestroyWindow(imageEditor.window);composer_finish_voice(0);composer_clear_image();imageButton=imageEditButton=0;imageSending=0;voiceDecoding=0;messageWindow=0;composerEdit=composerReplies=0;replyFeedGeneration=0;voiceButton=0;sendButton=0;return 0;}
    if(msg==0x0006&&composerReplies)InvalidateRect(composerReplies,0,0);
    if(msg==5&&composerReplies){
        Rect r;GetClientRect(hwnd,&r);
        int height=r.bottom-dp(377);
        SetWindowPos(composerReplies,0,0,0,dp(460),height>0?height:0,0x0002|0x0004|0x0010);
        InvalidateRect(composerReplies,0,0);
    }
    if(msg==20)return 1;
    if(msg==MSG_IMAGE_RESULT){composer_image_result((int)wp);return 0;}
    if(msg==0x111){
        switch(wp&65535){
        case MSG_LATEST:
            strcpy(chatPage,"P");chatNext[0]=0;return 0;
        case MSG_OLDER:
            if(*chatNext){strcpy(chatPage,chatNext);chatNext[0]=0;}
            else composer_status(L"没有更早记录，或需要更新服务器。",0);
            return 0;
        case MSG_CLEAR:{
            if(chatPage[1]){composer_status(L"请先返回最新记录，再清空对话。",0);return 0;}
            if(cloudStatus!=1||!chatReady||chatLegacy||replyFeedGeneration!=cloudGeneration){
                composer_status(L"请连接新版学校服务器后再清空。",1);return 0;
            }
            if(!chatCount||(*pendingClear&&clearGeneration==cloudGeneration))return 0;
            const char *highest[2]={"0","0"};
            for(unsigned i=0;i<chatCount;i++){
                int side=chatRows[i].incoming;
                const char *id=chatRows[i].id,*prev=highest[side];
                if(strlen(id)>strlen(prev)||(strlen(id)==strlen(prev)&&strcmp(id,prev)>0))highest[side]=id;
            }
            char cursor[40];if(*chatHead)strcpy(cursor,chatHead);else sprintf(cursor,"%s:%s",highest[0],highest[1]);
            U generation=cloudGeneration;
            if(MessageBoxW(hwnd,L"清空本教室白板上的对话？教师账号的记录不受影响。",L"清空对话",0x134)==6&&
               generation==cloudGeneration&&cloudStatus==1){
                strcpy(pendingClear,cursor);clearGeneration=generation;
                composer_status(L"正在清空对话…",0);
            }
            return 0;
        }
        case MSG_COPY:
            if(GetWindowTextLengthW(composerEdit)){
                U start=0,end=0;
                SendMessageW(composerEdit,0xb0,(UP)&start,(IP)&end);
                if(start==end)SendMessageW(composerEdit,0xb1,0,-1);
                SendMessageW(composerEdit,0x301,0,0);
            }
            return 0;
        case MSG_PASTE:
            if(!messageBlocked&&!imageSending&&!voiceInput&&!voiceDecoding){
                SetFocus(composerEdit);SendMessageW(composerEdit,0x302,0,0);
            }
            return 0;
        case MSG_SEND:composer_send();return 0;
        case MSG_CLOSE:composer_hide();return 0;
        case MSG_VOICE:if(!messageBlocked){composer_toggle_voice();composer_update_policy();}return 0;
        case MSG_IMAGE:if(!messageBlocked){composer_choose_image();composer_update_policy();}return 0;
        case MSG_IMAGE_EDIT:open_image_editor();return 0;
        case MSG_EDIT:
            if((wp>>16)==0x300){
                if(!voiceInput&&!voiceDecoding&&!imageSending)composer_status(0,0);
                else InvalidateRect(hwnd,0,0);
            }
            return 0;
        }
    }
    if(msg==15){
        Paint ps;H dc=BeginPaint(hwnd,&ps);Rect r;GetClientRect(hwnd,&r);
        ui_panel(dc,r,dp(82));
        label(dc,L"发给教师",rect(dp(22),dp(12),r.right-dp(22),dp(44)),dp(26),700,UI_INK,4|32);
        const W *connection=!hasServer?L"学校服务器未配置":cloudStatus==1?L"学校服务器已连接":
            cloudStatus==3?L"学校服务器拒绝设备配置":cloudStatus==4?L"此教室已有白板在线":
            (cloudGeneration&1)?L"正在连接学校服务器":L"学校服务器未连接";
        U connectionInk=hasServer&&cloudStatus==1?RGB(24,112,75):UI_MUTED;
        Rect indicator=rect(dp(23),dp(54),dp(29),dp(60));
        ui_round(dc,indicator,dp(6),connectionInk);
        label(dc,connection,rect(dp(36),dp(45),r.right-dp(22),dp(70)),dp(15),500,connectionInk,4|32);
        label(dc,L"消息内容",rect(dp(22),dp(93),dp(180),dp(120)),dp(17),600,RGB(34,48,66),4|32);
        W count[24];_snwprintf(count,24,L"%d / 300",composerEdit?GetWindowTextLengthW(composerEdit):0);
        label(dc,count,rect(r.right-dp(180),dp(93),r.right-dp(22),dp(120)),dp(14),400,RGB(80,94,111),2|4|32);
        const W *hint=messageBlocked?L"禁止发信息 · 教师已关闭本教室白板发件":composerFeedback?composerFeedback:draftImage?(draftImageEdited?L"已附加编辑后的图片":L"已附加原图 · 可点击编辑图片"):L"发送给本教室教师 · Ctrl+Enter 发送";
        label(dc,hint,rect(dp(22),dp(218),r.right-dp(22),dp(245)),dp(15),500,
              (messageBlocked||composerError)?RGB(166,40,50):RGB(71,90,114),4|32);
        if(outbox.count){
            W pending[42];_snwprintf(pending,42,L"待发送：%u 条",outbox.count);
            Rect queue=rect(dp(22),dp(300),dp(164),dp(327));
            ui_round(dc,queue,dp(11),RGB(228,240,248));
            label(dc,pending,rect(dp(31),dp(300),dp(155),dp(327)),dp(15),600,UI_ACCENT,4|32);
        }
        label(dc,L"教室对话",rect(dp(22),dp(335),r.right-dp(22),dp(362)),dp(17),600,UI_INK,4|32);
        EndPaint(hwnd,&ps);return 0;
    }
    return DefWindowProcW(hwnd,msg,wp,lp);
}
// 按目标显示器的工作区定位，给任务栏和屏幕边缘留出空间。
static void position_message_window(void){
    Point cursor;
    H monitor=GetCursorPos(&cursor)?MonitorFromPoint(cursor,2):MonitorFromWindow(home,2);
    MonitorInfo info={.size=sizeof info};
    Rect window;
    if(!GetMonitorInfoW(monitor,&info)||!GetWindowRect(messageWindow,&window))return;
    int horizontal=(info.work.right-info.work.left)-(window.right-window.left);
    int available=info.work.bottom-info.work.top;
    int height=dp(654);
    if(height>available)height=available;
    int vertical=available-height;
    int x=info.work.left+(horizontal>0?horizontal/2:0);
    int y=info.work.top+(vertical>0?vertical*2/3:0);
    SetWindowPos(messageWindow,0,x,y,window.right-window.left,height,0x0004|0x0010);
}
static void open_message_window(void){
    if(imageEditor.window){SetForegroundWindow(imageEditor.window);return;}
    if(!messageWindow){
        static int registered;
        if(!registered){
            WClass cls={0};cls.size=sizeof cls;cls.proc=composer_proc;cls.instance=instance;
            cls.cursor=LoadCursorW(0,(W *)(UP)32512);cls.icon=LoadIconW(instance,(W *)(UP)1);cls.name=composeClass;
            if(!RegisterClassExW(&cls))return;
            cls.proc=chat_proc;cls.name=chatClass;
            if(!RegisterClassExW(&cls))return;
            registered=1;
        }
        messageWindow=CreateWindowExW(0x00040008,composeClass,L"课堂白板 · 发给教师",0x00ca0000,
            0x80000000,0x80000000,dp(520),dp(654),0,0,instance,0);
        if(!messageWindow)return;
        composerEdit=CreateWindowExW(0x200,L"EDIT",L"",0x50a11044,dp(22),dp(122),dp(460),dp(91),
            messageWindow,(H)(UP)MSG_EDIT,instance,0);
        composerReplies=CreateWindowExW(0x200,chatClass,L"教室对话",0x50210000,dp(22),dp(365),dp(460),dp(220),
            messageWindow,0,instance,0);
        for(int i=0;i<2;i++){
            H page=CreateWindowExW(0,L"BUTTON",i?L"最新":L"更早",0x50010000,dp(174+i*96),dp(330),dp(88),dp(32),
                messageWindow,(H)(UP)(i?MSG_LATEST:MSG_OLDER),instance,0);
            SendMessageW(page,0x30,(UP)displayFont,1);
        }
        H clear=CreateWindowExW(0,L"BUTTON",L"清空对话",0x50010000,dp(366),dp(330),dp(116),dp(32),
            messageWindow,(H)(UP)MSG_CLEAR,instance,0);
        SendMessageW(clear,0x30,(UP)displayFont,1);
        H copy=CreateWindowExW(0,L"BUTTON",L"复制",0x50010000,dp(178),dp(87),dp(68),dp(32),
            messageWindow,(H)(UP)MSG_COPY,instance,0);
        H paste=CreateWindowExW(0,L"BUTTON",L"粘贴",0x50010000,dp(254),dp(87),dp(68),dp(32),
            messageWindow,(H)(UP)MSG_PASTE,instance,0);
        SendMessageW(copy,0x30,(UP)displayFont,1);
        SendMessageW(paste,0x30,(UP)displayFont,1);
        voiceButton=CreateWindowExW(0,L"BUTTON",L"语音转文字",0x50010000,dp(22),dp(259),dp(140),dp(36),
            messageWindow,(H)(UP)MSG_VOICE,instance,0);
        imageButton=CreateWindowExW(0,L"BUTTON",L"选择原图",0x50010000,dp(168),dp(259),dp(108),dp(36),
            messageWindow,(H)(UP)MSG_IMAGE,instance,0);
        imageEditButton=CreateWindowExW(0,L"BUTTON",L"编辑图片",0x40010000,dp(350),dp(299),dp(132),dp(33),
            messageWindow,(H)(UP)MSG_IMAGE_EDIT,instance,0);
        H close=CreateWindowExW(0,L"BUTTON",L"关闭",0x50010000,dp(288),dp(259),dp(78),dp(36),
            messageWindow,(H)(UP)MSG_CLOSE,instance,0);
        sendButton=CreateWindowExW(0,L"BUTTON",L"发送",0x50010001,dp(376),dp(259),dp(106),dp(36),
            messageWindow,(H)(UP)MSG_SEND,instance,0);
        if(!composerEdit||!composerReplies||!voiceButton||!imageButton||!imageEditButton||!close||!sendButton){DestroyWindow(messageWindow);return;}
        SendMessageW(composerEdit,0xc5,300,0);
        SendMessageW(composerEdit,0x30,(UP)displayFont,1);
        SendMessageW(voiceButton,0x30,(UP)displayFont,1);
        SendMessageW(imageButton,0x30,(UP)displayFont,1);
        SendMessageW(imageEditButton,0x30,(UP)displayFont,1);
        SendMessageW(close,0x30,(UP)displayFont,1);
        SendMessageW(sendButton,0x30,(UP)displayFont,1);
    }
    if(!IsWindowVisible(messageWindow)){
        if(replyFeedGeneration!=cloudGeneration||!(cloudGeneration&1))composer_show_replies(0,0);
        position_message_window();
    }
    composer_update_policy();
    ShowWindow(messageWindow,9);
    SetForegroundWindow(messageWindow);
    if(!messageBlocked)SetFocus(composerEdit);
}
