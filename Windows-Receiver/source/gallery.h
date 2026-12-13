// 本次展示缓存与持久化播放记录分开。切换图片使用原始压缩数据，避免连续缩放损失画质。
/* Keep compressed originals for the most recent nine pictures in this session. */
static struct {unsigned char *bytes;U size;} slides[9];
static int slideCount,currentSlide=-1;
static Rect slideAreas[9];
static void clear_slides(void){
    for(int i=0;i<slideCount;i++)free(slides[i].bytes);
    memset(slides,0,sizeof slides);memset(slideAreas,0,sizeof slideAreas);
    slideCount=0;currentSlide=-1;
}
static void remember_image(const unsigned char *data,U n){
    currentSlide=-1;
    unsigned char *copy=malloc(n);if(!copy)return;
    memcpy(copy,data,n);
    if(slideCount==9){free(slides[0].bytes);for(int i=1;i<9;i++)slides[i-1]=slides[i];slideCount--;}
    currentSlide=slideCount;slides[slideCount].bytes=copy;slides[slideCount++].size=n;
}
static int choose_slide(int i){
    if(i<0||i>=slideCount||showing!=A_PHOTO)return 409;
    H input=SHCreateMemStream(slides[i].bytes,slides[i].size),image=0;U w,h;
    if(!input||GdipLoadImageFromStream(input,&image)||!image||
       GdipGetImageWidth(image,&w)||GdipGetImageHeight(image,&h)){
        if(image)GdipDisposeImage(image);release_stream(input);return 503;
    }
    release_photo_cache();if(picture)GdipDisposeImage(picture);release_stream(stream);
    picture=image;stream=input;imageWidth=w;imageHeight=h;
    currentSlide=i;zoom=ZOOM_FIT;panX=panY=dragging=0;revision++;InvalidateRect(overlay,0,0);return 200;
}
static int drag_scene(Command *c){
    if(c->revision!=revision||showing!=A_PHOTO)return 409;
    if(c->size!=5)return 400;
    int dx=(int16_t)(c->data[1]|(unsigned)c->data[2]<<8);
    int dy=(int16_t)(c->data[3]|(unsigned)c->data[4]<<8);
    if(dx< -10000||dx>10000||dy< -10000||dy>10000)return 400;
    Rect r;GetClientRect(overlay,&r);Rect b=photo_body(r);
    panX+=dx*(b.right-b.left)/10000;panY+=dy*(b.bottom-b.top)/10000;
    photo_motion();UpdateWindow(overlay);return 200;
}
