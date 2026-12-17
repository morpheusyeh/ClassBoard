// 白板主线程维护窗口、展示和播放状态。网络线程通过消息交付指令，不能直接操作这些窗口资源。
#include "win.h"
extern int _snwprintf(W *,size_t,const W *,...);
extern int WideCharToMultiByte(U,U,const W *,int,char *,int,const char *,int *);
typedef UP Socket;
static int net_send(Socket s,const char *p,int n){return send(s,p,n,0);}
static int net_recv(Socket s,char *p,int n){return recv(s,p,n,0);}
// 空闲连接只短暂等待下一条请求。首批字节到达后恢复正常超时，慢速上传仍有原有接收时间。
static int next_request(Socket s,char *p,int n){
    int timeout=2000;
    if(setsockopt(s,0xffff,0x1006,(char *)&timeout,4))return -1;
    int got=net_recv(s,p,n);
    timeout=12000;
    if(setsockopt(s,0xffff,0x1006,(char *)&timeout,4))return -1;
    return got;
}
#include "remote.h"
static volatile U cloudGeneration;
#include "server.h"
#include "qr.h"

#define PORT 18765
#define APP_CMD 0x8041
#define APP_ASR 0x8043
#define APP_ASR_UI 0x8044
#define APP_OUTBOX 0x8045
#define APP_OPEN_MESSAGE 0x8046
#define INVALID_SOCKET_VALUE ((UP)-1)
static H instance,home,overlay,passwordButton,nextButton,remoteButton,asrButton,displayFont;
static char cloudAddress[92];
static UP gdiToken;static int comReady,scaleDpi=96;
static char ips[24][16],address[90];static int ipCount,ipIndex;
static Socket listener=INVALID_SOCKET_VALUE;static volatile L workers;
static const Guid emptyGuid={0},dispatchGuid={0x00020400,0,0,{0xc0,0,0,0,0,0,0,0x46}};

static void expire_uploads(uint64_t tick);
static void poll_local_files(void);
static int revision=1,failedPairs;static uint64_t pairWindow;
static enum Action showing=A_HIDE;static W message[604];
static H picture,stream;static unsigned char *sound;static U imageWidth,imageHeight;
static Rect closeArea,answerArea[2];
static int timedRev,questionRev,answer;
static uint64_t expiresAt;
static char questionTitle[100],answerText[2][49];
static W answerLabel[2][17];
static char questionTask[17];
static U questionDue;
static H messageWindow;
typedef struct {char wire[1250];} BoardEvent;
typedef struct {unsigned count;BoardEvent events[32];} Outbox;
static Outbox outbox;
static int hasServer,messageBlocked;
static int save_outbox(const Outbox *box);

/* The window thread owns the outgoing queue. Retries reuse the same event ID. */
static int queue_event(const char *text,int feedback){
    if(!text[0]||outbox.count==32||(!feedback&&messageBlocked))return 0;
    unsigned char random[16];
    if(BCryptGenRandom(0,random,sizeof random,2)<0)return 0;
    char *wire=outbox.events[outbox.count++].wire;
    for(unsigned i=0;i<sizeof random;i++)sprintf(wire+2*i,"%02x",random[i]);
    sprintf(wire+32,feedback?"\n\1%.1200s":"\n%.1200s",text);
    if(!save_outbox(&outbox)){outbox.count--;return 0;}
    InvalidateRect(home,0,0);
    if(messageWindow)InvalidateRect(messageWindow,0,0);
    return 1;
}
static void open_question(const W *first,const W *second,const char *one,const char *two){
    _snwprintf(answerLabel[0],17,L"%ls",first);
    _snwprintf(answerLabel[1],17,L"%ls",second);
    sprintf(answerText[0],"%.48s",one);sprintf(answerText[1],"%.48s",two);
    questionRev=revision;answer=0;questionTask[0]=0;questionDue=0;
    int n=0;while(n<20&&message[n])n++;
    if(n&&message[n-1]>=0xd800&&message[n-1]<=0xdbff)n--;
    int bytes=WideCharToMultiByte(65001,0,message,n,questionTitle,95,0,0);
    questionTitle[bytes]=0;
}
static void report_task_answer(const char *response){
    if(!questionTask[0])return;
    char event[285];
    sprintf(event,"定时任务 %s · %s · %s（%u）",questionTask,questionTitle,response,questionDue);
    if(hasServer)queue_event(event,1);
    questionTask[0]=0;
}
static const int holds[]={0,10,30,60,180};

static const char *kind_name(void){
    switch(showing){case A_TEXT:return "text";case A_READ:return "read";case A_PHOTO:return "photo";case A_AUDIO:return "audio";default:return "idle";}
}
static int dp(int x){return (x*scaleDpi+48)/96;}
extern H FindResourceW(H,const W *,const W *);
extern H LoadResource(H,H);
extern void *LockResource(H);
extern U SizeofResource(H,H);
extern H AddFontMemResourceEx(void *,U,void *,U *);
static int boardFontLoaded;
static void load_board_fonts(void){
    for(int id=201;id<=202;id++){
        H resource=FindResourceW(instance,(const W*)(UP)id,(const W*)(UP)10);
        H loaded=resource?LoadResource(instance,resource):0;
        void *bytes=loaded?LockResource(loaded):0;
        U size=bytes?SizeofResource(instance,resource):0,count=0;
        if(size&&AddFontMemResourceEx(bytes,size,0,&count))boardFontLoaded=1;
    }
}
static H font(int px,int weight){
    return CreateFontW(-px,0,0,0,weight,0,0,0,1,0,0,5,0,boardFontLoaded?L"ClassBoard Sans":0);
}
static void solid(H dc,const Rect *r,U color){H b=CreateSolidBrush(color);FillRect(dc,r,b);DeleteObject(b);}
static void label(H dc,const W *s,Rect r,int size,int weight,U color,U style){
    H f=font(size,weight),old=SelectObject(dc,f);SetBkMode(dc,1);SetTextColor(dc,color);
    DrawTextW(dc,s,-1,&r,style|0x800);SelectObject(dc,old);DeleteObject(f);
}
static Rect rect(int l,int t,int r,int b){Rect v={l,t,r,b};return v;}
#include "appearance.h"
static void wide(const char *s,W *w,int n){if(!MultiByteToWideChar(65001,0,s,-1,w,n))w[0]=0;}
static void list_ips(void){
    char name[256];ipCount=0;
    if(gethostname(name,sizeof(name))==0){
        HostEntry *he=gethostbyname(name);
        if(he&&he->type==2&&he->len==4)for(char **ap=he->list;*ap&&ipCount<24;ap++){
            U a;memcpy(&a,*ap,4);if(!private_ip(a)||(a&255)==127)continue;
            char ip[16];sprintf(ip,"%u.%u.%u.%u",a&255,(a>>8)&255,(a>>16)&255,(a>>24)&255);
            int seen=0;for(int i=0;i<ipCount;i++)if(!strcmp(ip,ips[i]))seen=1;
            if(!seen)memcpy(ips[ipCount++],ip,strlen(ip)+1);
        }
    }
}
static void update_address(void){
    U remote=(U)mesh_state();address[0]=0;
    if(cloudGeneration&1)sprintf(address,"%s",cloudAddress);
    else if(remote)sprintf(address,"http://%u.%u.%u.%u:%d",remote&255,(remote>>8)&255,(remote>>16)&255,(remote>>24)&255,PORT);
    else if(ipCount)sprintf(address,"http://%s:%d",ips[ipIndex],PORT);
    if(address[0]){char link[108];if(cloudGeneration&1)sprintf(link,"%s/",address);else sprintf(link,"%s/#%s",address,pairPin);make_qr(link);}
    if(nextButton)ShowWindow(nextButton,!(cloudGeneration&1)&&!remote&&ipCount>1?5:0);
    if(remoteButton)SetWindowTextW(remoteButton,remote?L"关闭异地连接":L"开启异地连接");
}
static H rateBox,voiceBox;
static int speech_rate(void);
#include "speech.h"
#include "asr.h"
#include "playlist.h"
static int save_outbox(const Outbox *box){return planReady&&write_atomic("outbox.dat",box,sizeof *box);}
// 启动时恢复未确认的发件，沿用原事件编号让学校服务识别重复投递。
static void load_outbox(void){
    if(!planReady||read_file("outbox.dat",&outbox,sizeof outbox)!=1||outbox.count>32){
        outbox.count=0;return;
    }
    for(unsigned i=0;i<outbox.count;i++){
        char *wire=outbox.events[i].wire;
        wire[sizeof outbox.events[i].wire-1]=0;
        if(strlen(wire)<34||wire[32]!='\n'){outbox.count=0;return;}
    }
}
static int speech_rate(void){return ((int)plan.rateIndex-2)*2;}
static void clear_slides(void);
#include "scene.h"
#include "gesture.h"
static void release_stream(H st){if(st){Dispatch *obj=(Dispatch *)st;obj->vt->release(obj);}}
#include "gallery.h"
static void clear_countdown(void);
static void stop_media(void){
    report_task_answer("未作答");
    clear_countdown();
    gestureKind=0;exitAfter=0;zoom=ZOOM_FIT;panX=panY=dragging=0;live_close();release_playback();activeTask[0]=0;taskEnd=0;
    if(picture){release_photo_cache();GdipDisposeImage(picture);picture=0;}
    if(stream){release_stream(stream);stream=0;}
}
static void finish_notice(void);
// 退出展示涉及画面、声音和任务状态。只结束单向讲话时不能复用完整退出流程。
static void hide_message(void){
    finish_notice();
    stop_media();showing=A_HIDE;message[0]=0;revision++;
    ShowWindow(overlay,0);InvalidateRect(home,0,0);
}
extern H FindWindowW(const W *,const W *);
extern int GetWindowRect(H,Rect *);
static void pop(void){
    MonitorInfo m={0};m.size=sizeof(m);GetMonitorInfoW(MonitorFromWindow(home,2),&m);
    SetWindowPos(overlay,(H)(IP)-1,m.monitor.left,m.monitor.top,m.monitor.right-m.monitor.left,m.monitor.bottom-m.monitor.top,0x10|0x40);
    InvalidateRect(overlay,0,0);UpdateWindow(overlay);
}
#include "interrupt.h"
#include "countdown.h"
static int lesson_frame(Command *,int desktop);
static int lesson_frame_bin(Command *,const char *,int);
static int launch_call(char mode,const char *sid,Command *cmd);
static int remote_input_command(Command *c);
static int audmon_command(Command *cmd,int mask);
static void audmon_stop(void);
#include "media_upload.h"
static int handle_request(Command *c){
    if(c->cloudLease&&(c->cloudLease!=cloudGeneration||GetTickCount64()>=c->deadline)){sprintf(c->result,"expired");return 409;}
    if(c->remoteLease&&c->remoteLease!=mesh_state())return 403;
    if(c->action==A_PLAN&&c->size==7&&bytes_eq(c->data,"upload1",7)){
        sprintf(c->result,"B1|upload1");return 200;
    }
    if(c->action==A_SCENE&&c->size&&c->data[0]=='U')return media_upload(c);
    // 局部更新沿用整帧的设备租约和教室校验，末尾是教师端已显示的画面摘要。
    if(c->action==A_PLAN&&c->size==17&&bytes_eq(c->data,"hdframe",7)&&
       c->data[7]>='2'&&c->data[7]<='5'&&c->data[8]=='|'){
        if(!c->cloudLease)return 403;
        for(int i=9;i<17;i++){unsigned char ch=c->data[i];if(!((ch>='0'&&ch<='9')||(ch>='a'&&ch<='f')))return 400;}
        return lesson_frame_bin(c,(const char*)c->data+9,c->data[7]-'0');
    }
    if(c->action==A_PLAN&&c->size==7&&bytes_eq(c->data,"hdframe",7))return c->cloudLease?lesson_frame(c,2):403;
    if(c->action==A_PLAN&&c->size==8&&bytes_eq(c->data,"audmon|",7)&&c->data[7]>='0'&&c->data[7]<='3')
        return audmon_command(c,c->data[7]-'0');
    if(c->action==A_PLAN && c->size==7 && bytes_eq(c->data,"display",7))return lesson_frame(c,0);
    if(c->action==A_PLAN && c->size==7 && bytes_eq(c->data,"desktop",7))
        return c->cloudLease?lesson_frame(c,1):403;
    if(c->action==A_PLAN&&c->size==39&&bytes_eq(c->data,"call|",5)&&(c->data[5]=='A'||c->data[5]=='V')&&c->data[6]=='|'){
        if(!c->cloudLease)return 403;
        char sid[33];memcpy(sid,c->data+7,32);sid[32]=0;
        return launch_call((char)c->data[5],sid,c);
    }
    if(c->action==A_SCENE&&c->size&&c->data[0]=='M'){
        int rc=remote_input_command(c);
        if(rc==200)sprintf(c->result,"%s|%d",kind_name(),revision);
        return rc;
    }
    U repeats=plan.extra;
    if(c->action==A_READN){
        /* The first digit encodes the number of additional plays (0..9). */
        if(c->size<2||c->size>4000||c->data[0]<'0'||c->data[0]>'9'||
           (int)strlen((char*)c->data)!=c->size)return 400;
        repeats=c->data[0]-'0';c->data++;c->size--;c->action=A_READ;
    }
    if(c->action==A_PLAN&&c->size==8&&bytes_eq(c->data,"feedback",8)){
        const char *state=answer==1?answerText[0]:answer==2?answerText[1]:questionRev==revision?"等待学生选择":"已结束，未作答";
        if(questionRev)sprintf(c->result,"B1|%s · %s",questionTitle,state);
        else sprintf(c->result,"B1|暂无课堂反馈");
        return 200;
    }
    if(c->action==A_SCENE&&c->size>=5&&*c->data=='Q'){
        int duration=c->data[1]-'0',ask=c->data[2]-'0',read=c->data[3]-'0';
        if(duration<0||duration>4||(unsigned)ask>2||(unsigned)read>1)return 400;
        Command sub=*c;sub.action=read?A_READ:A_TEXT;sub.data+=4;sub.size-=4;
        char labels[2][49]={"已收到","需要讲解"};
        W wideLabels[2][17]={L"已收到",L"需要讲解"};
        if(ask==2){
            for(int i=0;i<2;i++){
                int n=0;
                while(n<sub.size&&sub.data[n]!=10){
                    if(sub.data[n]<32||sub.data[n]==127||n>=48)return 400;
                    n++;
                }
                if(!n||n>=sub.size)return 400;
                int units=MultiByteToWideChar(65001,8,(char*)sub.data,n,wideLabels[i],16);
                if(!units)return 400;
                wideLabels[i][units]=0;memcpy(labels[i],sub.data,n);labels[i][n]=0;
                sub.data+=n+1;sub.size-=n+1;
            }
            if(!strcmp(labels[0],labels[1]))return 400;
        }
        if(sub.size<1)return 400;
        if((int)strlen((char*)sub.data)!=sub.size)return 400;
        int rc=handle_request(&sub);memcpy(c->result,sub.result,sizeof c->result);
        if(rc==200){
            timedRev=revision;expiresAt=duration?GetTickCount64()+1000u*holds[duration]:0;
            if(ask)open_question(wideLabels[0],wideLabels[1],labels[0],labels[1]);
            InvalidateRect(overlay,0,0);
        }
        return rc;
    }
    if(c->action==A_PLAN&&c->size==4&&bytes_eq(c->data,"diag",4))return diagnostics(c);
    if(c->action==A_SCENE&&c->size&&*c->data=='I'){
        int rc=interrupt_read(c);if(rc==200)sprintf(c->result,"%s|%d",kind_name(),revision);return rc;
    }
    if(noticeDevice&&c->action!=A_STATUS&&c->action!=A_PLAN&&c->action!=A_ADDTASK){
        if(c->action==A_HIDE)finish_notice();else return 409;
    }
    if(c->action==A_SCENE&&c->size&&*c->data=='K'){int rc=clock_command(c);if(rc==200)sprintf(c->result,"%s|%d",kind_name(),revision);return rc;}
    if(c->action==A_PLAN||c->action==A_ADDTASK)return plan_command(c);
    if(c->action==A_SCENE){int rc= c->size&&c->data[0]=='P'?drag_scene(c):scene_command(c);if(rc==200)sprintf(c->result,"%s|%d",kind_name(),revision);return rc;}
    if(c->action==A_PAIR){
        uint64_t now=GetTickCount64();if(now-pairWindow>=60000){failedPairs=0;pairWindow=now;}
        if(failedPairs>=12)return 429;
        if(strcmp((char *)c->data,pairPin)){failedPairs++;return 403;}
        memcpy(c->result,sessionKey,33);return 200;
    }
    if(c->action==A_HIDE)hide_message();
    else if(c->action!=A_STATUS){
        if(c->revision!=revision)return 409;
        H newPic=0,newStream=0;unsigned char *newSound=0;int wavLen=0;W newText[604];U w=0,h=0;
        if(c->action==A_TEXT||c->action==A_READ){
            int n=MultiByteToWideChar(65001,8,(char *)c->data,c->size,newText,600);if(n<=0)return 400;newText[n]=0;
            int lines=1;for(int i=0;i<n;i++)if(newText[i]=='\n')lines++;
            if(lines>16)return 400;
            if(c->action==A_READ){
                newSound=render_speech(newText);if(!newSound){receipt_start(c,R_FAILED,R_NORMAL,repeats+1,0,R_VOICE_ERROR);sprintf(c->result,"voice");return 503;}
                if(c->cloudLease&&GetTickCount64()>=c->deadline){free(newSound);sprintf(c->result,"expired");return 409;}
            }
        }else if(c->action==A_PHOTO){
            newStream=SHCreateMemStream(c->data,(U)c->size);
            if(!newStream||GdipLoadImageFromStream(newStream,&newPic)||!newPic||GdipGetImageWidth(newPic,&w)||GdipGetImageHeight(newPic,&h)||!w||!h){
                if(newPic)GdipDisposeImage(newPic);
                release_stream(newStream);return 415;
            }
        }else if(c->action==A_AUDIO){
            newSound=decode_audio_wav(c->data,c->size,&wavLen);if(!newSound){receipt_start(c,R_FAILED,R_NORMAL,repeats+1,0,R_DECODE_ERROR);return 503;}
        }
        if(c->cloudLease&&GetTickCount64()>=c->deadline){
            if(newPic)GdipDisposeImage(newPic);
            release_stream(newStream);free(newSound);return plan_error(c,409,"expired");
        }
        stop_media();showing=c->action;revision++;
        if(showing==A_PHOTO){remember_image(c->data,c->size);picture=newPic;stream=newStream;imageWidth=w;imageHeight=h;}
        if(showing==A_AUDIO||showing==A_READ){
            sound=newSound;
            if(!start_playback()){receipt_start(c,R_FAILED,R_NORMAL,repeats+1,sound,R_AUDIO_ERROR);hide_message();speechProblem=L"Windows 未能播放音频。请在系统声音设置中选择白板扬声器或 HDMI 音频输出。";sprintf(c->result,"sound");return 503;}
            remaining=repeats;playbackReceipt=receipt_start(c,R_PLAYING,R_NORMAL,repeats+1,sound,R_NO_ERROR);
            if(showing==A_AUDIO)asr_start_async(newSound,wavLen,revision);
        }
        if(showing==A_TEXT||showing==A_PHOTO)receipt_start(c,R_DONE,R_NORMAL,0,0,R_NO_ERROR);
        if(showing==A_TEXT||showing==A_READ){
            int i=0;do{message[i]=newText[i];}while(newText[i++]!=0);
        }
        pop();
    }
    sprintf(c->result,"%s|%d",kind_name(),revision);return 200;
}
static int handlingCommand;
static int handle(Command *c){
    if(handlingCommand&&c->action!=A_STATUS)return 503;
    handlingCommand++;int code=handle_request(c);handlingCommand--;return code;
}
#include "tasktimer.h"
// 请求线程需要等主线程处理完命令才能释放正文并向调用方返回结果。
static int dispatch(Command *c){return (int)SendMessageW(home,APP_CMD,0,(IP)c);}
#include "cloud.h"
#include "local_files.h"
#include "startup.h"
#include "board_login.h"
static U worker(void *arg){
    Socket s=(Socket)arg;serve(s);closesocket(s);__atomic_sub_fetch(&workers,1,__ATOMIC_SEQ_CST);return 0;
}
static U server_loop(void *unused){
    (void)unused;
    for(;;){
        Address addr={0};int len=sizeof(addr);Socket s=accept(listener,&addr,&len);
        if(s==INVALID_SOCKET_VALUE)break;

        // 低延迟发送操控确认，不等待前一个 TCP 小包的 ACK。
        int noDelay=1;setsockopt(s,6,1,(char *)&noDelay,4);
        int timeout=12000;setsockopt(s,0xffff,0x1006,(char *)&timeout,4);setsockopt(s,0xffff,0x1005,(char *)&timeout,4);
        if(__atomic_add_fetch(&workers,1,__ATOMIC_SEQ_CST)>12){__atomic_sub_fetch(&workers,1,__ATOMIC_SEQ_CST);closesocket(s);continue;}
        H thread=CreateThread(0,0,worker,(void *)s,0,0);
        if(thread)CloseHandle(thread);else{__atomic_sub_fetch(&workers,1,__ATOMIC_SEQ_CST);closesocket(s);}
    }
    return 0;
}
static int start_network(void){
    unsigned char wsa[512]={0};if(WSAStartup(0x202,wsa))return 0;
    listener=socket(2,1,6);if(listener==INVALID_SOCKET_VALUE)return 0;
    int exclusive=1;setsockopt(listener,0xffff,-5,(char *)&exclusive,4);
    Address a={0};a.family=2;a.port=(unsigned short)(((PORT&255)<<8)|(PORT>>8));
    if(bind(listener,&a,sizeof(a))||listen(listener,16)){closesocket(listener);listener=INVALID_SOCKET_VALUE;return 0;}
    list_ips();update_address();
    return 1;
}
static int wrap_lines(H dc,const W *s,int width,int *starts,int *lengths){
    int n=0,at=0;
    do{
        int end=at;while(s[end]&&s[end]!='\n'&&s[end]!='\r')end++;
        if(at==end){starts[n]=at;lengths[n++]=0;}
        while(at<end&&n<601){
            int fit=0;Point extent;
            GetTextExtentExPointW(dc,s+at,end-at,width,&fit,0,&extent);
            if(fit<1)fit=1;
            if(fit<end-at){
                if(s[at+fit-1]>=0xd800&&s[at+fit-1]<=0xdbff){if(fit>1)fit--;else fit++;}
                for(int j=fit-1;j>=fit/2;j--)if(s[at+j]==' '){fit=j+1;break;}
            }
            starts[n]=at;lengths[n++]=fit;at+=fit;
        }
        if(!s[at]||n>=601)break;
        if(s[at]=='\r'&&s[at+1]=='\n')at++;
        at++;
    }while(n<601);
    return n;
}
static H message_font(int px){
    static const W *const faces[]={L"Microsoft YaHei UI",L"SimSun",L"KaiTi",L"SimHei",L"Arial"};
    return CreateFontW(-px,0,0,0,600,0,0,0,1,0,0,5,0,faces[plan.face]);
}
static void paint_message(H dc,Rect r){
    static int starts[604],lengths[604];int height=r.bottom-r.top,width=r.right-r.left;
    int isClock=countdown_active();
    int lo=4,hi=isClock?height*2/5:height/3;
    if(!isClock){if(hi>190)hi=190;if(plan.font)hi=dp((int)plan.font);}
    while(lo<hi){
        int sz=(lo+hi+1)/2;H f=message_font(sz),old=SelectObject(dc,f);
        Point line;GetTextExtentPoint32W(dc,L"国Ag",3,&line);
        int count=wrap_lines(dc,message,width,starts,lengths);
        SelectObject(dc,old);DeleteObject(f);
        if((!isClock||count==1)&&count*(line.y+sz/5)<=height)lo=sz;else hi=sz-1;
    }
    H f=message_font(lo),old=SelectObject(dc,f);Point line;GetTextExtentPoint32W(dc,L"国Ag",3,&line);
    int count=wrap_lines(dc,message,width,starts,lengths),step=line.y+lo/5,y=r.top+(height-count*step)/2;
    SetBkMode(dc,1);U rgb=plan.colorXor^0xf8faf0u;SetTextColor(dc,RGB((rgb>>16)&255,(rgb>>8)&255,rgb&255));
    for(int i=0;i<count;i++,y+=step){Point box={0,0};GetTextExtentPoint32W(dc,message+starts[i],lengths[i],&box);TextOutW(dc,r.left+(width-box.x)/2,y,message+starts[i],lengths[i]);}
    SelectObject(dc,old);DeleteObject(f);
}
#include "message_actions.h"
static Rect copyArea,linkArea;
static void draw_overlay(H dc,Rect r){
    int w=r.right,h=r.bottom,margin=w/24,top=dp(68);solid(dc,&r,UI_MEDIA);
    closeArea=rect(w-dp(122),dp(12),w-dp(15),dp(54));ui_round(dc,closeArea,dp(12),UI_MEDIA_BAR);
    label(dc,L"退出全屏",closeArea,dp(17),600,RGB(245,245,247),1|4|32);
    label(dc,L"课堂白板",rect(margin,dp(12),w/2,dp(54)),dp(17),600,UI_MEDIA_MUTED,4|32);
    if(showing==A_TEXT||showing==A_READ){
        copyArea=rect(closeArea.left-dp(112),dp(12),closeArea.left-dp(8),dp(54));
        linkArea=rect(copyArea.left-dp(112),dp(12),copyArea.left-dp(8),dp(54));
        ui_round(dc,copyArea,dp(12),UI_MEDIA_BAR);
        label(dc,L"复制文字",copyArea,dp(17),600,0xffffff,1|4|32);
        if(message_url(message,0)){
            ui_round(dc,linkArea,dp(12),UI_ACCENT);
            label(dc,L"打开链接",linkArea,dp(17),600,0xffffff,1|4|32);
        }
    }
    Rect body=rect(margin,top,w-margin,h-dp(35));
    if(questionRev==revision&&showing!=A_HIDE){
        int bottom=h-dp(22),y=bottom-dp(82);
        label(dc,answer?L"反馈已记录":L"请点击下方按钮反馈",rect(margin,y-dp(33),w-margin,y),dp(17),600,RGB(202,211,227),1|4|32);
        answerArea[0]=rect(margin,y,w/2-dp(8),bottom);answerArea[1]=rect(w/2+dp(8),y,w-margin,bottom);
        for(int i=0;i<2;i++){
            Rect a=answerArea[i];
            U color=answer&&answer!=i+1?RGB(58,63,73):i?RGB(132,62,12):UI_ACCENT;
            ui_round(dc,a,dp(24),color);
            W caption[24];_snwprintf(caption,24,answer==i+1?L"✓ %ls":L"%ls",answerLabel[i]);
            label(dc,caption,a,dp(27),700,0xffffff,1|4|32);
        }
        body.bottom=y-dp(38);
    }if(body.bottom<=top||body.right<=body.left)return;
    if(showing==A_TEXT||showing==A_READ)paint_message(dc,body);
    else if(showing==A_PHOTO&&picture){
        paint_photo(dc,body);
        smaller=rect(margin,dp(10),margin+dp(54),dp(54));fit=rect(smaller.right,dp(10),smaller.right+dp(82),dp(54));larger=rect(fit.right,dp(10),fit.right+dp(54),dp(54));
        Rect tools=rect(smaller.left,smaller.top,larger.right,larger.bottom);ui_round(dc,tools,dp(12),UI_MEDIA_BAR);
        label(dc,L"−",smaller,dp(21),600,0xffffff,1|4|32);label(dc,L"适应",fit,dp(16),600,0xffffff,1|4|32);label(dc,L"+",larger,dp(21),600,0xffffff,1|4|32);
        if(slideCount>1){
            int sw=(closeArea.left-larger.right-dp(8))/slideCount;if(sw>dp(46))sw=dp(46);
            for(int i=0;i<slideCount;i++){
                int left=larger.right+dp(4)+i*sw;slideAreas[i]=rect(left,dp(10),left+sw-1,dp(54));
                if(sw<dp(16))continue;
                W number[2]={(W)('1'+i),0};ui_round(dc,slideAreas[i],dp(9),i==currentSlide?UI_ACCENT:UI_MEDIA_BAR);
                label(dc,number,slideAreas[i],dp(16),600,0xffffff,1|4|32);
            }
        }
    }else if(showing==A_AUDIO){
        if(audioCaptionState==2&&message[0]){
            label(dc,L"课堂语音 · 同步转写",rect(margin,top,w-margin,top+dp(36)),dp(20),600,UI_MEDIA_ACCENT,1|4|32);
            Rect capBody=rect(margin,top+dp(46),w-margin,body.bottom);
            if(capBody.bottom>capBody.top)paint_message(dc,capBody);
        }else{
            label(dc,L"课堂语音",rect(0,h/2-dp(78),w,h/2+dp(15)),dp(62),650,RGB(245,245,247),1|4|32);
            label(dc,audioCaptionState==1?L"正在语音转文字…":L"点击“退出全屏”返回课件",rect(0,h/2+dp(19),w,h/2+dp(64)),dp(20),400,UI_MEDIA_MUTED,1|4|32);
        }
    }
}
#include "lessonpreview.h"
#include "remote_input.h"
#include "audio_monitor.h"
static void draw_home(H dc,Rect r){
    ui_panel(dc,r,dp(100));int pad=dp(26);
    ui_card(dc,rect(dp(14),dp(303),r.right-dp(14),dp(475)),0);
    ui_card(dc,rect(dp(14),dp(480),r.right-dp(14),dp(628)),0);
    label(dc,L"连接与通话",rect(pad,dp(306),r.right-pad,dp(327)),dp(13),650,UI_ACCENT,4|32);
    label(dc,L"课堂白板",rect(pad,dp(16),r.right-pad,dp(65)),dp(35),700,UI_INK,4|32);
#ifdef CB_VERSION
    W ver[32];wide("v" CB_VERSION,ver,32);
    label(dc,ver,rect(pad,dp(24),r.right-pad,dp(56)),dp(15),600,UI_ACCENT,2|4|32);
#endif
    if(outbox.count){
        W pending[45];_snwprintf(pending,45,L"待发送给教师：%u 条",outbox.count);
        label(dc,pending,rect(pad,dp(630),r.right-pad,dp(655)),dp(15),500,UI_ACCENT,4|32);
    }
    label(dc,(cloudGeneration&1)?(cloudStatus==1?L"服务器已连接。iPhone 请使用下方地址和老师账号登录。":cloudStatus==3?L"设备凭据失效，请重新登录白板账号。":cloudStatus==4?L"此教室已有电脑在线。请为每台电脑分配不同的教室。":L"正在连接服务器。请检查网络、HTTPS 证书和配置。"):(U)mesh_state()?L"异地连接已开启。手机连上 Tailscale，扫码或输入下方地址。":L"同一网络可直接扫码。手机在外地时，请先开启异地连接。",rect(pad,dp(65),r.right-pad,dp(97)),dp(15),400,UI_MUTED,4|32);
    if(!address[0]){label(dc,L"尚未找到局域网地址。可连接 Wi-Fi 后重启，或连接 Tailscale 后点击“开启异地连接”。",rect(pad,dp(120),r.right-pad,dp(265)),dp(20),600,UI_INK,16);return;}
    int cell=dp(4);int left=pad,top=dp(116);
    Rect card=rect(dp(14),top-dp(10),r.right-dp(14),dp(296));ui_card(dc,card,1);
    Rect white=rect(left,top,left+41*cell,top+41*cell);solid(dc,&white,RGB(255,255,255));
    H b=GetStockObject(4);
    for(int y=0;y<33;y++)for(int x=0;x<33;x++)if(qr[y][x]){Rect tile=rect(left+(x+4)*cell,top+(y+4)*cell,left+(x+5)*cell,top+(y+5)*cell);FillRect(dc,&tile,b);}
    int start=white.right+dp(21);W addr[96],pin[12];wide(address,addr,96);wide(pairPin,pin,12);
    label(dc,(cloudGeneration&1)?L"服务器教室地址":(U)mesh_state()?L"手机异地控制地址":L"手机局域网地址",rect(start,top+dp(12),r.right-pad,top+dp(42)),dp(15),500,UI_MUTED,4|32);
    label(dc,addr,rect(start,top+dp(42),r.right-dp(16),top+dp(83)),(cloudGeneration&1)?dp(15):dp(19),600,UI_INK,(cloudGeneration&1)?16:4|32);
    if(cloudGeneration&1){
        U tint=cloudStatus==1?RGB(231,247,240):RGB(231,242,253);
        Rect chip=rect(start,top+dp(100),r.right-pad,top+dp(142));
        ui_round(dc,chip,dp(19),tint);
        label(dc,cloudStatus==1?L"学校服务器已连接":L"学校服务器连接中",rect(start+dp(12),chip.top,chip.right-dp(10),chip.bottom),
              dp(15),650,cloudStatus==1?RGB(19,94,61):UI_ACCENT,4|32);
        return;
    }
    label(dc,L"配对码",rect(start,top+dp(95),r.right-pad,top+dp(125)),dp(15),500,UI_MUTED,4|32);
    label(dc,pin,rect(start,top+dp(125),r.right-pad,top+dp(169)),dp(32),700,UI_ACCENT,4|32);
}
extern H ShellExecuteW(H,const W *,const W *,const W *,const W *,int);
extern H CreateEventW(void *,int,int,const W *);
extern U GetCurrentProcessId(void);
extern U WaitForSingleObject(H,U);
extern U GetSystemDirectoryW(W *,U);
extern int GetExitCodeProcess(H,U *);
static int call_is_live(void);
static H updateExit;
#include "receiver_update.h"
#include "system_service.h"
static int launch_call(char mode,const char *sid,Command *cmd){
    if((mode!='A'&&mode!='V')||!ishexstr(sid,32))return 400;
    W dir[1024],pyw[1024],script[1024],args[128],wsid[33];
    U n=GetModuleFileNameW(0,dir,1024);
    if(!n||n>=960)return 503;
    while(n&&dir[n-1]!=92&&dir[n-1]!='/')n--;
    dir[n]=0;
    _snwprintf(pyw,1023,L"%ls.call-env\\Scripts\\pythonw.exe",dir);pyw[1023]=0;
    _snwprintf(script,1023,L"%lsClassBoardCall.py",dir);script[1023]=0;
    if(GetFileAttributesW(pyw)==(U)-1||GetFileAttributesW(script)==(U)-1){
        sprintf(cmd->result,"call-env-missing");return 503;
    }
    wide(sid,wsid,33);
    _snwprintf(args,127,L"\"ClassBoardCall.py\" --session %ls --mode %ls",wsid,mode=='V'?L"V":L"A");args[127]=0;
    UpdateShell launch={.size=sizeof(launch),.mask=0x400,.file=pyw,.parameters=args,.directory=dir};
    if(!ShellExecuteExW(&launch)){
        sprintf(cmd->result,"call-launch-failed");return 503;
    }
    sprintf(cmd->result,"B1|call-ok");
    return 200;
}
extern H OpenEventW(U,int,const W *);
extern H OpenMutexW(U,int,const W *);
enum CallVisual {CALL_OFF,CALL_STARTING,CALL_READY,CALL_LIVE,CALL_FAILED};
static H callButton;
static enum CallVisual callVisual;
static uint64_t callLaunchAt;
static H callSetup;
static int callLaunchFailed;

static int call_signalled(const W *name){
    H event=OpenEventW(0x00100000,0,name);
    if(!event)return 0;
    int ready=WaitForSingleObject(event,0)==0;CloseHandle(event);return ready;
}
static int call_is_live(void){
    return call_signalled(L"Local\\ClassBoardCallDirectLive")||call_signalled(L"Local\\ClassBoardCallStationLive");
}
static enum CallVisual call_visual(void){
    if(callSetup){
        if(WaitForSingleObject(callSetup,0)==258)return CALL_STARTING;
        U result=1;
        callLaunchFailed=!GetExitCodeProcess(callSetup,&result)||result!=0;
        CloseHandle(callSetup);callSetup=0;
        callLaunchAt=callLaunchFailed?0:GetTickCount64();
    }
    if(call_is_live())return CALL_LIVE;
    if(call_signalled(L"Local\\ClassBoardCallReady"))return CALL_READY;
    H station=OpenMutexW(0x00100000,0,L"Local\\ClassBoardCallStation");
    if(station){CloseHandle(station);return CALL_STARTING;}
    if(callLaunchAt){
        if(GetTickCount64()-callLaunchAt<180000)return CALL_STARTING;
        callLaunchAt=0;callLaunchFailed=1;
    }
    return callLaunchFailed?CALL_FAILED:CALL_OFF;
}
static void refresh_call_panel(void){
    enum CallVisual next=call_visual();
    if(next==CALL_READY||next==CALL_LIVE){callLaunchAt=0;callLaunchFailed=0;}
    if(next==callVisual)return;
    callVisual=next;
    const W *labels[]={L"启动实时通话服务",L"实时通话：正在启动…",L"实时通话：已启动",L"实时通话：通话中",L"实时通话：启动失败，点击重试"};
    SetWindowTextW(callButton,labels[next]);
    if(IsWindowVisible(home))InvalidateRect(callButton,0,0);
}
typedef struct {U type,id,item,action,state;H control,dc;Rect area;UP data;} HomeButtonDraw;
static void draw_home_button(const HomeButtonDraw *item){
    Rect r=item->area;H dc=item->dc;
    int pressed=(item->state&1)!=0,disabled=(item->state&4)!=0;
    int featured=item->id==104||item->id==112||item->id==114;
    int ready=item->id==107&&(callVisual==CALL_READY||callVisual==CALL_LIVE);
    solid(dc,&r,UI_CANVAS);
    Rect edge=rect(r.left+1,r.top+1,r.right-1,r.bottom-1);
    ui_round(dc,edge,dp(17),featured?RGB(150,193,222):RGB(186,209,225));
    Rect face=rect(edge.left+1,edge.top+1,edge.right-1,edge.bottom-1);
    U color=disabled?RGB(226,234,241):pressed?RGB(202,225,245):ready?RGB(221,244,232):
        featured?RGB(222,239,253):RGB(246,251,255);
    ui_round(dc,face,dp(16),color);
    if(!pressed){
        Rect shine=rect(face.left+dp(7),face.top+1,face.right-dp(7),face.top+2);
        solid(dc,&shine,RGB(255,255,255));
    }
    W title[96]={0};GetWindowTextW(item->control,title,96);
    Rect text=rect(r.left+dp(3),r.top+(pressed?1:0),r.right-dp(3),r.bottom);
    label(dc,title,text,dp(15),featured||ready?650:500,disabled?UI_MUTED:ready?RGB(19,94,61):featured?UI_ACCENT:UI_INK,1|4|32);
    if(item->state&16){
        extern int DrawFocusRect(H,const Rect *);
        Rect focus=rect(face.left+dp(4),face.top+dp(3),face.right-dp(4),face.bottom-dp(3));DrawFocusRect(dc,&focus);
    }
}
static void call_panel(void){
    refresh_call_panel();
    if(callVisual!=CALL_OFF&&callVisual!=CALL_FAILED)return;
    W dir[1024],cmd[1024];U n=GetModuleFileNameW(0,dir,1024);
    U systemLength=GetSystemDirectoryW(cmd,1024);
    callLaunchFailed=1;
    if(n&&n<1024&&systemLength&&systemLength<1015){
        while(n&&dir[n-1]!=92)n--;
        dir[n]=0;
        const W *exe=L"\\cmd.exe";while(*exe)cmd[systemLength++]=*exe++;cmd[systemLength]=0;
        UpdateShell launch={0};
        launch.size=sizeof(launch);launch.mask=0x40|0x400;
        launch.file=cmd;launch.parameters=L"/d /c StartCall.cmd --quiet";launch.directory=dir;
        if(ShellExecuteExW(&launch)&&launch.process){
            callSetup=launch.process;
            callLaunchFailed=0;
        }
    }
    refresh_call_panel();
}
#include "message_window.h"
#include "tray.h"
static IP window_proc(H hwnd,U msg,UP wp,IP lp){
    if(hwnd==home&&home){
        if(msg==0x113&&wp==MESSAGE_SHORTCUT_TIMER){
            if(message_shortcut())KillTimer(home,MESSAGE_SHORTCUT_TIMER);
            return 0;
        }
        if(classroomLocked){
            if(msg==TRAY_OPEN){management(RESTORE_WINDOW);return 0;}
            if(msg==TRAY_EVENT||msg==0x10||msg==0x111||msg==shellRestart||
               (msg==0x112&&((wp&0xfff0)==0xf060||(wp&0xfff0)==0xf120||(wp&0xfff0)==0xf020))||
               (msg==5&&wp==1))return 0;
        }
        if(msg==APP_OPEN_MESSAGE){
            if(!trayHidden)tray_hide();
            open_message_window();return 0;
        }
        if(shellRestart&&msg==shellRestart&&trayHidden){tray_hide();return 0;}
        if(msg==TRAY_OPEN){management(RESTORE_WINDOW);return 0;}
        /* 仅点击关闭按钮时收起到托盘；点击状态栏/任务栏图标或最小化不关闭窗口。 */
        if(msg==0x10){
            if(!trayHidden)tray_hide();
            return 0;
        }
        if(msg==TRAY_EVENT&&wp==tray.id){
            if(lp==0x202||lp==0x400||lp==0x401)management(RESTORE_WINDOW);
            else if(lp==0x205||lp==0x7b)tray_menu();
            return 0;
        }
    }
    if(hwnd==overlay&&msg==0x113&&wp==PHOTO_SETTLE_TIMER){
        KillTimer(overlay,PHOTO_SETTLE_TIMER);photoMoving=0;
        if(showing==A_PHOTO)invalidate_photo();
        return 0;
    }
    if(msg==0x2b&&hwnd==home&&lp){draw_home_button((const HomeButtonDraw*)lp);return 1;}
    if(msg==APP_CMD)return handle((Command *)lp);
    if(msg==APP_BOARD_LOGIN){finish_board_login((int)wp);return 0;}
    if(msg==APP_OUTBOX){
        if((U)wp!=cloudGeneration||!outbox.count)return 0;
        BoardEvent *event=(BoardEvent *)lp;
        if(!event->wire[0]){
            int feedbackOnly=messageBlocked||event->wire[1];
            for(unsigned i=0;i<outbox.count;i++){
                if(!feedbackOnly||outbox.events[i].wire[33]==1){*event=outbox.events[i];return 1;}
            }
            return 0;
        }
        unsigned index=0;
        while(index<outbox.count&&strncmp(event->wire,outbox.events[index].wire,32))index++;
        if(index==outbox.count)return 0;
        Outbox remaining=outbox;
        for(unsigned i=index+1;i<remaining.count;i++)remaining.events[i-1]=remaining.events[i];
        memset(&remaining.events[--remaining.count],0,sizeof remaining.events[0]);
        if(!save_outbox(&remaining))return 0;
        outbox=remaining;
        InvalidateRect(home,0,0);
        if(messageWindow)InvalidateRect(messageWindow,0,0);
        return 1;
    }
    if(msg==MSG_VOICE_RESULT){composer_voice_result((int)wp,(W *)lp);composer_update_policy();return 0;}
    if(msg==APP_ASR){
        W *txt=(W *)lp;
        if(showing==A_AUDIO&&(int)wp==revision){
            if(txt&&txt[0]){int i=0;do{message[i]=txt[i];}while(txt[i++]!=0&&i<602);message[602]=0;audioCaptionState=2;}
            else audioCaptionState=0;
            InvalidateRect(overlay,0,1);
        }
        if(txt)free(txt);
        return 0;
    }
    if(msg==APP_ASR_UI){
        if(wp==1000){
            asr_reload();
            if(asrButton)SetWindowTextW(asrButton,asr_find_model()?L"更新语音转文字模型（已就绪）":L"一键下载语音转文字模型");
            const W *tip=(const W *)lp;
            if(tip)MessageBoxW(home,tip,L"语音转文字模型",0x40);
        }else if(wp==101){
            if(asrButton)SetWindowTextW(asrButton,L"正在校验并安装语音模型…");
        }else{
            W buf[64];_snwprintf(buf,64,L"正在下载语音模型　%u%%",(U)wp);
            if(asrButton)SetWindowTextW(asrButton,buf);
        }
        return 0;
    }
    if(msg==0x113&&hwnd==home&&wp==PLAN_TIMER){
        if(loginRestartPending&&!handlingCommand&&!__atomic_load_n(&savingDownloads,__ATOMIC_ACQUIRE)){
            loginRestartPending=0;
            if(restart_after_board_login())return 0;
        }
        if(updateExit&&!handlingCommand&&WaitForSingleObject(updateExit,0)==0){
            if(!automaticUpdate||update_idle()){DestroyWindow(home);return 0;}
            ResetEvent(updateExit);lastUpdateCheck=0;
            if(planReady)write_atomic("update-check.dat",&lastUpdateCheck,sizeof lastUpdateCheck);
        }
        if(!handlingCommand&&timedRev==revision&&expiresAt&&GetTickCount64()>=expiresAt){expiresAt=0;hide_message();}
        if(!handlingCommand)task_tick();
        refresh_call_panel();
        check_daily_update();
        return 0;
    }
    if(msg==CLOUD_COMPOSER_VISIBLE)
        return (U)wp==cloudGeneration&&messageWindow&&IsWindowVisible(messageWindow);
    if(msg==CLOUD_RELEASE_HASH){
        if((U)wp==cloudGeneration&&lp)on_pushed_release((const char *)lp);
        return 0;
    }
    if(msg==CLOUD_CHAT_PAGE){
        if((U)wp==cloudGeneration){
            if(replyFeedGeneration!=cloudGeneration){strcpy(chatPage,"P");chatNext[0]=chatHead[0]=0;}
            strcpy((char *)lp,chatPage);
        }
        return 0;
    }
    if(msg==CLOUD_TEACHER_REPLIES){
        ChatFeed *feed=(ChatFeed *)lp;
        if((U)wp!=cloudGeneration||!messageWindow)return 0;
        if(feed&&feed->page[0]){
            if(strcmp(feed->page,chatPage))return 0;
            const char *end=strchr(feed->rows,'\n');
            if(!end||end-feed->rows>=40)return 0;
            memcpy(chatHead,feed->rows,end-feed->rows);chatHead[end-feed->rows]=0;
            feed->rows=end+1;chatNext[0]=0;
            /* The oldest row is first. Use its complete time/direction/id key. */
            const char *row=feed->rows,*a=strchr(row,'\t'),*b=a?strchr(a+1,'\t'):0,*d=b?strchr(b+1,'\t'):0;
            if(a==row+1&&b&&d&&b-a<=20&&d-b<=20){
                char *dst=chatNext;*dst++='P';
                memcpy(dst,b+1,d-b-1);dst+=d-b-1;
                *dst++=':';*dst++=*row;*dst++=':';
                memcpy(dst,a+1,b-a-1);dst[b-a-1]=0;
            }
        }else chatNext[0]=chatHead[0]=0;
        composer_show_replies(feed?feed->rows:0,feed?feed->legacy:0);
        if(chatCount<24)chatNext[0]=0;
        return 0;
    }
    if(msg==CLOUD_CHAT_CLEAR){
        char *cursor=(char *)lp;
        if(!cursor||(U)wp!=cloudGeneration||clearGeneration!=cloudGeneration||!*pendingClear)return 0;
        if(!*cursor){strcpy(cursor,pendingClear);return 1;}
        pendingClear[0]=0;
        if(*cursor=='Y'){
            composer_show_replies("",0);
            composer_status(L"已清空白板对话。",0);
        }else composer_status(L"清空失败，请检查连接或更新服务器。",1);
        return 0;
    }
    if(msg==CLOUD_CHAT_READ){
        if((U)wp==cloudGeneration&&lp)composer_receipts((ChatReceipts *)lp);
        return 0;
    }
    if(msg==CLOUD_MESSAGE_POLICY){
        if((U)wp==cloudGeneration&&messageBlocked!=(int)lp){
            messageBlocked=(int)lp;
            if(planReady)write_atomic("message-policy.dat",&messageBlocked,sizeof messageBlocked);
            composer_update_policy();
        }
        return 0;
    }
    if(msg==CLOUD_UPDATE){
        if((U)wp==cloudGeneration){
            cloudStatus=(int)lp;
            InvalidateRect(home,0,0);
            if(messageWindow)InvalidateRect(messageWindow,0,0);
        }
        return 0;
    }
    if(msg==15){
        Paint ps;H dc=BeginPaint(hwnd,&ps);Rect r;GetClientRect(hwnd,&r);
        if(hwnd==overlay){
            Rect body=photo_body(r);
            if(showing==A_PHOTO&&picture&&ps.area.left>=body.left&&ps.area.top>=body.top&&
               ps.area.right<=body.right&&ps.area.bottom<=body.bottom)paint_photo(dc,body);
            else draw_overlay(dc,r);
        }else draw_home(dc,r);
        EndPaint(hwnd,&ps);return 0;
    }
    if(msg==20)return 1;
    if(msg==0x111&&hwnd==home){
        if((wp&65535)==113){
            int ok=message_shortcut();
            MessageBoxW(home,ok?L"已确认当前账户桌面上有「课堂白板 - 发给教师」快捷方式。":L"无法写入当前账户的桌面。请检查桌面文件夹是否可访问、是否允许创建文件。",
                        L"桌面消息图标",ok?0x40:0x30);
            return 0;
        }
        if((wp&65535)==112){open_message_window();return 0;}
        if((wp&65535)==109&&(wp>>16)==1){
            IP index=SendMessageW(voiceBox,0x147,0,0);
            if(index>=0&&index<=voiceCount){
                if(!store_voice((int)index-1)){SendMessageW(voiceBox,0x14e,chosenVoice+1,0);MessageBoxW(home,L"无法保存音色，请检查白板本地存储。",L"中文播报音色",0x30);}
            }
            return 0;
        }
        if((wp&65535)==108&&(wp>>16)==1){
            IP index=SendMessageW(rateBox,0x147,0,0);
            if(index>=0&&index<5){
                candidate=plan;candidate.rateIndex=(U)index;
                if(!planReady||!commit_plan()){
                    SendMessageW(rateBox,0x14e,plan.rateIndex,0);
                    MessageBoxW(home,L"无法保存朗读速度，请检查白板本地存储。",L"朗读速度",0x30);
                }
            }
            return 0;
        }

        if((wp&65535)==111){start_asr_download();return 0;}
        if((wp&65535)==110){check_release();return 0;}
        if((wp&65535)==107){call_panel();return 0;}
        if((wp&65535)==106){
            unsigned char *sample=render_speech(L"同学们好，这是白板中文朗读测试。");
            if(!sample){MessageBoxW(home,speechProblem,L"朗读测试",0x30);return 0;}
            if(showing!=A_HIDE)hide_message();else stop_media();
            sound=sample;
            if(!start_playback()){
                stop_media();MessageBoxW(home,L"播放失败。请在 Windows 声音设置中选择教室的扬声器。",L"朗读测试",0x30);
            }
            return 0;
        }
        if((wp&65535)==105){toggle_startup();return 0;}
        if((wp&65535)==114){open_board_login();return 0;}
        if((wp&65535)==104){
            CloudClient existing={0};
            if(cloudStatus==3||(!(cloudGeneration&1)&&!config(&existing)))open_board_login();
            else toggle_cloud();
            wipe_login(&existing,sizeof existing);return 0;
        }
        if((wp&65535)==101){management(SET_PASSWORD);return 0;}
        if((wp&65535)==103){
            U ip=0;
            if(!(U)mesh_state()){
                ip=find_mesh();
                if(!ip){
                    MessageBoxW(home,L"请先让白板电脑和手机加入同一个获准使用的 Tailscale 网络。电脑显示已连接后，再点击“开启异地连接”。",L"异地连接",0x40);
                    return 0;
                }
            }
            set_mesh(ip);update_address();InvalidateRect(home,0,0);
        }
        if((wp&65535)==102&&ipCount){ipIndex=(ipIndex+1)%ipCount;update_address();InvalidateRect(home,0,0);}
        return 0;
    }
    if(hwnd==overlay&&(showing==A_TEXT||showing==A_READ)&&msg==0x202){
        int x=(short)lp,y=(short)(lp>>16);
        if(y>=copyArea.top&&y<copyArea.bottom){
            if(x>=copyArea.left&&x<copyArea.right){copy_message(hwnd,message);return 0;}
            if(x>=linkArea.left&&x<linkArea.right){open_message_url(hwnd,message);return 0;}
        }
    }
    if(hwnd==overlay&&questionRev==revision&&msg==0x202){
        int x=(short)(lp&65535),y=(short)((lp>>16)&65535);
        for(int i=0;i<2;i++){
            Rect a=answerArea[i];
            if(x>=a.left&&x<a.right&&y>=a.top&&y<a.bottom){
                dragging=0;
                if(!answer){answer=i+1;report_task_answer(answerText[i]);InvalidateRect(overlay,0,0);}
                return 0;
            }
        }
    }
    if(hwnd==overlay&&showing==A_PHOTO&&msg==0x119&&picture_gesture(hwnd,(H)lp))return 0;
    if(hwnd==overlay&&showing==A_PHOTO){
        if(gestureKind&&(msg==0x200||msg==0x201||msg==0x202))return 0;
        int x=(short)(lp&65535),y=(short)((lp>>16)&65535);
        if(msg==0x201&&y>=dp(68)){dragging=1;dragX=x;dragY=y;return 0;}
        if(msg==0x200&&dragging){
            if(!(wp&1)){dragging=0;return 0;}
            panX+=x-dragX;panY+=y-dragY;dragX=x;dragY=y;photo_motion();return 0;
        }
        if(msg==0x202&&dragging){dragging=0;return 0;}
    }
    if(hwnd==overlay&&showing==A_PHOTO&&msg==0x20a){set_zoom((short)(wp>>16)>0?25:-25);return 0;}
    if(hwnd==overlay&&(msg==0x202||msg==0x100)){
        int x=(short)(lp&65535),y=(short)((lp>>16)&65535);
        if(msg==0x202&&showing==A_PHOTO&&slideCount>1){
            for(int i=0;i<slideCount;i++){Rect a=slideAreas[i];if(a.right-a.left>=dp(16)-1&&x>=a.left&&x<a.right&&y>=a.top&&y<a.bottom){choose_slide(i);return 0;}}
        }
        if(msg==0x202&&showing==A_PHOTO&&y>=fit.top&&y<fit.bottom&&x>=smaller.left&&x<larger.right){set_zoom(x<smaller.right?-25:x<fit.right?0:25);return 0;}
        if((msg==0x100&&wp==27)||(msg==0x202&&x>=closeArea.left&&x<closeArea.right&&y>=closeArea.top&&y<closeArea.bottom)){hide_message();return 0;}
    }
    if(hwnd==overlay&&msg==0x21)return 3; /* MA_NOACTIVATE: keep the lesson window in focus. */
    if(msg==0x10){if(hwnd==overlay)hide_message();else DestroyWindow(hwnd);return 0;}
    if(msg==2&&hwnd==home){if(messageWindow)DestroyWindow(messageWindow);if(trayHidden)Shell_NotifyIconW(2,&tray);PostQuitMessage(0);return 0;}
    return DefWindowProcW(hwnd,msg,wp,lp);
}
static int unattendedStartup;
static void activate_running_receiver(enum LaunchMode mode){
    if(mode==LAUNCH_LOGIN||mode==LAUNCH_RECONNECT)return;
    H existing=0;
    for(int attempt=0;!existing&&attempt<40;attempt++){
        existing=FindWindowW(L"ClassBoardLocalWindowV1",L"课堂白板 · 电脑接收端");
        if(!existing)Sleep(50);
    }
    if(!existing){if(mode==LAUNCH_MESSAGE)MessageBoxW(0,L"接收端正在启动，请稍后重试。",L"发给教师",0x30);return;}
    U process=0;GetWindowThreadProcessId(existing,&process);
    if(process)AllowSetForegroundWindow(process);
    PostMessageW(existing,mode==LAUNCH_MESSAGE?APP_OPEN_MESSAGE:TRAY_OPEN,0,0);
}
static void fail(const W *s){if(!unattendedStartup)MessageBoxW(0,s,L"课堂白板",0x10);ExitProcess(1);}
void entry(void){
    system_service_mode();
    update_mode();
    enum LaunchMode mode=launch_mode();
    unattendedStartup=mode==LAUNCH_LOGIN||mode==LAUNCH_RECONNECT;
    H singleton=CreateMutexW(0,0,L"Local\\ClassBoardReceiverDesktopV1");
    if(!singleton)fail(L"无法创建白板接收端。");
    U exists=GetLastError();
    for(int attempt=0;exists==183&&mode==LAUNCH_RECONNECT&&attempt<120;attempt++){
        CloseHandle(singleton);Sleep(250);
        singleton=CreateMutexW(0,0,L"Local\\ClassBoardReceiverDesktopV1");
        if(!singleton)fail(L"无法重新启动白板。");
        exists=GetLastError();
    }
    if(exists==183){
        activate_running_receiver(mode);
        CloseHandle(singleton);ExitProcess(0);
    }
    unsigned char secret[20];static const char hex[]="0123456789abcdef";
    if(BCryptGenRandom(0,secret,sizeof(secret),2)<0)fail(L"无法生成本次配对码，请重启软件。");
    for(int i=0;i<16;i++){sessionKey[i*2]=hex[secret[i]>>4];sessionKey[i*2+1]=hex[secret[i]&15];}
    sprintf(pairPin,"%08u",le32(secret+16)%100000000);
    SetProcessDPIAware();H dc=GetDC(0);if(dc){scaleDpi=GetDeviceCaps(dc,88);ReleaseDC(0,dc);}if(scaleDpi<72||scaleDpi>384)scaleDpi=96;
    GdiInit init={1,0,0,0};if(GdiplusStartup(&gdiToken,&init,0))fail(L"电脑图形组件未能启动。");
    comReady=CoInitializeEx(0,2)>=0;instance=GetModuleHandleW(0);load_board_fonts();
    WClass cls={0};cls.size=sizeof(cls);cls.proc=window_proc;cls.instance=instance;cls.cursor=LoadCursorW(0,(W *)(UP)32512);cls.icon=LoadIconW(instance,(W *)(UP)1);cls.name=L"ClassBoardLocalWindowV1";
    if(!RegisterClassExW(&cls))fail(L"无法创建接收窗口。");
    int desktopLinkReady=message_shortcut();
    int lanReady=start_network();
    CloudClient configured={0};int hasCloud=config(&configured);hasServer=hasCloud;
    if(!lanReady&&!hasCloud&&(mode==LAUNCH_LOGIN||mode==LAUNCH_MESSAGE))
        fail(L"本地接收端无法启动。请检查端口 18765，或打开白板接收端登录学校账号。");
    home=CreateWindowExW(0,cls.name,L"课堂白板 · 电脑接收端",0x00ca0000,0x80000000,0x80000000,dp(650),dp(716),0,0,instance,0);
    overlay=CreateWindowExW(0x08000088,cls.name,L"课堂白板 · 消息",0x80000000,0,0,1,1,0,0,instance,0);
    if(!home||!overlay)fail(L"无法创建白板窗口。");
    tray_init(cls.icon);
    enable_photo_gestures(overlay);
    plan_open(hasCloud?configured.host:"",hasCloud?configured.room:"");
    if(hasCloud){
        load_outbox();
        if(planReady&&read_file("message-policy.dat",&messageBlocked,sizeof messageBlocked)!=1)messageBlocked=0;
        messageBlocked=messageBlocked==1;
    }
    if(planReady)read_file("update-check.dat",&lastUpdateCheck,sizeof lastUpdateCheck);
    if(!SetTimer(home,PLAN_TIMER,250,0))planReady=0;
    displayFont=font(dp(17),500);
    passwordButton=CreateWindowExW(0,L"BUTTON",L"设置教师管理密码",0x5001000b,dp(25),dp(330),dp(210),dp(45),home,(H)(UP)101,instance,0);
    nextButton=CreateWindowExW(0,L"BUTTON",L"切换网络地址",0x4001000b,dp(419),dp(330),dp(185),dp(45),home,(H)(UP)102,instance,0);
    remoteButton=CreateWindowExW(0,L"BUTTON",L"开启异地连接",0x5001000b,dp(249),dp(330),dp(156),dp(45),home,(H)(UP)103,instance,0);
    cloudButton=CreateWindowExW(0,L"BUTTON",L"连接我的服务器",0x5001000b,dp(25),dp(384),dp(210),dp(40),home,(H)(UP)104,instance,0);
    startupButton=CreateWindowExW(0,L"BUTTON",L"启用开机自启",0x5001000b,dp(249),dp(384),dp(156),dp(40),home,(H)(UP)105,instance,0);
    H speechButton=CreateWindowExW(0,L"BUTTON",L"测试中文朗读",0x5001000b,dp(419),dp(384),dp(185),dp(40),home,(H)(UP)106,instance,0);
    H updater=CreateWindowExW(0,L"BUTTON",L"检查并安装更新",0x5001000b,dp(419),dp(435),dp(185),dp(40),home,(H)(UP)110,instance,0);
    SendMessageW(updater,0x30,(UP)displayFont,1);
    callButton=CreateWindowExW(0,L"BUTTON",L"启动实时通话服务",0x5001000b,dp(25),dp(435),dp(210),dp(40),home,(H)(UP)107,instance,0);
    /* 下拉框启用 WS_VSCROLL (0x00200000)，确保音色条目较多时显示滚动条并支持鼠标滚轮滑动。 */
    rateBox=CreateWindowExW(0,L"COMBOBOX",L"",0x50210003,dp(249),dp(438),dp(200),dp(190),home,(H)(UP)108,instance,0);
    const W *rates[]={L"朗读速度 · 很慢",L"朗读速度 · 较慢",L"朗读速度 · 标准",L"朗读速度 · 较快",L"朗读速度 · 很快"};
    SendMessageW(rateBox,0x30,(UP)displayFont,1);
    for(U i=0;i<5;i++)SendMessageW(rateBox,0x143,0,(IP)rates[i]);
    SendMessageW(rateBox,0x14e,plan.rateIndex,0);
    H voiceLabel=CreateWindowExW(0,L"STATIC",L"中文播报音色",0x50000000,dp(25),dp(492),dp(135),dp(36),home,0,instance,0);
    SendMessageW(voiceLabel,0x30,(UP)displayFont,1);
    voiceBox=CreateWindowExW(0,L"COMBOBOX",L"",0x50210003,dp(160),dp(485),dp(444),dp(280),home,(H)(UP)109,instance,0);
    SendMessageW(voiceBox,0x30,(UP)displayFont,1);
    SendMessageW(voiceBox,0x143,0,(IP)L"自动选择");
    load_voice_choices();
    W savedVoice[512]={0};
    if(!planReady||read_file("voice.dat",savedVoice,sizeof savedVoice)!=1)savedVoice[0]=0;
    savedVoice[511]=0;
    for(int i=0;i<voiceCount;i++){
        SendMessageW(voiceBox,0x143,0,(IP)chineseVoices[i].title);
        if(savedVoice[0]&&!lstrcmpiW(savedVoice,chineseVoices[i].id))chosenVoice=i;
    }
    SendMessageW(voiceBox,0x14e,chosenVoice+1,0);
    H composeButton=CreateWindowExW(0,L"BUTTON",L"发给教师…",0x5001000b,dp(25),dp(588),dp(210),dp(38),home,(H)(UP)112,instance,0);
    SendMessageW(composeButton,0x30,(UP)displayFont,1);
    H repairShortcut=CreateWindowExW(0,L"BUTTON",L"创建桌面消息图标",0x5001000b,dp(249),dp(588),dp(240),dp(38),home,(H)(UP)113,instance,0);
    SendMessageW(repairShortcut,0x30,(UP)displayFont,1);
    H accountButton=CreateWindowExW(0,L"BUTTON",L"白板账号登录",0x5001000b,dp(380),dp(640),dp(224),dp(36),home,(H)(UP)114,instance,0);
    SendMessageW(accountButton,0x30,(UP)displayFont,1);
    if(!desktopLinkReady)SetTimer(home,MESSAGE_SHORTCUT_TIMER,60000,0);
    asrButton=CreateWindowExW(0,L"BUTTON",asr_find_model()?L"更新语音转文字模型（已就绪）":L"一键下载语音转文字模型",0x5001000b,dp(25),dp(536),dp(579),dp(40),home,(H)(UP)111,instance,0);
    SendMessageW(asrButton,0x30,(UP)displayFont,1);
    SendMessageW(callButton,0x30,(UP)displayFont,1);refresh_call_panel();
    SendMessageW(speechButton,0x30,(UP)displayFont,1);
    SendMessageW(startupButton,0x30,(UP)displayFont,1);set_startup_caption();
    SendMessageW(cloudButton,0x30,(UP)displayFont,1);
    SendMessageW(remoteButton,0x30,(UP)displayFont,1);
    SendMessageW(passwordButton,0x30,(UP)displayFont,1);SendMessageW(nextButton,0x30,(UP)displayFont,1);update_address();
    if(lanReady){H thread=CreateThread(0,0,server_loop,0,0,0);if(!thread)fail(L"无法开始接收，请重启软件。");CloseHandle(thread);}
    load_management();
    if(hasCloud&&(mode!=LAUNCH_HOME||!lanReady||classroomLocked))toggle_cloud();
    if(classroomLocked){trayHidden=1;}
    else tray_hide();
    UpdateWindow(home);
    if(mode==LAUNCH_MESSAGE)open_message_window();
    else if(mode==LAUNCH_HOME)management(RESTORE_WINDOW);
    /* 白板账号登录完成后重启重连，在未隐藏锁定托盘时直接弹出主程序窗口。 */
    else if(mode==LAUNCH_RECONNECT&&!classroomLocked)tray_restore();
    // 排队一条空消息，不依赖网络在线或用户输入。首次实际取到消息后才向更新器报告就绪。
    int announced=0;PostMessageW(home,0,0,0);
    Msg msg;while(GetMessageW(&msg,0,0,0)>0){
        if(!announced){announce_receiver_ready();announced=1;}
        if(login_keyboard(&msg)||composer_keyboard(&msg))continue;
        TranslateMessage(&msg);DispatchMessageW(&msg);
    }
    closesocket(listener);stop_media();audmon_stop();
    if(callSetup)CloseHandle(callSetup);
    for(int i=0;i<voiceCount;i++)release_object(chineseVoices[i].token);
    composer_finish_voice(0);
    if(asrThread){WaitForSingleObject(asrThread,(U)-1);CloseHandle(asrThread);}
    unload_asr();
    unload_pack();
    if(comReady)CoUninitialize();
    GdiplusShutdown(gdiToken);DeleteObject(displayFont);WSACleanup();ExitProcess(0);
}
