// 插播通知有自己的播放设备和记录编号，结算时不能把普通播放标记为已结束。
/* Keep the prior presentation intact. Only its waveOut stream is paused. */
extern U waveOutPause(H);
extern U waveOutRestart(H);
extern U waveOutGetNumDevs(void);
extern U waveOutGetVolume(H,U *);
extern U waveOutMessage(H,U,UP,UP);
extern U waveOutGetDevCapsW(UP,void *,U);
static H noticeDevice;
static OutputHeader noticeHeader;
static unsigned char *noticeSound;
static uint64_t pauseBegan;
static void finish_notice(void){
    if(!noticeDevice)return;
    receipt_finish(&noticeReceipt,(noticeHeader.flags&1)?R_DONE:R_STOPPED,R_NO_ERROR);
    waveOutReset(noticeDevice);waveOutUnprepareHeader(noticeDevice,&noticeHeader,sizeof noticeHeader);
    waveOutClose(noticeDevice);noticeDevice=0;free(noticeSound);noticeSound=0;
    if(outputDevice&&!output_finished()&&waveOutRestart(outputDevice))receipt_finish(&playbackReceipt,R_FAILED,R_AUDIO_ERROR);
    if(activeTask[0])taskEnd+=GetTickCount64()-pauseBegan;
}
static int interrupt_read(Command *c){
    int size=c->size-1;
    if(size<=0||!valid_task_data(A_READ,c->data+1,(U)size))return 400;
    if(noticeDevice||liveDevice||c->revision!=revision)return 409;
    W words[601];int n=MultiByteToWideChar(65001,8,(char*)c->data+1,size,words,600);words[n]=0;
    Command spoken={.action=A_READ,.data=c->data+1,.size=size};
    unsigned char *clip=render_speech(words);
    if(!clip){receipt_start(&spoken,R_FAILED,R_INTERRUPT,1,0,R_VOICE_ERROR);return plan_error(c,503,"voice");}
    if(c->cloudLease&&GetTickCount64()>=c->deadline){free(clip);return 409;}
    U bytes=le32(clip+40);
    for(U i=44;i<44+bytes;i+=2){
        int sample=(int16_t)(clip[i]|((U)clip[i+1]<<8))*(int)plan.volume/100;
        clip[i]=(unsigned char)sample;clip[i+1]=(unsigned char)((U)sample>>8);
    }
    unsigned char format[18]={0};memcpy(format,clip+20,16);
    H dev=0;if(waveOutOpen(&dev,0xffffffffu,format,0,0,0)){receipt_start(&spoken,R_FAILED,R_INTERRUPT,1,clip,R_AUDIO_ERROR);free(clip);return plan_error(c,503,"sound");}
    if(outputDevice&&!output_finished()&&waveOutPause(outputDevice)){
        waveOutClose(dev);receipt_start(&spoken,R_FAILED,R_INTERRUPT,1,clip,R_AUDIO_ERROR);free(clip);return plan_error(c,503,"sound");
    }
    noticeSound=clip;noticeDevice=dev;pauseBegan=GetTickCount64();memset(&noticeHeader,0,sizeof noticeHeader);
    noticeHeader.data=clip+44;noticeHeader.size=bytes;
    if(waveOutPrepareHeader(dev,&noticeHeader,sizeof noticeHeader)||waveOutWrite(dev,&noticeHeader,sizeof noticeHeader)){
        receipt_start(&spoken,R_FAILED,R_INTERRUPT,1,clip,R_AUDIO_ERROR);finish_notice();return plan_error(c,503,"sound");
    }
    noticeReceipt=receipt_start(&spoken,R_PLAYING,R_INTERRUPT,1,clip,R_NO_ERROR);
    revision++;return 200;
}
typedef struct {unsigned short mid,pid;U version;W name[32];U formats;unsigned short channels,reserved;U support;} DeviceCaps;
extern int WideCharToMultiByte(U,U,const W *,int,char *,int,const char *,int *);
/* IMMDeviceEnumerator -> default multimedia output -> IAudioEndpointVolume. */
typedef struct {void **methods;} Endpoint;
static void endpoint_drop(Endpoint *p){if(p)((U(*)(Endpoint*))p->methods[2])(p);}
static void endpoint_levels(int *volume,int *mute){
    const Guid cls={0xbcde0395,0xe52f,0x467c,{0x8e,0x3d,0xc4,0x57,0x92,0x91,0x69,0x2e}};
    const Guid en={0xa95664d2,0x9614,0x4f35,{0xa7,0x46,0xde,0x8d,0xb6,0x36,0x17,0xe6}};
    const Guid ep={0x5cdf2c82,0x841e,0x4546,{0x97,0x22,0x0c,0xf7,0x40,0x78,0x22,0x9a}};
    Endpoint *enumerator=0,*device=0,*level=0;
    if(comReady&&CoCreateInstance(&cls,0,1,&en,(void**)&enumerator)>=0&&enumerator&&
       ((L(*)(Endpoint*,int,int,Endpoint**))enumerator->methods[4])(enumerator,0,1,&device)>=0&&device&&
       ((L(*)(Endpoint*,const Guid*,U,void*,Endpoint**))device->methods[3])(device,&ep,23,0,&level)>=0&&level){
        float scalar=0;int muted;
        if(((L(*)(Endpoint*,float*))level->methods[9])(level,&scalar)>=0)*volume=(int)(scalar*100+0.5f);
        if(((L(*)(Endpoint*,int*))level->methods[15])(level,&muted)>=0)*mute=!!muted;
    }
    endpoint_drop(level);endpoint_drop(device);endpoint_drop(enumerator);
}
static int diagnostics(Command *c){
    unsigned char *sample=render_speech(L"测试中文语音");int voice=sample!=0;free(sample);
    U vol=0,id=0,flags=0;int system=waveOutGetVolume((H)(UP)0xffffffffu,&vol)==0?(int)((vol&65535u)*100u/65535u):-1;
    int mute=-1;endpoint_levels(&system,&mute);
    DeviceCaps caps={0};char name[128]="";
    if(!waveOutMessage((H)(UP)0xffffffffu,0x2015,(UP)&id,(UP)&flags)&&!waveOutGetDevCapsW(id,&caps,sizeof caps))
        WideCharToMultiByte(65001,0,caps.name,-1,name,sizeof name,0,0);
    for(int i=0;name[i];i++)if(name[i]=='|'||name[i]=='\n'||name[i]=='\r')name[i]=' ';
    c->details=malloc(256);if(!c->details)return 503;
    sprintf(c->details,"D1|%u|%d|%u|%d|%s|%d",waveOutGetNumDevs(),voice,plan.volume,system,name,mute);
    return 200;
}
