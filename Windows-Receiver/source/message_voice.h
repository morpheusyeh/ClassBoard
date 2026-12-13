// 录音与语音识别分阶段执行。识别完成后更新输入框，最终发件仍由用户确认。
/* WinMM capture is restricted to the student's explicit recording session. */
typedef struct {
    uint16_t format,channels;
    U rate,bytesPerSecond;
    uint16_t align,bits,extra;
} MessageWaveFormat;
typedef struct MessageWaveBuffer {
    unsigned char *data;
    U length,recorded;
    UP user;
    U flags,loops;
    struct MessageWaveBuffer *next;
    UP reserved;
} MessageWaveBuffer;
extern int EnableWindow(H,int);
extern U waveInOpen(H *,U,const MessageWaveFormat *,UP,UP,U);
extern U waveInPrepareHeader(H,MessageWaveBuffer *,U);
extern U waveInUnprepareHeader(H,MessageWaveBuffer *,U);
extern U waveInAddBuffer(H,MessageWaveBuffer *,U);
extern U waveInStart(H);
extern U waveInReset(H);
extern U waveInClose(H);

enum {MSG_VOICE_TIMER=0x4354, MSG_VOICE_RESULT=0x8054, VOICE_SECONDS=20};
static H voiceButton,sendButton,voiceInput;
static MessageWaveBuffer voiceBuffer;
static unsigned char *voiceWave;
static U voiceRate;
static int voicePrepared,voiceDecoding,voiceRevision;

static void composer_finish_voice(int recognize){
    if(messageWindow)KillTimer(messageWindow,MSG_VOICE_TIMER);
    if(!voiceInput)return;
    waveInReset(voiceInput);
    if(voicePrepared)waveInUnprepareHeader(voiceInput,&voiceBuffer,sizeof voiceBuffer);
    waveInClose(voiceInput);
    voiceInput=0;
    voicePrepared=0;
    if(voiceButton)SetWindowTextW(voiceButton,L"语音转文字");
    U bytes=voiceBuffer.recorded&~1U;
    if(recognize&&bytes>=voiceRate/2){
        memcpy(voiceWave,"RIFF",4);write32(voiceWave+4,36+bytes);
        memcpy(voiceWave+8,"WAVEfmt ",8);write32(voiceWave+16,16);
        write32(voiceWave+20,0x10001);write32(voiceWave+24,voiceRate);
        write32(voiceWave+28,voiceRate*2);write32(voiceWave+32,0x00100002);
        memcpy(voiceWave+36,"data",4);write32(voiceWave+40,bytes);
        voiceDecoding=asr_submit(voiceWave,44+bytes,home,MSG_VOICE_RESULT,++voiceRevision);
        composer_status(voiceDecoding?L"正在离线识别…":L"识别暂时不可用，请重试。",!voiceDecoding);
    }else if(recognize){
        composer_status(L"录音太短，请重试。",1);
    }
    if(voiceButton)EnableWindow(voiceButton,!voiceDecoding);
    if(sendButton)EnableWindow(sendButton,!voiceDecoding);
    free(voiceWave);voiceWave=0;
}

static void composer_toggle_voice(void){
    if(voiceInput){composer_finish_voice(1);return;}
    if(voiceDecoding)return;
    if(__atomic_load_n(&asrInFlight,__ATOMIC_SEQ_CST)){
        composer_status(L"语音识别正在忙，请稍后再试。",1);return;
    }
    if(GetWindowTextLengthW(composerEdit)>=300){composer_status(L"输入框已满，请先删减文字。",1);return;}
    if(!asr_find_model()){composer_status(L"请教师先在主界面安装语音模型。",1);return;}
    const U rates[]={16000,48000,44100};
    U code=1;
    for(unsigned i=0;i<sizeof rates/sizeof rates[0];i++){
        voiceRate=rates[i];
        MessageWaveFormat format={1,1,voiceRate,voiceRate*2,2,16,0};
        code=waveInOpen(&voiceInput,(U)-1,&format,0,0,0);
        if(!code)break;
    }
    if(code){voiceInput=0;composer_status(L"无法打开麦克风，请检查系统设置。",1);return;}
    U capacity=voiceRate*2*VOICE_SECONDS;
    voiceWave=malloc(44+capacity);
    if(voiceWave){
        voiceBuffer=(MessageWaveBuffer){.data=voiceWave+44,.length=capacity};
        voicePrepared=waveInPrepareHeader(voiceInput,&voiceBuffer,sizeof voiceBuffer)==0;
        if(voicePrepared&&!waveInAddBuffer(voiceInput,&voiceBuffer,sizeof voiceBuffer)&&
           !waveInStart(voiceInput)&&SetTimer(messageWindow,MSG_VOICE_TIMER,100,0)){
            SetWindowTextW(voiceButton,L"结束录音");
            EnableWindow(sendButton,0);
            composer_status(L"录音中，结束后转文字（最多 20 秒）。",0);
            return;
        }
    }
    composer_finish_voice(0);
    composer_status(L"无法开始录音，请重试。",1);
}

static void composer_voice_result(int revision,W *text){
    if(!voiceDecoding||revision!=voiceRevision){free(text);return;}
    voiceDecoding=0;
    EnableWindow(voiceButton,1);
    EnableWindow(sendButton,1);
    if(!text||!text[0])composer_status(L"没有识别到文字，请检查麦克风或语音模型。",1);
    else{
        int end=GetWindowTextLengthW(composerEdit);
        W addition[301];
        int space=end>0,limit=300-end;
        int n=0;
        if(space&&limit>1)addition[n++]=L' ';
        int i=0;
        while(n<limit&&text[i])addition[n++]=text[i++];
        if(n&&addition[n-1]>=0xd800&&addition[n-1]<=0xdbff)n--;
        if(n>0){
            addition[n]=0;
            SendMessageW(composerEdit,0xb1,end,end);
            SendMessageW(composerEdit,0xc2,1,(IP)addition);
            SetFocus(composerEdit);
        }
        composer_status(text[i]||!n?L"已达到 300 字限制，请检查草稿。":L"已转成文字，请确认后发送。",0);
    }
    free(text);
}
