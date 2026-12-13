// 编辑预览按窗口比例显示。裁剪框和笔迹要映射回原图像素，避免保存时受显示缩放影响。
/* Edit a private raster copy, and replace the draft only when applied. */
extern H CreatePen(int,int,U);
extern int MoveToEx(H,int,int,Point *);
extern int LineTo(H,int,int);
extern int FrameRect(H,const Rect *,H);
extern H SetCapture(H);
extern int ReleaseCapture(void);
extern int GdipGetPropertyItemSize(H,U,U *);
extern int GdipGetPropertyItem(H,U,U,void *);
extern int GdipImageRotateFlip(H,int);

enum {IMAGE_CROP=401,IMAGE_PEN,IMAGE_TEXT,IMAGE_RESET,IMAGE_CANCEL,IMAGE_APPLY,IMAGE_TEXT_EDIT};
typedef struct {
    H window,bitmap,dc,previousBitmap,text,buttons[6];
    Rect crop,selection;
    int mode,dragging,changed;
    Point begin,last;
} DraftImageEditor;
static DraftImageEditor imageEditor;
static H imageEditButton;
static const U editorInk=RGB(214,32,42);

static void editor_orient_image(H image){
    typedef struct {U id,length;unsigned short type;void *value;} OrientationProperty;
    const U orientationId=0x112;
    U size=0;
    if(GdipGetPropertyItemSize(image,orientationId,&size)||size<sizeof(OrientationProperty)||size>256)return;
    OrientationProperty *property=malloc(size);
    if(!property)return;
    if(!GdipGetPropertyItem(image,orientationId,size,property)&&property->type==3&&property->length>=2&&property->value){
        unsigned short orientation=0;
        memcpy(&orientation,property->value,sizeof orientation);
        const int transforms[]={0,0,4,2,6,5,1,7,3};
        if(orientation>=2&&orientation<=8)GdipImageRotateFlip(image,transforms[orientation]);
    }
    free(property);
}

static void editor_discard_raster(void){
    if(imageEditor.dc){
        SelectObject(imageEditor.dc,imageEditor.previousBitmap);
        DeleteDC(imageEditor.dc);
    }
    if(imageEditor.bitmap)DeleteObject(imageEditor.bitmap);
    imageEditor.bitmap=imageEditor.dc=imageEditor.previousBitmap=0;
}

static int editor_load_raster(void){
    H stream=SHCreateMemStream(draftImage,draftImageSize),image=0,bitmap=0;
    if(!stream)return 0;
    U width=0,height=0;
    int ok=!GdipLoadImageFromStream(stream,&image)&&image&&
        !GdipGetImageWidth(image,&width)&&!GdipGetImageHeight(image,&height)&&
        width&&height&&width<=8192&&height<=8192&&(uint64_t)width*height<=24000000u;
    if(ok){
        editor_orient_image(image);
        ok=!GdipGetImageWidth(image,&width)&&!GdipGetImageHeight(image,&height)&&
           !GdipCreateHBITMAPFromBitmap(image,&bitmap,0xffffffff);
    }
    if(image)GdipDisposeImage(image);
    release_stream(stream);
    H dc=ok?CreateCompatibleDC(0):0,previous=dc?SelectObject(dc,bitmap):0;
    if(!previous||previous==(H)(IP)-1){
        if(dc)DeleteDC(dc);
        if(bitmap)DeleteObject(bitmap);
        return 0;
    }
    editor_discard_raster();
    imageEditor.dc=dc;imageEditor.bitmap=bitmap;imageEditor.previousBitmap=previous;
    imageEditor.crop=rect(0,0,width,height);
    imageEditor.changed=0;
    return 1;
}

static Rect editor_picture_rect(H window){
    Rect r;GetClientRect(window,&r);
    int padding=dp(14),top=dp(100);
    int fullWidth=r.right-padding*2,fullHeight=r.bottom-top-padding;
    int width=imageEditor.crop.right-imageEditor.crop.left,height=imageEditor.crop.bottom-imageEditor.crop.top;
    if(fullWidth<1||fullHeight<1||width<1||height<1)return rect(0,0,0,0);
    int w=fullWidth,h=(int)((uint64_t)fullWidth*height/width);
    if(h>fullHeight){h=fullHeight;w=(int)((uint64_t)fullHeight*width/height);}
    if(w<1)w=1;
    if(h<1)h=1;
    int left=padding+(fullWidth-w)/2,y=top+(fullHeight-h)/2;
    return rect(left,y,left+w,y+h);
}

// 窗口中的预览可能留有空白边缘，计算原图位置时要先扣除绘制区域的偏移。
static Point editor_point(Rect canvas,Point point,int boundary){
    Rect crop=imageEditor.crop;
    int x=point.x-canvas.left,y=point.y-canvas.top;
    int w=canvas.right-canvas.left,h=canvas.bottom-canvas.top;
    if(x<0)x=0;
    if(y<0)y=0;
    if(x>w)x=w;
    if(y>h)y=h;
    Point result={crop.left+(int)((uint64_t)x*(crop.right-crop.left)/w),
                  crop.top+(int)((uint64_t)y*(crop.bottom-crop.top)/h)};
    if(!boundary&&result.x==crop.right)result.x--;
    if(!boundary&&result.y==crop.bottom)result.y--;
    return result;
}

static Rect editor_selection(Point a,Point b){
    return rect(a.x<b.x?a.x:b.x,a.y<b.y?a.y:b.y,a.x>b.x?a.x:b.x,a.y>b.y?a.y:b.y);
}

static void editor_draw_pen(Point from,Point to){
    H dc=imageEditor.dc;
    Rect crop=imageEditor.crop;
    int width=(crop.right-crop.left)/180;
    if(width<2)width=2;
    H pen=CreatePen(0,width,editorInk);
    if(!pen)return;
    int saved=SaveDC(dc);
    if(saved){
        IntersectClipRect(dc,crop.left,crop.top,crop.right,crop.bottom);
        SelectObject(dc,pen);
        MoveToEx(dc,from.x,from.y,0);
        LineTo(dc,to.x,to.y);
        int radius=(width+1)/2;
        ui_round(dc,rect(to.x-radius,to.y-radius,to.x+radius+1,to.y+radius+1),width+1,editorInk);
        RestoreDC(dc,saved);
        imageEditor.changed=1;
    }
    DeleteObject(pen);
}

static void editor_draw_text(Point at){
    W text[81];
    int n=GetWindowTextW(imageEditor.text,text,81);
    if(!n){SetFocus(imageEditor.text);return;}
    Rect crop=imageEditor.crop;
    int height=(crop.right-crop.left)/22;
    if(height<12)height=12;
    if(height>192)height=192;
    H face=font(height,700);
    if(!face)return;
    H dc=imageEditor.dc;
    int saved=SaveDC(dc);
    if(saved){
        IntersectClipRect(dc,crop.left,crop.top,crop.right,crop.bottom);
        SelectObject(dc,face);SetBkMode(dc,1);
        int outline=height/22+1;
        SetTextColor(dc,RGB(255,255,255));
        TextOutW(dc,at.x-outline,at.y, text,n);
        TextOutW(dc,at.x+outline,at.y, text,n);
        TextOutW(dc,at.x,at.y-outline, text,n);
        TextOutW(dc,at.x,at.y+outline, text,n);
        SetTextColor(dc,editorInk);TextOutW(dc,at.x,at.y,text,n);
        RestoreDC(dc,saved);
        imageEditor.changed=1;
    }
    DeleteObject(face);
}

/* IStream::Seek uses a signed 64-bit offset and reports the exact byte count. */
typedef struct EditorStream EditorStream;
struct EditorStream {
    struct {void *query,*add,*release,*read,*write;L (*seek)(EditorStream *,int64_t,U,uint64_t *);} *vt;
};
static unsigned char *editor_encode(H bitmap,const Guid *encoder,U quality,U *size){
    H output=0,memory=0;
    unsigned char *result=0;
    if(encode_preview(bitmap,encoder,quality,&output,&memory)){
        EditorStream *stream=output;uint64_t length=0;
        if(stream->vt->seek(stream,0,2,&length)>=0&&length>=8&&length<=INBOX_IMAGE_LIMIT){
            const unsigned char *bytes=GlobalLock(memory);
            if(bytes){
                result=malloc((size_t)length);
                if(result){memcpy(result,bytes,(size_t)length);*size=(U)length;}
                GlobalUnlock(memory);
            }
        }
    }
    release_stream(output);
    return result;
}

static unsigned char *editor_export(U *size){
    Rect crop=imageEditor.crop;
    int width=crop.right-crop.left,height=crop.bottom-crop.top;
    H dc=CreateCompatibleDC(imageEditor.dc);
    H bitmap=dc?CreateCompatibleBitmap(imageEditor.dc,width,height):0;
    H previous=bitmap?SelectObject(dc,bitmap):0;
    int copied=previous&&previous!=(H)(IP)-1&&
        BitBlt(dc,0,0,width,height,imageEditor.dc,crop.left,crop.top,0xcc0020);
    if(previous&&previous!=(H)(IP)-1)SelectObject(dc,previous);
    if(dc)DeleteDC(dc);
    H image=0;
    if(copied&&GdipCreateBitmapFromHBITMAP(bitmap,0,&image))image=0;
    unsigned char *bytes=0;
    if(image){
        static const Guid png={0x557cf406,0x1a04,0x11d3,{0x9a,0x73,0,0,0xf8,0x1e,0xf3,0x2e}};
        static const Guid jpeg={0x557cf401,0x1a04,0x11d3,{0x9a,0x73,0,0,0xf8,0x1e,0xf3,0x2e}};
        bytes=editor_encode(image,&png,0,size);
        if(!bytes)bytes=editor_encode(image,&jpeg,90,size);
        if(!bytes)bytes=editor_encode(image,&jpeg,70,size);
        GdipDisposeImage(image);
    }
    if(bitmap)DeleteObject(bitmap);
    return bytes;
}

static void editor_set_mode(int mode){
    imageEditor.mode=mode;
    for(int i=0;i<3;i++)SendMessageW(imageEditor.buttons[i],0xf1,mode==IMAGE_CROP+i,0);
    ShowWindow(imageEditor.text,mode==IMAGE_TEXT?5:0);
    if(mode==IMAGE_TEXT)SetFocus(imageEditor.text);
    InvalidateRect(imageEditor.window,0,0);
}

static void editor_layout(H window){
    Rect r;GetClientRect(window,&r);
    int pad=dp(14),gap=dp(6),width=(r.right-2*pad-5*gap)/6;
    if(width<1)return;
    for(int i=0;i<6;i++)if(imageEditor.buttons[i])
        SetWindowPos(imageEditor.buttons[i],0,pad+i*(width+gap),dp(12),width,dp(33),0x14);
    if(imageEditor.text)SetWindowPos(imageEditor.text,0,pad,dp(58),r.right-2*pad,dp(30),0x14);
}

static IP editor_proc(H window,U msg,UP wp,IP lp){
    if(msg==20)return 1;
    if(msg==5){editor_layout(window);return 0;}
    if(msg==0x10){DestroyWindow(window);return 0;}
    if(msg==2){
        editor_discard_raster();
        memset(&imageEditor,0,sizeof imageEditor);
        if(messageWindow){
            EnableWindow(messageWindow,1);
            composer_update_policy();
            if(!messageBlocked)SetForegroundWindow(messageWindow);
        }
        return 0;
    }
    if(msg==0x111){
        switch(wp&65535){
        case IMAGE_CROP:case IMAGE_PEN:case IMAGE_TEXT:editor_set_mode((int)(wp&65535));return 0;
        case IMAGE_CANCEL:DestroyWindow(window);return 0;
        case IMAGE_RESET:
            if(editor_load_raster())InvalidateRect(window,0,0);
            else MessageBoxW(window,L"无法重置图片。",L"编辑图片",0x30);
            return 0;
        case IMAGE_APPLY:
            if(messageBlocked){DestroyWindow(window);return 0;}
            if(imageEditor.changed){
                U size=0;unsigned char *edited=editor_export(&size);
                if(!edited){
                    MessageBoxW(window,L"无法生成 8 MB 以内的图片。请缩小裁剪范围后重试。",L"编辑图片",0x30);
                    return 0;
                }
                if(!composer_new_image_id()){
                    free(edited);MessageBoxW(window,L"无法准备编辑后的图片。请重试。",L"编辑图片",0x30);
                    return 0;
                }
                free(draftImage);draftImage=edited;draftImageSize=size;
                draftImageEdited=1;
                composer_status(L"已应用图片编辑 · 可一并发送文字",0);
            }
            DestroyWindow(window);
            return 0;
        }
    }
    if(msg==0x201||msg==0x200||msg==0x202){
        Point pointer={(short)(lp&65535),(short)((lp>>16)&65535)};
        Rect canvas=editor_picture_rect(window);
        if(canvas.right<=canvas.left||canvas.bottom<=canvas.top)return 0;
        int crop=imageEditor.mode==IMAGE_CROP;
        Point source=editor_point(canvas,pointer,crop);
        if(msg==0x201){
            if(pointer.x<canvas.left||pointer.x>=canvas.right||pointer.y<canvas.top||pointer.y>=canvas.bottom)return 0;
            if(imageEditor.mode==IMAGE_TEXT){editor_draw_text(source);InvalidateRect(window,0,0);return 0;}
            imageEditor.dragging=1;imageEditor.begin=pointer;imageEditor.last=source;
            imageEditor.selection=rect(0,0,0,0);SetCapture(window);
        }
        if(imageEditor.dragging){
            if(crop){
                Point start=editor_point(canvas,imageEditor.begin,1);
                Rect selected=editor_selection(start,source);
                imageEditor.selection=selected;
                if(msg==0x202&&selected.right-selected.left>=2&&selected.bottom-selected.top>=2&&
                   memcmp(&selected,&imageEditor.crop,sizeof selected)){
                    imageEditor.crop=selected;imageEditor.changed=1;
                }
            }else{
                editor_draw_pen(imageEditor.last,source);imageEditor.last=source;
            }
            if(msg==0x202){imageEditor.dragging=0;ReleaseCapture();}
            InvalidateRect(window,0,0);
        }
        return 0;
    }
    if(msg==0x215){imageEditor.dragging=0;InvalidateRect(window,0,0);return 0;}
    if(msg==15){
        Paint ps;H dc=BeginPaint(window,&ps);Rect r;GetClientRect(window,&r);
        ui_panel(dc,r,dp(100));
        const W *hint=imageEditor.mode==IMAGE_CROP?L"在画面上拖出范围，松手裁剪":
            imageEditor.mode==IMAGE_PEN?L"按住鼠标在画面上拖动画笔":L"输入文字后，点击图片放置";
        int hintTop=imageEditor.mode==IMAGE_TEXT?dp(84):dp(54);
        label(dc,hint,rect(dp(15),hintTop,r.right-dp(15),dp(101)),dp(14),500,UI_MUTED,4|32);
        Rect destination=editor_picture_rect(window),crop=imageEditor.crop;
        int w=destination.right-destination.left,h=destination.bottom-destination.top;
        int sourceWidth=crop.right-crop.left,sourceHeight=crop.bottom-crop.top;
        if(w>0&&h>0){
            SetStretchBltMode(dc,4);SetBrushOrgEx(dc,0,0,0);
            StretchBlt(dc,destination.left,destination.top,w,h,imageEditor.dc,
                crop.left,crop.top,sourceWidth,sourceHeight,0xcc0020);
            if(imageEditor.dragging&&imageEditor.mode==IMAGE_CROP){
                Rect selection=imageEditor.selection;
                if(selection.right>selection.left&&selection.bottom>selection.top){
                    Rect frame=rect(destination.left+(selection.left-crop.left)*w/sourceWidth,
                        destination.top+(selection.top-crop.top)*h/sourceHeight,
                        destination.left+(selection.right-crop.left)*w/sourceWidth,
                        destination.top+(selection.bottom-crop.top)*h/sourceHeight);
                    H brush=CreateSolidBrush(RGB(43,204,255));
                    if(brush){FrameRect(dc,&frame,brush);DeleteObject(brush);}
                }
            }
        }
        EndPaint(window,&ps);return 0;
    }
    return DefWindowProcW(window,msg,wp,lp);
}

static void open_image_editor(void){
    if(messageBlocked||!draftImage||imageSending||voiceInput||voiceDecoding)return;
    if(imageEditor.window){SetForegroundWindow(imageEditor.window);return;}
    static const W className[]=L"ClassBoardDraftImageEditor";
    static int registered;
    if(!registered){
        WClass cls={0};cls.size=sizeof cls;cls.proc=editor_proc;cls.instance=instance;
        cls.cursor=LoadCursorW(0,(W *)(UP)32512);cls.name=className;
        if(!RegisterClassExW(&cls))return;
        registered=1;
    }
    if(!editor_load_raster()){
        composer_status(L"无法编辑此图片，仍可发送原文件。",1);return;
    }
    MonitorInfo monitor={.size=sizeof monitor};
    if(!GetMonitorInfoW(MonitorFromWindow(messageWindow,2),&monitor)){
        monitor.work=rect(0,0,GetSystemMetrics(0),GetSystemMetrics(1));
    }
    int availableWidth=monitor.work.right-monitor.work.left;
    int availableHeight=monitor.work.bottom-monitor.work.top;
    int width=dp(860),height=dp(620);
    if(width>availableWidth)width=availableWidth;
    if(height>availableHeight)height=availableHeight;
    imageEditor.window=CreateWindowExW(0,className,L"课堂白板 · 编辑待发图片",0x00c80000,
        monitor.work.left+(availableWidth-width)/2,monitor.work.top+(availableHeight-height)/2,
        width,height,messageWindow,0,instance,0);
    if(!imageEditor.window){editor_discard_raster();return;}
    const W *titles[]={L"裁剪",L"画笔",L"文字",L"重置",L"取消",L"应用编辑"};
    for(int i=0;i<6;i++){
        U style=i<3?0x50010004:i==5?0x50010001:0x50010000;
        imageEditor.buttons[i]=CreateWindowExW(0,L"BUTTON",titles[i],style,0,0,0,0,
            imageEditor.window,(H)(UP)(IMAGE_CROP+i),instance,0);
        if(!imageEditor.buttons[i]){DestroyWindow(imageEditor.window);return;}
        SendMessageW(imageEditor.buttons[i],0x30,(UP)displayFont,1);
    }
    imageEditor.text=CreateWindowExW(0x200,L"EDIT",L"",0x40010080,0,0,0,0,
        imageEditor.window,(H)(UP)IMAGE_TEXT_EDIT,instance,0);
    if(!imageEditor.text){DestroyWindow(imageEditor.window);return;}
    SendMessageW(imageEditor.text,0x30,(UP)displayFont,1);
    SendMessageW(imageEditor.text,0xc5,80,0);
    SendMessageW(imageEditor.text,0x1501,1,(IP)L"输入要写在图片上的文字");
    editor_layout(imageEditor.window);editor_set_mode(IMAGE_CROP);
    EnableWindow(messageWindow,0);ShowWindow(imageEditor.window,5);
    SetForegroundWindow(imageEditor.window);SetFocus(imageEditor.buttons[0]);
}

static int image_editor_keyboard(Msg *msg){
    H window=imageEditor.window;
    if(!window||(msg->hwnd!=window&&!IsChild(window,msg->hwnd)))return 0;
    if(msg->message==0x100&&msg->wp==27){DestroyWindow(window);return 1;}
    return IsDialogMessageW(window,msg);
}
