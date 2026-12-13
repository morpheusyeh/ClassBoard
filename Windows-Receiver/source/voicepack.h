// 离线合成需要模型、词表和运行库配套。卸载时先释放引擎对象，再卸载其依赖的动态库。
/* Optional offline Mandarin engine. All files are resolved beside the board exe. */
#include "sherpa-c-api.h"
extern U GetModuleFileNameW(H,W *,U);
extern U GetFileAttributesW(const W *);
extern H LoadLibraryExW(const W *,H,U);
extern void *GetProcAddress(H,const char *);
extern int FreeLibrary(H);
extern int WideCharToMultiByte(U,U,const W *,int,char *,int,const char *,int *);

static H voiceLibrary;
static const SherpaOnnxOfflineTts *voiceEngine;
static const SherpaOnnxOfflineTts *(*openVoice)(const SherpaOnnxOfflineTtsConfig *);
static const SherpaOnnxGeneratedAudio *(*generateVoice)(const SherpaOnnxOfflineTts *,const char *,int32_t,float);
static void (*freeVoiceAudio)(const SherpaOnnxGeneratedAudio *);
static int32_t (*speakerCount)(const SherpaOnnxOfflineTts *);
static void (*closeVoice)(const SherpaOnnxOfflineTts *);
static const int speakerIds[]={0,10,21,41,66,99};
static const W *const packTitles[]={L"离线普通话 01",L"离线普通话 02",L"离线普通话 03",
                                   L"离线普通话 04",L"离线普通话 05",L"离线普通话 06"};
#define PACK_COUNT ((int)(sizeof speakerIds / sizeof speakerIds[0]))
static int packedCount;
static W packPath[2048];
static int packBase;
static char modelFiles[6][6144],normalization[18432];

static int pack_file(const W *name,char *utf8,int capacity){
    if(!copy_text(packPath+packBase,2048-packBase,name))return 0;
    U attr=GetFileAttributesW(packPath);
    return attr!=(U)-1&&!(attr&16)&&(!utf8||WideCharToMultiByte(65001,0,packPath,-1,utf8,capacity,0,0)>0);
}
static void unload_pack(void){
    if(voiceEngine)closeVoice(voiceEngine);
    voiceEngine=0;
    if(voiceLibrary)FreeLibrary(voiceLibrary);
    voiceLibrary=0;
}
static void load_pack(void){
    U n=GetModuleFileNameW(0,packPath,2048);
    if(!n||n>=2048)return;
    while(n&&packPath[n-1]!='\\')n--;
    if(!n||!copy_text(packPath+n,2048-n,L"Voices\\"))return;
    packBase=(int)n+7;
    const W *names[]={L"model.onnx",L"tokens.txt",L"lexicon.txt",L"phone.fst",L"date.fst",L"number.fst"};
    for(int i=0;i<6;i++)if(!pack_file(names[i],modelFiles[i],sizeof modelFiles[i]))return;
    if(!pack_file(L"sherpa-onnx-c-api.dll",0,0))return;
    /* Search for dependencies in the voice folder and System32 only. */
    voiceLibrary=LoadLibraryExW(packPath,0,0x900);
    if(!voiceLibrary)return;
    openVoice=GetProcAddress(voiceLibrary,"SherpaOnnxCreateOfflineTts");
    closeVoice=GetProcAddress(voiceLibrary,"SherpaOnnxDestroyOfflineTts");
    speakerCount=GetProcAddress(voiceLibrary,"SherpaOnnxOfflineTtsNumSpeakers");
    generateVoice=GetProcAddress(voiceLibrary,"SherpaOnnxOfflineTtsGenerate");
    freeVoiceAudio=GetProcAddress(voiceLibrary,"SherpaOnnxDestroyOfflineTtsGeneratedAudio");
    if(!openVoice||!closeVoice||!speakerCount||!generateVoice||!freeVoiceAudio){unload_pack();return;}
    SherpaOnnxOfflineTtsConfig cfg={0};
    cfg.model.num_threads=2;cfg.model.provider="cpu";
    cfg.model.vits.model=modelFiles[0];cfg.model.vits.tokens=modelFiles[1];cfg.model.vits.lexicon=modelFiles[2];
    /* sherpa separates rule filenames with a comma. */
    if(!strchr(modelFiles[3],',')){
        sprintf(normalization,"%s,%s,%s",modelFiles[3],modelFiles[4],modelFiles[5]);
        cfg.rule_fsts=normalization;
    }
    voiceEngine=openVoice(&cfg);
    if(!voiceEngine||speakerCount(voiceEngine)<=speakerIds[PACK_COUNT-1]){unload_pack();return;}
    for(int i=0;i<PACK_COUNT;i++){
        VoiceChoice *choice=&chineseVoices[voiceCount++];
        char id[48];sprintf(id,"aishell3:%d",speakerIds[i]);wide(id,choice->id,512);
        copy_text(choice->title,128,packTitles[i]);
    }
    packedCount=PACK_COUNT;
}
static unsigned char *packed_wave(const W *text,int selection,int rate){
    char utf8[4096];
    if(!WideCharToMultiByte(65001,0,text,-1,utf8,sizeof utf8,0,0))return 0;
    const float speeds[]={0.75f,0.88f,1.0f,1.13f,1.28f};
    const SherpaOnnxGeneratedAudio *a=generateVoice(voiceEngine,utf8,speakerIds[selection],speeds[(rate+4)/2]);
    unsigned char *wav=0;
    if(a&&a->samples&&a->sample_rate>=8000&&a->sample_rate<=96000&&a->n>0&&a->n<=16*1024*1024){
        U bytes=(U)a->n*2;wav=malloc(44+bytes);
        if(wav){
            memcpy(wav,"RIFF",4);write32(wav+4,36+bytes);memcpy(wav+8,"WAVEfmt ",8);write32(wav+16,16);
            write32(wav+20,0x10001);write32(wav+24,(U)a->sample_rate);write32(wav+28,(U)a->sample_rate*2);
            write32(wav+32,0x00100002);memcpy(wav+36,"data",4);write32(wav+40,bytes);
            U audible=0;
            for(int i=0;i<a->n;i++){
                float f=a->samples[i];
                int s=!(f==f)?0:f>=1?32767:f<=-1?-32768:(int)(f*32767);
                wav[44+2*i]=(unsigned char)s;wav[45+2*i]=(unsigned char)((unsigned)s>>8);
                if(s>16||s< -16)audible++;
            }
            if(audible<8){free(wav);wav=0;}
        }
    }
    if(a)freeVoiceAudio(a);
    return wav;
}
