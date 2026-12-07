/* Authenticated remote desktop mouse & keyboard input with visible local stop control. */
typedef struct {
    U type;
    U pad;
    union {
        struct {
            L dx, dy;
            U mouseData;
            U flags;
            U time;
            U pad2;
            UP extraInfo;
        } mi;
        struct {
            unsigned short vk;
            unsigned short scan;
            U flags;
            U time;
            U pad2;
            UP extraInfo;
        } ki;
    } u;
} WinInput;
_Static_assert(sizeof(WinInput)==40,"x64 INPUT must be 40 bytes");

extern U SendInput(U,WinInput *,int);

static H remoteBar,remoteControlButton;
static int remoteBlocked,remoteBarShown;
static uint64_t remoteActiveUntil;
static Rect remoteBarRect;

static void update_remote_button(void){
    if(remoteControlButton)
        SetWindowTextW(remoteControlButton,remoteBlocked?L"远程桌面操控：已停止（点此恢复）":L"远程桌面操控：允许（点此停止）");
}
static void hide_remote_bar(void){
    if(remoteBarShown&&remoteBar){ShowWindow(remoteBar,0);remoteBarShown=0;}
    remoteActiveUntil=0;
}
static void show_remote_bar(void){
    if(!remoteBar)return;
    int sw=GetSystemMetrics(0);
    int w=dp(248),h=dp(36),x=sw>w+dp(14)?sw-w-dp(14):0,y=dp(10);
    remoteBarRect=rect(x,y,x+w,y+h);
    SetWindowPos(remoteBar,(H)(IP)-1,x,y,w,h,0x10|0x40);
    InvalidateRect(remoteBar,0,0);
    remoteBarShown=1;
    remoteActiveUntil=GetTickCount64()+45000u;
}
static void stop_remote_control(void){
    remoteBlocked=1;
    hide_remote_bar();
    update_remote_button();
}
static void toggle_remote_control(void){
    remoteBlocked=!remoteBlocked;
    if(remoteBlocked)hide_remote_bar();
    update_remote_button();
}
static void remote_input_tick(void){
    if(remoteBarShown&&remoteActiveUntil&&GetTickCount64()>=remoteActiveUntil)hide_remote_bar();
}
static void draw_remote_bar(H dc,Rect r){
    solid(dc,&r,RGB(255,59,48));
    label(dc,L"远程桌面操控中 · 点击停止",r,dp(15),600,RGB(255,255,255),1|4|32);
}
static int remote_bar_hit(U ax,U ay){
    if(!remoteBarShown)return 0;
    int sw=GetSystemMetrics(0),sh=GetSystemMetrics(1);
    if(sw<1||sh<1)return 0;
    int px=(int)((uint64_t)ax*(uint64_t)sw/65535u),py=(int)((uint64_t)ay*(uint64_t)sh/65535u);
    return px>=remoteBarRect.left&&px<remoteBarRect.right&&py>=remoteBarRect.top&&py<remoteBarRect.bottom;
}
static WinInput mouse_evt(U ax,U ay,U flags,U data){
    WinInput in;memset(&in,0,sizeof in);
    in.type=0;in.u.mi.dx=(L)ax;in.u.mi.dy=(L)ay;in.u.mi.mouseData=data;in.u.mi.flags=flags;
    return in;
}
static WinInput key_evt(unsigned short vk,unsigned short scan,U flags){
    WinInput in;memset(&in,0,sizeof in);
    in.type=1;in.u.ki.vk=vk;in.u.ki.scan=scan;in.u.ki.flags=flags;
    return in;
}
static int safe_vk(unsigned char vk,unsigned char mods){
    if((mods&3)==3)return 0; /* Never allow Ctrl+Alt combinations. */
    if(vk>=0x20&&vk<=0x28)return 1; /* Space, PgUp, PgDn, End, Home, Arrows */
    if(vk==0x08||vk==0x09||vk==0x0d||vk==0x1b||vk==0x2e)return 1; /* Backspace, Tab, Enter, Esc, Delete */
    if(vk==0x74||vk==0x7a)return 1; /* F5 (PPT slideshow), F11 (fullscreen) */
    if((vk>='0'&&vk<='9')||(vk>='A'&&vk<='Z'))return 1;
    return 0;
}
static unsigned short read_u16le(const unsigned char *p){return (unsigned short)(p[0]|((unsigned short)p[1]<<8));}
static int remote_input_command(Command *c){
    if(!c->cloudLease)return 403;
    if(remoteBlocked){sprintf(c->result,"remote-stopped");return 403;}
    const unsigned char *p=c->data;int n=c->size;
    if(n<2||p[0]!='M')return 400;
    unsigned char op=p[1];
    if(op=='L'||op=='D'||op=='R'){
        if(n!=6)return 400;
        U x=read_u16le(p+2),y=read_u16le(p+4);
        if(remote_bar_hit(x,y))return 200;
        show_remote_bar();
        U down=op=='R'?0x0008u:0x0002u,up=op=='R'?0x0010u:0x0004u;
        WinInput seq[5];U cnt=0;
        seq[cnt++]=mouse_evt(x,y,0x8000u|0x0001u,0);
        seq[cnt++]=mouse_evt(x,y,0x8000u|down,0);
        seq[cnt++]=mouse_evt(x,y,0x8000u|up,0);
        if(op=='D'){
            seq[cnt++]=mouse_evt(x,y,0x8000u|down,0);
            seq[cnt++]=mouse_evt(x,y,0x8000u|up,0);
        }
        SendInput(cnt,seq,sizeof(WinInput));
        return 200;
    }
    if(op=='G'){
        if(n!=10)return 400;
        U x1=read_u16le(p+2),y1=read_u16le(p+4),x2=read_u16le(p+6),y2=read_u16le(p+8);
        if(remote_bar_hit(x1,y1)||remote_bar_hit(x2,y2))return 200;
        show_remote_bar();
        WinInput start[2]={mouse_evt(x1,y1,0x8000u|0x0001u,0),mouse_evt(x1,y1,0x8000u|0x0002u,0)};
        SendInput(2,start,sizeof(WinInput));
        for(int step=1;step<=8;step++){
            Sleep(6);
            U mx=(U)((int)x1+((int)x2-(int)x1)*step/8);
            U my=(U)((int)y1+((int)y2-(int)y1)*step/8);
            WinInput mv=mouse_evt(mx,my,0x8000u|0x0001u,0);
            SendInput(1,&mv,sizeof(WinInput));
        }
        WinInput end=mouse_evt(x2,y2,0x8000u|0x0004u,0);
        SendInput(1,&end,sizeof(WinInput));
        return 200;
    }
    if(op=='W'){
        if(n!=8)return 400;
        U x=read_u16le(p+2),y=read_u16le(p+4);
        int delta=(int)(int16_t)read_u16le(p+6);
        if(delta<-1200)delta=-1200;if(delta>1200)delta=1200;
        if(!delta)return 200;
        show_remote_bar();
        WinInput seq[2]={mouse_evt(x,y,0x8000u|0x0001u,0),mouse_evt(0,0,0x0800u,(U)delta)};
        SendInput(2,seq,sizeof(WinInput));
        return 200;
    }
    if(op=='K'){
        if(n!=4)return 400;
        unsigned char vk=p[2],mods=p[3];
        if((mods&~7u)||!safe_vk(vk,mods))return 400;
        show_remote_bar();
        WinInput seq[8];U cnt=0;
        if(mods&1)seq[cnt++]=key_evt(0x11,0,0);
        if(mods&2)seq[cnt++]=key_evt(0x12,0,0);
        if(mods&4)seq[cnt++]=key_evt(0x10,0,0);
        seq[cnt++]=key_evt(vk,0,0);
        seq[cnt++]=key_evt(vk,0,2);
        if(mods&4)seq[cnt++]=key_evt(0x10,0,2);
        if(mods&2)seq[cnt++]=key_evt(0x12,0,2);
        if(mods&1)seq[cnt++]=key_evt(0x11,0,2);
        SendInput(cnt,seq,sizeof(WinInput));
        return 200;
    }
    if(op=='T'){
        if(n<3||n>402)return 400;
        for(int i=2;i<n;i++)if(p[i]<32&&p[i]!=10)return 400;
        W wbuf[401];
        int wlen=MultiByteToWideChar(65001,8,(const char *)p+2,n-2,wbuf,400);
        if(wlen<=0)return 400;
        show_remote_bar();
        for(int i=0;i<wlen;i++){
            WinInput pair[2];
            if(wbuf[i]==10){
                pair[0]=key_evt(0x0d,0,0);pair[1]=key_evt(0x0d,0,2);
            }else{
                pair[0]=key_evt(0,wbuf[i],4);pair[1]=key_evt(0,wbuf[i],6);
            }
            SendInput(2,pair,sizeof(WinInput));
        }
        return 200;
    }
    return 400;
}
