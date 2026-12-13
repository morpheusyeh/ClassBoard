// 一次播放可能包含多遍音频。单遍缓冲完成不等于整条任务结束，需由重复播放逻辑结算。
/* waveOut sets WHDR_DONE when it returns the submitted PCM buffer. Check
   before any reset, because reset also returns unfinished buffers. */
typedef struct {unsigned char *data;U size,recorded;UP user;volatile U flags;U loops;void *next;UP reserved;} OutputHeader;
extern U waveOutOpen(H *,U,const void *,UP,UP,U);
extern U waveOutPrepareHeader(H,OutputHeader *,U);
extern U waveOutUnprepareHeader(H,OutputHeader *,U);
extern U waveOutWrite(H,OutputHeader *,U);
extern U waveOutReset(H);
extern U waveOutClose(H);
extern U waveOutGetPosition(H,void *,U);
static H outputDevice;
static OutputHeader outputHeader;
static U outputOffset;
static U remaining;
static int output_finished(void){return outputDevice&&(outputHeader.flags&1);}
static void check_receipt(void){if(!remaining&&output_finished())receipt_finish(&playbackReceipt,R_DONE,R_NO_ERROR);}
static void close_output(void){
    if(outputDevice){
        waveOutReset(outputDevice);waveOutUnprepareHeader(outputDevice,&outputHeader,sizeof outputHeader);
        waveOutClose(outputDevice);outputDevice=0;
    }
    free(adjustedSound);adjustedSound=0;
}
static void release_playback(void){
    check_receipt();receipt_finish(&playbackReceipt,R_STOPPED,R_NO_ERROR);remaining=0;close_output();
    free(sound);sound=0;
}
static int play_volume(U volume,U offset){
    U bytes=le32(sound+40);if(offset>=bytes)return 1;
    U left=bytes-offset;unsigned char *next=0;
    if(volume!=100){
        next=malloc(left);if(!next)return 0;
        for(U i=0;i<left;i+=2){
            int value=(int16_t)((U)sound[44+offset+i]|((U)sound[45+offset+i]<<8));
            value=value*(int)volume/100;next[i]=(unsigned char)value;next[i+1]=(unsigned char)((unsigned)value>>8);
        }
    }
    close_output();
    unsigned char format[18]={0};memcpy(format,sound+20,16);
    H device=0;if(waveOutOpen(&device,0xffffffffu,format,0,0,0)){free(next);return 0;}
    outputDevice=device;outputOffset=offset;adjustedSound=next;
    memset(&outputHeader,0,sizeof outputHeader);outputHeader.data=next?next:sound+44+offset;outputHeader.size=left;
    if(waveOutPrepareHeader(device,&outputHeader,sizeof outputHeader)||waveOutWrite(device,&outputHeader,sizeof outputHeader)){
        close_output();return 0;
    }
    return 1;
}
static void repeat_tick(void){
    if(remaining&&output_finished()){
        remaining--;
        if(!play_volume(plan.volume,0)){remaining=0;receipt_finish(&playbackReceipt,R_FAILED,R_AUDIO_ERROR);close_output();}
    }
}
static int start_playback(void){return play_volume(plan.volume,0);}
static int apply_volume(void){
    if(!outputDevice||output_finished())return 1;
    U pos[3]={4,0,0};
    if(waveOutGetPosition(outputDevice,pos,sizeof pos))return 0;
    uint64_t bytes=pos[1];
    if(pos[0]==1)bytes=bytes*le32(sound+28)/1000;
    else if(pos[0]==2)bytes*=2;
    else if(pos[0]!=4)return 0;
    bytes+=outputOffset;
    if(bytes>=le32(sound+40))return 1;
    int ok=play_volume(plan.volume,(U)bytes&~1u);
    if(!ok&&!outputDevice)receipt_finish(&playbackReceipt,R_FAILED,R_AUDIO_ERROR);
    return ok;
}
