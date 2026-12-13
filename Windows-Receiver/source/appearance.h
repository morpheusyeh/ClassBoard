// 共用绘制函数接收客户区坐标。调用方先完成 DPI 换算，避免同一个尺寸重复缩放。
#ifndef CLASSBOARD_APPEARANCE_H
#define CLASSBOARD_APPEARANCE_H

#define UI_CANVAS RGB(244,248,250)
#define UI_INK RGB(22,39,51)
#define UI_MUTED RGB(68,87,102)
#define UI_ACCENT RGB(24,91,144)
#define UI_MEDIA RGB(13,19,25)
#define UI_MEDIA_BAR RGB(26,38,48)
#define UI_MEDIA_MUTED RGB(179,194,207)
#define UI_MEDIA_ACCENT RGB(121,192,234)

static void ui_round(H dc,Rect r,int diameter,U color){
    H brush=CreateSolidBrush(color);
    if(!brush)return;
    H oldBrush=SelectObject(dc,brush),oldPen=SelectObject(dc,GetStockObject(8));
    RoundRect(dc,r.left,r.top,r.right,r.bottom,diameter,diameter);
    SelectObject(dc,oldPen);
    SelectObject(dc,oldBrush);
    DeleteObject(brush);
}

typedef struct {
    U size;L width,height;uint16_t planes,bits;U compression,bytes;
    L pixelsX,pixelsY;U used,important;
} UiBitmap;
extern int StretchDIBits(H,int,int,int,int,int,int,int,int,const void *,const void *,U,U);
extern int SetStretchBltMode(H,int);

static void ui_field(H dc,Rect bounds){
    static uint32_t pixels[96*96];
    static int ready;
    if(!ready){
        const int light[4][5]={{4,0,193,224,246},{92,0,252,225,198},{0,92,190,230,218},{93,94,217,228,249}};
        for(int y=0;y<96;y++)for(int x=0;x<96;x++){
            int rgb[3]={246,249,253};
            for(int i=0;i<4;i++){
                int dx=x-light[i][0],dy=y-light[i][1];
                int distance=dx*dx+dy*dy;
                if(distance>=6200)continue;
                int mix=6200-distance;
                mix=mix*mix/6200*75/100;
                for(int channel=0;channel<3;channel++)
                    rgb[channel]+=(light[i][channel+2]-rgb[channel])*mix/6200;
            }
            pixels[y*96+x]=((U)rgb[0]<<16)|((U)rgb[1]<<8)|(U)rgb[2];
        }
        ready=1;
    }
    UiBitmap info={sizeof info,96,-96,1,32,0,0,0,0,0,0};
    int old=SetStretchBltMode(dc,4);
    StretchDIBits(dc,bounds.left,bounds.top,bounds.right-bounds.left,bounds.bottom-bounds.top,
                  0,0,96,96,pixels,&info,0,0x00cc0020);
    if(old)SetStretchBltMode(dc,old);
}
static void ui_card(H dc,Rect bounds,int focused){
    Rect shadow=bounds;shadow.top+=dp(3);shadow.bottom+=dp(3);
    ui_round(dc,shadow,dp(23),focused?RGB(207,229,243):RGB(224,233,241));
    ui_round(dc,bounds,dp(23),RGB(195,216,231));
    Rect face=rect(bounds.left+1,bounds.top+1,bounds.right-1,bounds.bottom-1);
    ui_round(dc,face,dp(22),focused?RGB(250,253,255):RGB(244,250,255));
    Rect gleam=rect(face.left+dp(11),face.top+1,face.right-dp(11),face.top+2);
    solid(dc,&gleam,RGB(255,255,255));
    gleam=rect(face.left+1,face.top+dp(11),face.left+2,face.bottom-dp(11));
    solid(dc,&gleam,RGB(255,255,255));
}
static void ui_panel(H dc,Rect bounds,int header){
    solid(dc,&bounds,UI_CANVAS);
    ui_field(dc,bounds);
    if(header>dp(13)&&bounds.right-bounds.left>dp(26)){
        Rect line=rect(bounds.left+dp(16),bounds.top+header-1,bounds.right-dp(16),bounds.top+header);
        if(line.bottom<bounds.bottom)solid(dc,&line,RGB(215,228,238));
    }
}

#endif
