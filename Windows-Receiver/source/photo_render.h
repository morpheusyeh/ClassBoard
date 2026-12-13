// 拖动和缩放复用解码后的图像。更换图片或旋转后需要重新检查缓存尺寸及绘制位置。
/* Decode each received photo once. Compose each view off-screen before presenting it. */
extern int GdipCreateHBITMAPFromBitmap(H,H *,U);
extern int GdipImageRotateFlip(H,int);
extern H CreateCompatibleDC(H);
extern H CreateCompatibleBitmap(H,int,int);
extern int DeleteDC(H);
extern int StretchBlt(H,int,int,int,int,H,int,int,int,int,U);
extern int BitBlt(H,int,int,int,int,H,int,int,U);
extern int SetStretchBltMode(H,int);
extern int SetBrushOrgEx(H,int,int,Point *);
extern int KillTimer(H,UP);

#define PHOTO_SETTLE_TIMER 0x4343
#define ZOOM_FIT 10000
static H pixelsDC,pixelsBitmap,backDC,backBitmap;
static int backWidth,backHeight,pixelsAttempted,photoMoving;
static Rect photo_body(Rect r){
    int margin=r.right/24;return rect(margin,dp(68),r.right-margin,r.bottom-dp(questionRev==revision?142:35));
}
static void free_surface(H *dc,H *bitmap){
    if(*dc)DeleteDC(*dc);
    if(*bitmap)DeleteObject(*bitmap);
    *dc=0;*bitmap=0;
}
static void release_photo_cache(void){
    if(photoMoving)KillTimer(overlay,PHOTO_SETTLE_TIMER);
    photoMoving=pixelsAttempted=0;
    free_surface(&pixelsDC,&pixelsBitmap);free_surface(&backDC,&backBitmap);
}
static void invalidate_photo(void){
    Rect r;if(GetClientRect(overlay,&r)){Rect body=photo_body(r);InvalidateRect(overlay,&body,0);}
}
static void photo_motion(void){
    photoMoving=SetTimer(overlay,PHOTO_SETTLE_TIMER,90,0)!=0;
    invalidate_photo();
}
static int bitmap_surface(H target,H bitmap,H *dc){
    if(!bitmap)return 0;
    *dc=CreateCompatibleDC(target);
    if(*dc&&SelectObject(*dc,bitmap))return 1;
    if(*dc)DeleteDC(*dc);
    *dc=0;return 0;
}
static void prepare_photo(H target,int width,int height){
    if(!pixelsAttempted){
        pixelsAttempted=1;
        if(!GdipCreateHBITMAPFromBitmap(picture,&pixelsBitmap,0xff13261f))bitmap_surface(target,pixelsBitmap,&pixelsDC);
    }
    if(backDC&&backWidth==width&&backHeight==height)return;
    free_surface(&backDC,&backBitmap);
    backBitmap=CreateCompatibleBitmap(target,width,height);
    if(bitmap_surface(target,backBitmap,&backDC)){backWidth=width;backHeight=height;}
}
static void paint_photo(H target,Rect body){
    int w=body.right-body.left,h=body.bottom-body.top;
    if(w<=0||h<=0||!imageWidth||!imageHeight)return;
    int dw=w,dh=(int)((int64_t)w*imageHeight/imageWidth);
    if(dh>h){dh=h;dw=(int)((int64_t)h*imageWidth/imageHeight);}
    dw=(int)((int64_t)dw*zoom/ZOOM_FIT);dh=(int)((int64_t)dh*zoom/ZOOM_FIT);
    if(dw<1)dw=1;
    if(dh<1)dh=1;
    int mx=(dw+w)/2-(dw<w?dw:w)/4,my=(dh+h)/2-(dh<h?dh:h)/4;
    if(panX>mx)panX=mx;
    if(panX< -mx)panX=-mx;
    if(panY>my)panY=my;
    if(panY< -my)panY=-my;
    prepare_photo(target,w,h);
    H dc=backDC?backDC:target;
    Rect canvas=backDC?rect(0,0,w,h):body;
    int saved=0;
    if(!backDC){saved=SaveDC(dc);IntersectClipRect(dc,body.left,body.top,body.right,body.bottom);}
    int x=canvas.left+(w-dw)/2+panX,y=canvas.top+(h-dh)/2+panY;
    if(x>canvas.left||y>canvas.top||x+dw<canvas.right||y+dh<canvas.bottom)solid(dc,&canvas,RGB(19,38,31));
    int drawn=0;
    if(pixelsDC){
        SetStretchBltMode(dc,photoMoving?3:4);
        if(!photoMoving)SetBrushOrgEx(dc,0,0,0);
        drawn=StretchBlt(dc,x,y,dw,dh,pixelsDC,0,0,imageWidth,imageHeight,0xcc0020);
    }
    if(!drawn){
        H graphics=0;
        if(!GdipCreateFromHDC(dc,&graphics)){
            GdipSetInterpolationMode(graphics,photoMoving?3:7);
            GdipDrawImageRectI(graphics,picture,x,y,dw,dh);GdipDeleteGraphics(graphics);
        }
    }
    if(backDC)BitBlt(target,body.left,body.top,w,h,backDC,0,0,0xcc0020);
    if(saved)RestoreDC(dc,saved);
}
