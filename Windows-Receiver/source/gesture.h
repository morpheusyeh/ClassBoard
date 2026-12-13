// 触摸事件使用屏幕坐标，缩放锚点和拖动距离必须换算到图片所在窗口的坐标系。
/* Win32 GESTUREINFO on x64. The coordinates are in screen pixels. */
typedef struct {
    U size,flags,id;
    H target;
    int16_t screenX,screenY;
    U instance,sequence;
    uint64_t argument;
    U extra;
} BoardGesture;
typedef struct {U id,want,block;} BoardGestureConfig;
_Static_assert(sizeof(BoardGesture)==56,"GESTUREINFO layout");
extern int GetGestureInfo(H,BoardGesture *);
extern int CloseGestureInfoHandle(H);
extern int SetGestureConfig(H,U,U,const BoardGestureConfig *,U);
extern int ScreenToClient(H,Point *);
static U gestureKind,gestureSequence,startDistance;
static int startZoom,startPanX,startPanY;
static Point startCenter;
static void enable_photo_gestures(H hwnd){
    /* Zoom; one-finger pan horizontally and vertically without inertia. */
    const BoardGestureConfig config[]={{3,1,0},{4,1|2|4,8|16}};
    SetGestureConfig(hwnd,0,2,config,sizeof config[0]);
}
static int picture_gesture(H hwnd,H handle){
    BoardGesture g={.size=sizeof g};
    if(!GetGestureInfo(handle,&g))return 0;
    if(g.id==1||g.id==2){gestureKind=0;return 0;}
    if(g.id!=3&&g.id!=4)return 0;
    Point at={g.screenX,g.screenY};Rect client;
    if(!ScreenToClient(hwnd,&at)||!GetClientRect(hwnd,&client))return 0;
    U distance=(U)g.argument;
    if(g.flags&1){
        gestureKind=at.y>=dp(68)?g.id:0;gestureSequence=g.sequence;
        startDistance=distance;startZoom=zoom;startPanX=panX;startPanY=panY;
        startCenter=at;dragging=0;
    }else if(g.id==gestureKind&&g.sequence==gestureSequence){
        int cx=client.right/2,cy=(dp(68)+client.bottom-dp(35))/2;
        if(g.id==3&&!startDistance&&distance){
            startDistance=distance;startCenter=at;startPanX=panX;startPanY=panY;
        }
        if(g.id==3&&startDistance&&distance){
            uint64_t z=((uint64_t)startZoom*distance+startDistance/2)/startDistance;
            zoom=z<2500?2500:z>40000?40000:(int)z;
        }
        panX=at.x-cx-(int)((int64_t)(startCenter.x-cx-startPanX)*zoom/startZoom);
        panY=at.y-cy-(int)((int64_t)(startCenter.y-cy-startPanY)*zoom/startZoom);
        photo_motion();
    }
    if(g.flags&4)gestureKind=0;
    CloseGestureInfoHandle(handle);return 1;
}
