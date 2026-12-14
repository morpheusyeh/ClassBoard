// 教师端传递归一化画面坐标。接收端按实际桌面范围换算，不能套用手机或预览窗口的尺寸。
/* Authenticated remote desktop mouse & keyboard input controlled by authorized classroom controllers. */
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
extern int SetCursorPos(int,int);
extern int GetCursorPos(Point *);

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
static int input_result(Command *c,U accepted,U expected){
    if(accepted==expected)return 200;
    memcpy(c->result,"input-blocked",14);
    return 503;
}
/* 先用 SetCursorPos 唤醒触摸屏隐藏光标并定位像素，再发绝对移动事件并核对光标落点，
   防止 UIPI 权限隔离或安全软件静默吞掉输入时仍误报 200 确认。 */
static int move_cursor_to(Command *c,U x,U y){
    int w=GetSystemMetrics(0),h=GetSystemMetrics(1);
    int px=w>1?(int)((uint64_t)x*(U)(w-1)/65535u):0;
    int py=h>1?(int)((uint64_t)y*(U)(h-1)/65535u):0;
    int moved=SetCursorPos(px,py);
    WinInput mv=mouse_evt(x,y,0x8000u|0x0001u,0);
    if(SendInput(1,&mv,sizeof(WinInput))!=1)return input_result(c,0,1);
    Sleep(12);
    Point cur={0};
    if(!moved&&(!GetCursorPos(&cur)||cur.x<px-32||cur.x>px+32||cur.y<py-32||cur.y>py+32)){
        memcpy(c->result,"input-blocked",14);
        return 503;
    }
    return 200;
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
static int system_pipe_input(const unsigned char *,int);
static int remote_input_local(Command *c){
    if(!c->cloudLease)return 403;
    const unsigned char *p=c->data;int n=c->size;
    if(n<2||p[0]!='M')return 400;
    unsigned char op=p[1];
    if(op=='L'||op=='D'||op=='R'){
        if(n!=6)return 400;
        U x=read_u16le(p+2),y=read_u16le(p+4);
        int rc=move_cursor_to(c,x,y);
        if(rc!=200)return rc;
        /* 分步发送按下与抬起并保留短间隔，避免 0ms 批量点击被桌面、触摸驱动或双击判定忽略。 */
        U down=0x8000u|0x0001u|(op=='R'?0x0008u:0x0002u);
        U up=0x8000u|0x0001u|(op=='R'?0x0010u:0x0004u);
        int clicks=op=='D'?2:1;
        for(int k=0;k<clicks;k++){
            if(k>0)Sleep(45);
            WinInput dn=mouse_evt(x,y,down,0),uu=mouse_evt(x,y,up,0);
            if(SendInput(1,&dn,sizeof(WinInput))!=1)return input_result(c,0,1);
            Sleep(24);
            if(SendInput(1,&uu,sizeof(WinInput))!=1)return input_result(c,0,1);
        }
        return 200;
    }
    if(op=='G'){
        if(n!=10)return 400;
        U x1=read_u16le(p+2),y1=read_u16le(p+4),x2=read_u16le(p+6),y2=read_u16le(p+8);
        int rc=move_cursor_to(c,x1,y1);
        if(rc!=200)return rc;
        WinInput dn=mouse_evt(x1,y1,0x8000u|0x0001u|0x0002u,0);
        if(SendInput(1,&dn,sizeof(WinInput))!=1)return input_result(c,0,1);
        U accepted=0;
        for(int step=1;step<=8;step++){
            Sleep(8);
            U mx=(U)((int)x1+((int)x2-(int)x1)*step/8);
            U my=(U)((int)y1+((int)y2-(int)y1)*step/8);
            WinInput mv=mouse_evt(mx,my,0x8000u|0x0001u,0);
            accepted+=SendInput(1,&mv,sizeof(WinInput));
        }
        Sleep(12);
        WinInput end=mouse_evt(x2,y2,0x8000u|0x0001u|0x0004u,0);
        accepted+=SendInput(1,&end,sizeof(WinInput));
        return input_result(c,accepted,9);
    }
    if(op=='W'){
        if(n!=8)return 400;
        U x=read_u16le(p+2),y=read_u16le(p+4);
        int delta=(int)(int16_t)read_u16le(p+6);
        if(delta<-1200)delta=-1200;if(delta>1200)delta=1200;
        if(!delta)return 200;
        int rc=move_cursor_to(c,x,y);
        if(rc!=200)return rc;
        WinInput wh=mouse_evt(0,0,0x0800u,(U)delta);
        return input_result(c,SendInput(1,&wh,sizeof(WinInput)),1);
    }
    if(op=='K'){
        if(n!=4)return 400;
        unsigned char vk=p[2],mods=p[3];
        if((mods&~7u)||!safe_vk(vk,mods))return 400;
        WinInput seq[8];U cnt=0;
        if(mods&1)seq[cnt++]=key_evt(0x11,0,0);
        if(mods&2)seq[cnt++]=key_evt(0x12,0,0);
        if(mods&4)seq[cnt++]=key_evt(0x10,0,0);
        seq[cnt++]=key_evt(vk,0,0);
        seq[cnt++]=key_evt(vk,0,2);
        if(mods&4)seq[cnt++]=key_evt(0x10,0,2);
        if(mods&2)seq[cnt++]=key_evt(0x12,0,2);
        if(mods&1)seq[cnt++]=key_evt(0x11,0,2);
        return input_result(c,SendInput(cnt,seq,sizeof(WinInput)),cnt);
    }
    if(op=='T'){
        if(n<3||n>402)return 400;
        for(int i=2;i<n;i++)if(p[i]<32&&p[i]!=10)return 400;
        W wbuf[401];
        int wlen=MultiByteToWideChar(65001,8,(const char *)p+2,n-2,wbuf,400);
        if(wlen<=0)return 400;
        for(int i=0;i<wlen;i++){
            WinInput pair[2];
            if(wbuf[i]==10){
                pair[0]=key_evt(0x0d,0,0);pair[1]=key_evt(0x0d,0,2);
            }else{
                pair[0]=key_evt(0,wbuf[i],4);pair[1]=key_evt(0,wbuf[i],6);
            }
            U accepted=SendInput(2,pair,sizeof(WinInput));
            if(accepted!=2)return input_result(c,accepted,2);
        }
        return 200;
    }
    return 400;
}
/* 若已启用 LocalSystem 服务，优先转发到系统助手执行（支持锁屏与管理员窗口）；否则回退本进程直接注入。 */
static int remote_input_command(Command *c){
    if(!c->cloudLease)return 403;
    if(c->size<2||c->data[0]!='M')return 400;
    int sysRc=system_pipe_input(c->data,c->size);
    if(sysRc){
        if(sysRc==503)memcpy(c->result,"input-blocked",14);
        return sysRc;
    }
    return remote_input_local(c);
}
