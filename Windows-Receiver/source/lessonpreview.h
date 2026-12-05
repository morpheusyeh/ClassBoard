/* Separate the presentation renderer from authenticated primary-display snapshots. */
extern int CreateStreamOnHGlobal(H,int,H *);
extern int GetHGlobalFromStream(H,H *);
extern void *GlobalLock(H);
extern int GlobalUnlock(H);
extern UP GlobalSize(H);
extern int GdipCreateBitmapFromHBITMAP(H,H,H *);
extern int GdipSaveImageToStream(H,H,const Guid *,void *);
static H desktopBadge;
static uint64_t desktopUntil,desktopStopped;
static int show_desktop_status(int screenWidth){
    int w=dp(174),h=dp(26);
    if(!desktopBadge)
        desktopBadge=CreateWindowExW(0x08000088,L"ClassBoardLocalWindowV1",L"主屏幕共享中",
            0x80000000,0,0,w,h,0,0,instance,0);
    if(!desktopBadge||!SetTimer(desktopBadge,1,400,0))return 0;
    desktopUntil=GetTickCount64()+2400;
    if(!SetWindowPos(desktopBadge,(H)(IP)-1,screenWidth-w,0,w,h,0x10|0x40))return 0;
    UpdateWindow(desktopBadge);
    return 1;
}
static int lesson_frame(Command *cmd,int desktop){
    Rect r={0};
    H owner=desktop?0:overlay;
    if(desktop){
        if(GetTickCount64()<desktopStopped){memcpy(cmd->result,"F2|stopped",11);return 200;}
        r.right=GetSystemMetrics(0);r.bottom=GetSystemMetrics(1);
    }else{
        if(showing==A_HIDE){memcpy(cmd->result,"F1|idle",8);return 200;}
        if(!GetClientRect(owner,&r))return 503;
    }
    if(r.right<1||r.bottom<1||(!desktop&&((uint64_t)r.right*r.bottom)>16000000))return 503;
    if(desktop&&!show_desktop_status(r.right))return 503;
    H target=GetDC(owner),full=0,small=0,src=0,dst=0,bitmap=0,encoded=0,global=0;
    int limit=desktop==2?1920:800;
    int w=r.right>limit?limit:r.right,h=(int)((uint64_t)w*r.bottom/r.right);
    if(h>limit){h=limit;w=(int)((uint64_t)h*r.right/r.bottom);}
    if(h<1)h=1;if(w<1)w=1;
    int result=503;
    if(!target)goto done;
    small=CreateCompatibleBitmap(target,w,h);
    if(!bitmap_surface(target,small,&dst))goto done;
    if(!desktop){
        full=CreateCompatibleBitmap(target,r.right,r.bottom);
        if(!bitmap_surface(target,full,&src))goto done;
        draw_overlay(src,r);
    }
    SetStretchBltMode(dst,4);SetBrushOrgEx(dst,0,0,0);
    if(!StretchBlt(dst,0,0,w,h,desktop?target:src,0,0,r.right,r.bottom,desktop?0x40cc0020:0xcc0020))goto done;
    DeleteDC(dst);dst=0;
    static const Guid jpeg={0x557cf401,0x1a04,0x11d3,{0x9a,0x73,0,0,0xf8,0x1e,0xf3,0x2e}};
    if(GdipCreateBitmapFromHBITMAP(small,0,&bitmap)||CreateStreamOnHGlobal(0,1,&encoded)<0||
       GdipSaveImageToStream(bitmap,encoded,&jpeg,0)||GetHGlobalFromStream(encoded,&global)<0)goto done;
    UP count=GlobalSize(global);
    if(!count||count>(desktop==2?1572864u:180000u))goto done;
    unsigned char *p=GlobalLock(global);if(!p)goto done;
    size_t n=count;
    while(n>2 && !(p[n-2]==255&&p[n-1]==217))n--;
    if(n>2 && (cmd->details=malloc(4*((n+2)/3)+4))){
        static const char abc[]="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        char *out=cmd->details;*out++='F';*out++=desktop?'2':'1';*out++='|';
        for(size_t i=0;i<n;i+=3){
            U v=((U)p[i]<<16)|(i+1<n?(U)p[i+1]<<8:0)|(i+2<n?p[i+2]:0);
            *out++=abc[v>>18];*out++=abc[(v>>12)&63];*out++=i+1<n?abc[(v>>6)&63]:'=';*out++=i+2<n?abc[v&63]:'=';
        }
        *out=0;result=200;
    }
    GlobalUnlock(global);
done:
    release_stream(encoded);if(bitmap)GdipDisposeImage(bitmap);
    free_surface(&src,&full);free_surface(&dst,&small);if(target)ReleaseDC(owner,target);
    return result;
}
