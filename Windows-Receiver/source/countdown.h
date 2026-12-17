// 倒计时显示由时钟状态驱动。窗口重绘只更新画面，不能重新开始计时。
extern int MessageBeep(U);
static uint64_t clockEnd,clockLeft;
static U clockShown,clockBell;
static int countdown_active(void){return clockEnd||clockLeft;}
static void clear_countdown(void){clockEnd=clockLeft=clockShown=0;}
static void paint_clock(void){
    uint64_t now=GetTickCount64(),left=clockEnd?(clockEnd>now?clockEnd-now:0):clockLeft;
    U seconds=(U)((left+999)/1000);if(seconds==clockShown)return;clockShown=seconds;
    if(!seconds&&clockEnd){clockEnd=0;if(clockBell)MessageBeep(0x40);}
    char buf[48];sprintf(buf,"%02u:%02u",seconds/60,seconds%60);
    wide(buf,message,604);InvalidateRect(overlay,0,0);
}
static int clock_command(Command *c){
    char *p=(char*)c->data;
    if(c->revision!=revision)return 409;
    uint64_t now=GetTickCount64();
    if(c->size==2&&p[1]=='P'){
        if(!clockEnd&&!clockLeft)return 409;
        if(clockEnd){clockLeft=clockEnd>now?clockEnd-now:1;clockEnd=0;}else{clockEnd=now+clockLeft;clockLeft=0;}
    }else if(c->size==2&&p[1]=='A'){
        if(clockEnd)clockEnd+=60000;else if(clockLeft)clockLeft+=60000;else return 409;
    }else if(c->size==2&&p[1]=='C'){
        if(!clockEnd&&!clockLeft&&showing!=A_TEXT)return 409;
        hide_message();pop();return 200;
    }else{
        U sec;if(c->size<3||c->size>7||(p[1]!='0'&&p[1]!='1')||!unsigned_field(p+2,&sec)||!sec||sec>3600)return 400;
        stop_media();showing=A_TEXT;clockEnd=now+sec*1000u;clockBell=p[1]=='1';clockShown=0xffffffffu;
    }
    paint_clock();revision++;pop();return 200;
}
