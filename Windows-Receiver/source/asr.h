// 离线识别模型按需加载。录音解析和模型推理放到工作线程，结果返回发件窗口后再写入草稿。
/* Optional offline Mandarin ASR on the Windows whiteboard using sherpa-onnx-c-api.dll. */
extern int PostMessageW(H,U,UP,IP);
static int asr_tag_eq(const unsigned char *p,const char *t){return p[0]==(unsigned char)t[0]&&p[1]==(unsigned char)t[1]&&p[2]==(unsigned char)t[2]&&p[3]==(unsigned char)t[3];}
static H asrOwnLibrary;
static const SherpaOnnxOfflineRecognizer *asrEngine;
static const SherpaOnnxOfflineRecognizer *(*asrCreate)(const SherpaOnnxOfflineRecognizerConfig *);
static void (*asrDestroy)(const SherpaOnnxOfflineRecognizer *);
static const SherpaOnnxOfflineStream *(*asrCreateStream)(const SherpaOnnxOfflineRecognizer *);
static void (*asrDestroyStream)(const SherpaOnnxOfflineStream *);
static void (*asrAcceptWave)(const SherpaOnnxOfflineStream *,int32_t,const float *,int32_t);
static void (*asrDecode)(const SherpaOnnxOfflineRecognizer *,const SherpaOnnxOfflineStream *);
static const SherpaOnnxOfflineRecognizerResult *(*asrGetResult)(const SherpaOnnxOfflineStream *);
static void (*asrDestroyResult)(const SherpaOnnxOfflineRecognizerResult *);

static int asrChecked,asrReady,asrIsParaformer;
static char asrModelUtf8[6144],asrTokensUtf8[6144];
static volatile L asrInFlight;
static H asrThread;
static int audioCaptionState; /* 0=none/no model, 1=recognizing, 2=ready */

static int asr_probe_file(const W *dir,const W *name,char *utf8,int cap){
    W full[2048];
    int n=0;while(dir[n]&&n<1900){full[n]=dir[n];n++;}
    if(!copy_text(full+n,2048-n,name))return 0;
    U attr=GetFileAttributesW(full);
    return attr!=(U)-1&&!(attr&16)&&(!utf8||WideCharToMultiByte(65001,0,full,-1,utf8,cap,0,0)>0);
}
static int asr_find_model(void){
    if(asrChecked)return asrModelUtf8[0]!=0&&asrTokensUtf8[0]!=0;
    asrChecked=1;
    W exeDir[2048];U n=GetModuleFileNameW(0,exeDir,2048);
    if(!n||n>=2048)return 0;
    while(n&&exeDir[n-1]!='\\')n--;
    if(!n)return 0;
    exeDir[n]=0;
    const W *subs[]={L"Voices\\ASR\\",L"ASR\\"};
    const W *models[]={L"sensevoice.onnx",L"model.int8.onnx",L"model.onnx",L"paraformer.onnx"};
    for(int d=0;d<2;d++){
        W dir[2048];
        if(!copy_text(dir,2048,exeDir)||!copy_text(dir+n,2048-n,subs[d]))continue;
        if(!asr_probe_file(dir,L"tokens.txt",asrTokensUtf8,sizeof asrTokensUtf8))continue;
        for(int m=0;m<4;m++){
            if(asr_probe_file(dir,models[m],asrModelUtf8,sizeof asrModelUtf8)){
                asrIsParaformer=(m==3);
                return 1;
            }
        }
    }
    asrModelUtf8[0]=0;asrTokensUtf8[0]=0;
    return 0;
}
static int asr_ensure_engine(void){
    if(asrReady)return asrEngine!=0;
    asrReady=1;
    if(!asr_find_model())return 0;
    H lib=voiceLibrary;
    if(!lib){
        W dllPath[2048];U n=GetModuleFileNameW(0,dllPath,2048);
        if(!n||n>=2048)return 0;
        while(n&&dllPath[n-1]!='\\')n--;
        if(!n||!copy_text(dllPath+n,2048-n,L"Voices\\sherpa-onnx-c-api.dll"))return 0;
        lib=LoadLibraryExW(dllPath,0,0x900);
        if(!lib)return 0;
        asrOwnLibrary=lib;
    }
    asrCreate=GetProcAddress(lib,"SherpaOnnxCreateOfflineRecognizer");
    asrDestroy=GetProcAddress(lib,"SherpaOnnxDestroyOfflineRecognizer");
    asrCreateStream=GetProcAddress(lib,"SherpaOnnxCreateOfflineStream");
    asrDestroyStream=GetProcAddress(lib,"SherpaOnnxDestroyOfflineStream");
    asrAcceptWave=GetProcAddress(lib,"SherpaOnnxAcceptWaveformOffline");
    asrDecode=GetProcAddress(lib,"SherpaOnnxDecodeOfflineStream");
    asrGetResult=GetProcAddress(lib,"SherpaOnnxGetOfflineStreamResult");
    asrDestroyResult=GetProcAddress(lib,"SherpaOnnxDestroyOfflineRecognizerResult");
    if(!asrCreate||!asrDestroy||!asrCreateStream||!asrDestroyStream||!asrAcceptWave||!asrDecode||!asrGetResult||!asrDestroyResult)return 0;
    SherpaOnnxOfflineRecognizerConfig cfg={0};
    cfg.feat_config.sample_rate=16000;
    cfg.feat_config.feature_dim=80;
    cfg.model_config.tokens=asrTokensUtf8;
    cfg.model_config.num_threads=2;
    cfg.model_config.provider="cpu";
    cfg.decoding_method="greedy_search";
    if(asrIsParaformer){
        cfg.model_config.paraformer.model=asrModelUtf8;
    }else{
        cfg.model_config.sense_voice.model=asrModelUtf8;
        cfg.model_config.sense_voice.language="zh";
        cfg.model_config.sense_voice.use_itn=1;
    }
    asrEngine=asrCreate(&cfg);
    return asrEngine!=0;
}
static void unload_asr(void){
    if(asrEngine&&asrDestroy)asrDestroy(asrEngine);
    asrEngine=0;
    if(asrOwnLibrary)FreeLibrary(asrOwnLibrary);
    asrOwnLibrary=0;
}
static void asr_reload(void){
    if(__atomic_load_n(&asrInFlight,__ATOMIC_SEQ_CST))return;
    unload_asr();
    asrChecked=0;asrReady=0;asrIsParaformer=0;
    asrModelUtf8[0]=0;asrTokensUtf8[0]=0;
    asr_find_model();
}
// 音频文件可能包含附加区块，取样前须核对格式和实际数据范围。
static float *asr_parse_wav(const unsigned char *wav,int size,int *outRate,int *outSamples){
    if(size<44||!asr_tag_eq(wav,"RIFF")||!asr_tag_eq(wav+8,"WAVE"))return 0;
    int fmt=0,ch=0,rate=0,bits=0;
    const unsigned char *pcm=0;int pcmBytes=0;
    int pos=12;
    while(pos+8<=size){
        U len=(U)wav[pos+4]|((U)wav[pos+5]<<8)|((U)wav[pos+6]<<16)|((U)wav[pos+7]<<24);
        int dataPos=pos+8;
        if(len>(U)(size-dataPos))break;
        if(asr_tag_eq(wav+pos,"fmt ")&&len>=16){
            fmt=wav[dataPos]|(wav[dataPos+1]<<8);
            ch=wav[dataPos+2]|(wav[dataPos+3]<<8);
            rate=(int)((U)wav[dataPos+4]|((U)wav[dataPos+5]<<8)|((U)wav[dataPos+6]<<16)|((U)wav[dataPos+7]<<24));
            bits=wav[dataPos+14]|(wav[dataPos+15]<<8);
        }else if(asr_tag_eq(wav+pos,"data")){
            pcm=wav+dataPos;pcmBytes=(int)len;
        }
        pos=dataPos+(int)len+((len&1)?1:0);
    }
    if(fmt!=1||bits!=16||(ch!=1&&ch!=2)||rate<8000||rate>96000||!pcm||pcmBytes<ch*2)return 0;
    int frames=pcmBytes/(ch*2);
    if(frames>rate*125)frames=rate*125; /* cap at 125s */
    float *samples=malloc((size_t)frames*sizeof(float));
    if(!samples)return 0;
    for(int i=0;i<frames;i++){
        int off=i*ch*2;
        int16_t s0=(int16_t)(pcm[off]|(pcm[off+1]<<8));
        if(ch==2){
            int16_t s1=(int16_t)(pcm[off+2]|(pcm[off+3]<<8));
            samples[i]=((float)s0+(float)s1)/65536.0f;
        }else{
            samples[i]=(float)s0/32768.0f;
        }
    }
    *outRate=rate;*outSamples=frames;
    return samples;
}
typedef struct { unsigned char *wav; int size; int rev; H target; U event; } AsrJob;
static U asr_worker(void *arg){
    AsrJob *job=(AsrJob *)arg;
    W *wideOut=0;
    if(asr_ensure_engine()&&job->wav&&job->size>=44){
        int rate=0,count=0;
        float *samples=asr_parse_wav(job->wav,job->size,&rate,&count);
        if(samples){
            const SherpaOnnxOfflineStream *st=asrCreateStream(asrEngine);
            if(st){
                asrAcceptWave(st,rate,samples,count);
                asrDecode(asrEngine,st);
                const SherpaOnnxOfflineRecognizerResult *res=asrGetResult(st);
                if(res&&res->text){
                    const char *p=res->text;
                    while(*p==' '||*p=='\t'||*p=='\r'||*p=='\n')p++;
                    int len=(int)strlen(p);
                    while(len>0&&(p[len-1]==' '||p[len-1]=='\t'||p[len-1]=='\r'||p[len-1]=='\n'))len--;
                    if(len>0){
                        wideOut=malloc(604*sizeof(W));
                        if(wideOut){
                            int wn=MultiByteToWideChar(65001,0,p,len,wideOut,600);
                            if(wn>0)wideOut[wn]=0;else{free(wideOut);wideOut=0;}
                        }
                    }
                }
                if(res)asrDestroyResult(res);
                asrDestroyStream(st);
            }
            free(samples);
        }
    }
    H target=job->target;
    U event=job->event;
    int rev=job->rev;
    free(job->wav);free(job);
    if(!PostMessageW(target,event,(UP)rev,(IP)wideOut))free(wideOut);
    __atomic_store_n(&asrInFlight,0,__ATOMIC_SEQ_CST);
    return 0;
}
static int asr_submit(const unsigned char *wav,int size,H target,U event,int rev){
    if(!asr_find_model()||size<44||size>44+24000*2*180)return 0;
    if(__atomic_exchange_n(&asrInFlight,1,__ATOMIC_SEQ_CST)!=0)return 0;
    if(asrThread){CloseHandle(asrThread);asrThread=0;}
    AsrJob *job=malloc(sizeof *job);
    unsigned char *copy=job?malloc((size_t)size):0;
    if(!job||!copy){free(copy);free(job);__atomic_store_n(&asrInFlight,0,__ATOMIC_SEQ_CST);return 0;}
    memcpy(copy,wav,(size_t)size);
    *job=(AsrJob){copy,size,rev,target,event};
    asrThread=CreateThread(0,0,asr_worker,job,0,0);
    if(!asrThread){free(copy);free(job);__atomic_store_n(&asrInFlight,0,__ATOMIC_SEQ_CST);return 0;}
    return 1;
}
static void asr_start_async(const unsigned char *wav,int size,int rev){
    message[0]=0;
    audioCaptionState=asr_submit(wav,size,home,APP_ASR,rev);
}
