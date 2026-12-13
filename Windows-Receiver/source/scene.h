// 场景指令以首字节区分操作。实时讲话与图片展示各有生命周期，结束讲话时保留现有画面。
/* One-way teacher microphone output, bounded to four short PCM buffers. */
static H liveDevice;
static char liveId[17];
static OutputHeader buffers[4];
static uint64_t liveSeen;
static int exitAfter,zoom=10000;
static int panX,panY,dragging,dragX,dragY;
static Rect smaller,fit,larger;
#include "photo_render.h"
static void live_close(void){
    liveId[0]=0;
    if(!liveDevice)return;
    waveOutReset(liveDevice);
    for(int i=0;i<4;i++)if(buffers[i].data){
        waveOutUnprepareHeader(liveDevice,&buffers[i],sizeof buffers[i]);
        free(buffers[i].data);buffers[i].data=0;
    }
    waveOutClose(liveDevice);liveDevice=0;
}
// 讲话数据属于指定会话，迟到的旧音频包不能接到下一次讲话中。
static int live_pcm(unsigned char *data,int bytes){
    if(bytes<=0||bytes>32000||(bytes&1))return 400;
    for(int i=0;i<4;i++){
        OutputHeader *h=&buffers[i];
        if(h->data){
            if(!(h->flags&1))continue;
            if(waveOutUnprepareHeader(liveDevice,h,sizeof *h))return 503;
            free(h->data);h->data=0;
        }
        memset(h,0,sizeof *h);h->data=malloc(bytes);if(!h->data)return 503;
        h->size=bytes;
        for(int j=0;j<bytes;j+=2){
            int s=(int16_t)(data[j]|((U)data[j+1]<<8));s=s*(int)plan.volume/100;
            h->data[j]=(unsigned char)s;h->data[j+1]=(unsigned char)((unsigned)s>>8);
        }
        if(waveOutPrepareHeader(liveDevice,h,sizeof *h)||waveOutWrite(liveDevice,h,sizeof *h)){
            live_close();return 503;
        }
        liveSeen=GetTickCount64();return 200;
    }
    return 409;
}
static void hide_message(void);
static void set_zoom(int step){
    if(!step){panX=0;panY=0;}
    zoom=step?zoom+step*100:ZOOM_FIT;if(zoom<2500)zoom=2500;if(zoom>40000)zoom=40000;
    photo_motion();
}
/* Rotate active whiteboard photo 90 deg via GDI+ (1=CW, 3=CCW), reset pan/cache, keep revision unchanged. */
static int rotate_photo(int clockwise){
    if(showing!=A_PHOTO||!picture)return 409;
    if(GdipImageRotateFlip(picture,clockwise?1:3))return 503;
    U w=0,h=0;
    if(!GdipGetImageWidth(picture,&w)&&!GdipGetImageHeight(picture,&h)&&w&&h){
        imageWidth=w;imageHeight=h;
    }else{
        U t=imageWidth;imageWidth=imageHeight;imageHeight=t;
    }
    release_photo_cache();
    panX=0;panY=0;
    invalidate_photo();
    UpdateWindow(overlay);
    return 200;
}
static void stop_voice(int leave){
    live_close();release_playback();exitAfter=0;
    if(leave||showing==A_AUDIO||showing==A_READ)hide_message();
}
// 解析具体指令前核对正文长度。图片位移使用二进制参数，不能按字符串计算长度。
static int scene_command(Command *c){
    unsigned char *p=c->data;int n=c->size;
    if(!n)return 400;
    if(p[0]=='C'||p[0]=='E'){
        if(n<17||!liveDevice||!bytes_eq(p+1,liveId,16))return 409;
        if(p[0]=='C')return live_pcm(p+17,n-17);
        if(n!=17)return 400;
        stop_voice(exitAfter);return 200;
    }
    if(c->revision!=revision)return 409;
    if(n==1){
        if(*p=='J'){clear_slides();if(showing!=A_PHOTO)return 200;}
        if(*p=='D'||*p=='J'){
            if(picture){release_photo_cache();GdipDisposeImage(picture);picture=0;}
            if(stream){Dispatch *st=(Dispatch*)stream;st->vt->release(st);stream=0;}
            showing=A_HIDE;exitAfter=0;activeTask[0]=0;zoom=ZOOM_FIT;panX=panY=dragging=0;revision++;
            ShowWindow(overlay,0);InvalidateRect(home,0,0);return 200;
        }
        if(*p=='S'||*p=='X'){stop_voice(*p=='X');revision++;return 200;}
        if(showing!=A_PHOTO||!picture)return 409;
        if(*p=='L'||*p=='R')return rotate_photo(*p=='R');
        if(*p!='+'&&*p!='-'&&*p!='=')return 400;
        set_zoom(*p=='+'?25:*p=='-'?-25:0);return 200;
    }
    if((p[0]!='V'&&p[0]!='T'&&p[0]!='B')||(p[1]!='0'&&p[1]!='1'))return 400;
    if(p[0]=='V'||p[0]=='T'){
        unsigned char *clip=0;Command audio={0};audio.data=p+2;audio.size=n-2;
        audio.action=p[0]=='V'?A_AUDIO:A_READ;
        U style=audio.action==A_AUDIO?R_ON_PICTURE:R_KEEP_FRAME;
        if(audio.action==A_AUDIO){
            if(!valid_audio(audio.data,audio.size))return 415;
            int wavLen=0;clip=decode_audio_wav(audio.data,audio.size,&wavLen);if(!clip){receipt_start(&audio,R_FAILED,style,plan.extra+1,0,R_DECODE_ERROR);return 503;}
        }else{
            W words[601];if(!valid_task_data(A_READ,audio.data,audio.size))return 400;
            int count=MultiByteToWideChar(65001,8,(char*)audio.data,audio.size,words,600);
            if(count<=0)return 400;
            words[count]=0;clip=render_speech(words);
            if(!clip){receipt_start(&audio,R_FAILED,style,plan.extra+1,0,R_VOICE_ERROR);sprintf(c->result,"voice");return 503;}
            if(c->cloudLease&&GetTickCount64()>=c->deadline){free(clip);return 409;}
        }
        live_close();release_playback();sound=clip;
        if(!start_playback()){receipt_start(&audio,R_FAILED,style,plan.extra+1,sound,R_AUDIO_ERROR);release_playback();exitAfter=0;return 503;}
        remaining=plan.extra;playbackReceipt=receipt_start(&audio,R_PLAYING,style,plan.extra+1,sound,R_NO_ERROR);
    }else{
        if(n!=18||!task_id((char*)p+2))return 400;
        live_close();release_playback();
        unsigned char pcm[18]={1,0,1,0,0x80,0x3e,0,0,0,0x7d,0,0,2,0,16,0,0,0};
        H device=0;if(waveOutOpen(&device,0xffffffffu,pcm,0,0,0)){exitAfter=0;return 503;}
        liveDevice=device;memcpy(liveId,p+2,17);liveSeen=GetTickCount64();
    }
    activeTask[0]=0;exitAfter=p[1]=='1';revision++;return 200;
}
static void scene_tick(void){
    expire_uploads(GetTickCount64());
    poll_local_files();
    if(liveDevice&&GetTickCount64()-liveSeen>5000)stop_voice(exitAfter);
    if(exitAfter&&!remaining&&output_finished())stop_voice(1);
}
