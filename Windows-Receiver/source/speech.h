// 系统语音对象通过自动化接口访问。音色列表和实际播报需使用相同的标识，不能仅保存列表位置。
/* Synthesize speech to PCM before starting the same speaker path used for voice messages. */
extern L VariantClear(Variant *);
extern U SafeArrayGetDim(void *);
extern L SafeArrayGetLBound(void *,U,L *);
extern L SafeArrayGetUBound(void *,U,L *);
extern L SafeArrayAccessData(void *,void **);
extern L SafeArrayUnaccessData(void *);
enum { V_I4=3,V_BSTR=8,V_DISPATCH=9,V_BOOL=11,V_BYTES=0x2011 };
enum { METHOD=1,GET=2,PUT=4,PUTREF=8 };
static const W *speechProblem=L"请检查 Windows 语音组件。";
static Dispatch *automation(const W *name){
    Guid cls;Dispatch *obj=0;
    if(comReady&&CLSIDFromProgID(name,&cls)>=0&&CoCreateInstance(&cls,0,1,&dispatchGuid,(void**)&obj)>=0)return obj;
    return 0;
}
static int member(Dispatch *obj,W *name,unsigned short how,Variant *args,U n,Variant *out){
    L id,named=-3;int put=how==PUT||how==PUTREF;
    DispParams p={args,put?&named:0,n,(U)put};
    return obj&&obj->vt->ids(obj,&emptyGuid,&name,1,0x400,&id)>=0&&
           obj->vt->invoke(obj,id,&emptyGuid,0x400,how,&p,out,0,0)>=0;
}
static Dispatch *object_member(Dispatch *obj,W *name,unsigned short how,Variant *args,U n){
    Variant v={0};if(member(obj,name,how,args,n,&v)&&v.vt==V_DISPATCH)return v.u.p;
    VariantClear(&v);return 0;
}
static void release_object(Dispatch *obj){if(obj)obj->vt->release(obj);}
static int put_number(Dispatch *obj,W *name,int vt,L value){
    Variant v={0};v.vt=vt;v.u.number=value;return member(obj,name,PUT,&v,1,0);
}
static int put_object(Dispatch *obj,W *name,Dispatch *value){
    Variant v={0};v.vt=V_DISPATCH;v.u.p=value;return member(obj,name,PUTREF,&v,1,0)||member(obj,name,PUT,&v,1,0);
}
static int has_han(const W *s){
    for(;*s;s++)if((*s>=0x3400&&*s<=0x9fff)||(*s>=0xf900&&*s<=0xfaff)||
        (*s>=0xd840&&*s<=0xd88f))return 1;
    return 0;
}
static Dispatch *first_voice(Dispatch *items){
    Variant index={0},count={0};index.vt=V_I4;
    int has=member(items,L"Count",GET,0,0,&count)&&count.vt==V_I4&&count.u.number>0;
    VariantClear(&count);
    return has?object_member(items,L"Item",METHOD|GET,&index,1):0;
}
static Dispatch *voice_items(Dispatch *speaker,Dispatch *category,const W *language){
    Variant args[2]={0};args[0].vt=args[1].vt=V_BSTR;
    args[0].u.str=SysAllocString(L"");args[1].u.str=SysAllocString((W*)language);
    Dispatch *items=args[0].u.str&&args[1].u.str?
        object_member(category?category:speaker,category?L"EnumerateTokens":L"GetVoices",METHOD,args,2):0;
    SysFreeString(args[0].u.str);SysFreeString(args[1].u.str);
    return items;
}
static int select_voice(Dispatch *speaker,Dispatch *category,const W *language){
    Dispatch *items=voice_items(speaker,category,language);
    Dispatch *token=items?first_voice(items):0;
    int ok=token&&put_object(speaker,L"Voice",token);release_object(token);release_object(items);return ok;
}
static const W *language_filter(int chinese,int i){
    if(!chinese)return i?L"Language=809":L"Language=409";
    if(i==0)return L"Language=804";
    if(i==1)return L"Language=1004";
    return i==2?L"Language=404":L"Language=C04";
}
static Dispatch *onecore_category(void){
    Dispatch *cat=automation(L"SAPI.SpObjectTokenCategory");
    Variant args[2]={0};args[0].vt=V_BOOL;args[1].vt=V_BSTR;
    args[1].u.str=SysAllocString(L"HKEY_LOCAL_MACHINE\\SOFTWARE\\Microsoft\\Speech_OneCore\\Voices");
    int ok=cat&&args[1].u.str&&member(cat,L"SetId",METHOD,args,2,0);
    SysFreeString(args[1].u.str);
    if(!ok){release_object(cat);return 0;}
    return cat;
}
/* Token IDs are stable across enumeration order changes. */
#define VOICE_LIMIT 64
typedef struct {W id[512],title[128];Dispatch *token;} VoiceChoice;
static VoiceChoice chineseVoices[VOICE_LIMIT];
static int voiceCount,chosenVoice=-1;
extern int lstrcmpiW(const W *,const W *);
static int copy_text(W *dest,int capacity,const W *src){
    if(!src||!*src)return 0;
    int n=0;while(src[n]&&n<capacity-1){dest[n]=src[n];n++;}
    dest[n]=0;return !src[n];
}
static void write32(unsigned char *,U);
#include "voicepack.h"
static int has_text_ci(const W *haystack,const W *needle){
    if(!haystack||!needle||!*needle)return 0;
    for(;*haystack;haystack++){
        const W *a=haystack,*b=needle;
        while(*a&&*b){
            W ca=*a,cb=*b;
            if(ca>=L'A'&&ca<=L'Z')ca+=32;
            if(cb>=L'A'&&cb<=L'Z')cb+=32;
            if(ca!=cb)break;
            a++;b++;
        }
        if(!*b)return 1;
    }
    return 0;
}
/* 枚举系统中文音色；Microsoft 系列仅保留 Huihui Desktop，其余自带语音包与非微软音色保持不变。 */
static void enumerate_chinese(Dispatch *speaker,Dispatch *category,const W *language){
    Dispatch *items=voice_items(speaker,category,language);
    Variant count={0};
    if(member(items,L"Count",GET,0,0,&count)&&count.vt==V_I4){
        for(int i=0;i<count.u.number&&voiceCount<VOICE_LIMIT;i++){
            Variant index={0},id={0},desc={0};index.vt=V_I4;index.u.number=i;
            Dispatch *token=object_member(items,L"Item",METHOD|GET,&index,1);
            VoiceChoice *next=&chineseVoices[voiceCount];
            if(member(token,L"Id",GET,0,0,&id)&&id.vt==V_BSTR&&copy_text(next->id,512,id.u.str)){
                int duplicate=0;
                for(int j=0;j<voiceCount;j++)if(!lstrcmpiW(next->id,chineseVoices[j].id))duplicate=1;
                if(!duplicate&&member(token,L"GetDescription",METHOD,0,0,&desc)&&desc.vt==V_BSTR&&desc.u.str&&*desc.u.str){
                    int allowed=!has_text_ci(desc.u.str,L"microsoft")||has_text_ci(desc.u.str,L"huihui desktop");
                    if(allowed){
                        copy_text(next->title,128,desc.u.str);next->token=token;token=0;voiceCount++;
                    }
                }
            }
            release_object(token);VariantClear(&desc);VariantClear(&id);
        }
    }
    VariantClear(&count);release_object(items);
}
static void load_voice_choices(void){
    load_pack();
    Dispatch *speaker=automation(L"SAPI.SpVoice"),*cat=onecore_category();
    if(speaker)for(int i=0;i<4;i++)enumerate_chinese(speaker,0,language_filter(1,i));
    if(cat)for(int i=0;i<4;i++)enumerate_chinese(speaker,cat,language_filter(1,i));
    release_object(cat);release_object(speaker);
}

static int select_language(Dispatch *speaker,int chinese){
    if(chinese&&chosenVoice>=packedCount&&put_object(speaker,L"Voice",chineseVoices[chosenVoice].token))return 1;
    int n=chinese?4:2;
    for(int i=0;i<n;i++)if(select_voice(speaker,0,language_filter(chinese,i)))return 1;
    Dispatch *cat=onecore_category();int found=0;
    if(cat)for(int i=0;i<n&&!found;i++)found=select_voice(speaker,cat,language_filter(chinese,i));
    release_object(cat);return found||!chinese;
}
static void write32(unsigned char *p,U v){p[0]=(unsigned char)v;p[1]=(unsigned char)(v>>8);p[2]=(unsigned char)(v>>16);p[3]=(unsigned char)(v>>24);}
static unsigned char *pcm_wave(Variant *raw){
    if(raw->vt!=V_BYTES||!raw->u.p||SafeArrayGetDim(raw->u.p)!=1)return 0;
    L lo=0,hi=-1;if(SafeArrayGetLBound(raw->u.p,1,&lo)<0||SafeArrayGetUBound(raw->u.p,1,&hi)<0)return 0;
    int64_t size=(int64_t)hi-lo+1;if(size<32||size>32*1024*1024||(size&1))return 0;
    unsigned char *pcm=0,*wav=0;
    if(SafeArrayAccessData(raw->u.p,(void**)&pcm)<0)return 0;
    int audible=0;
    for(int i=0;i<size;i+=2){
        int sample=(int16_t)((U)pcm[i]|((U)pcm[i+1]<<8));
        if(sample>16||sample< -16){if(++audible>=8)break;}
    }
    if(audible>=8&&(wav=malloc((size_t)size+44))){
        memcpy(wav,"RIFF",4);write32(wav+4,(U)size+36);memcpy(wav+8,"WAVEfmt ",8);write32(wav+16,16);
        write32(wav+20,0x10001);write32(wav+24,22050);write32(wav+28,44100);write32(wav+32,0x00100002);
        memcpy(wav+36,"data",4);write32(wav+40,(U)size);memcpy(wav+44,pcm,(size_t)size);
    }
    SafeArrayUnaccessData(raw->u.p);return wav;
}
static unsigned char *render_speech(const W *text){
    if(packedCount&&chosenVoice<packedCount&&has_han(text)){
        /* This model is Mandarin only. Preserve Latin words through the system voice. */
        int latin=0;
        for(const W *p=text;*p;p++)if((*p>='a'&&*p<='z')||(*p>='A'&&*p<='Z')){latin=1;break;}
        if(!latin){
            unsigned char *audio=packed_wave(text,chosenVoice<0?0:chosenVoice,speech_rate());
            if(audio||chosenVoice>=0){
                speechProblem=L"离线音色未能生成声音。请尝试另一种音色或检查 Voices 文件夹。";
                return audio;
            }
        }
    }
    unsigned char *wav=0;Variant raw={0},args[2]={0},timeout={0},done={0};
    Dispatch *speaker=automation(L"SAPI.SpVoice"),*mem=0,*fmt=0;
    speechProblem=L"无法使用 Windows 桌面语音组件，请检查系统语音功能。";
    if(!speaker)goto finish;
    if(!select_language(speaker,has_han(text))){
        speechProblem=L"没有找到可用的中文朗读声音。请在 Windows 设置中添加中文（简体）的文本转语音功能，再点测试。";goto finish;
    }
    int rate=speech_rate();
    if(rate&&!put_number(speaker,L"Rate",V_I4,rate)){
        speechProblem=L"语音引擎不支持所选朗读速度，请尝试标准速度。";goto finish;
    }
    mem=automation(L"SAPI.SpMemoryStream");fmt=automation(L"SAPI.SpAudioFormat");
    /* SAFT22kHz16BitMono = 22. Set the stream format before attaching the output. */
    if(!mem||!fmt||!put_number(fmt,L"Type",V_I4,22)||!put_object(mem,L"Format",fmt)||
       !put_number(speaker,L"AllowAudioOutputFormatChangesOnNextSet",V_BOOL,0)||
       !put_object(speaker,L"AudioOutputStream",mem)||!put_number(speaker,L"Volume",V_I4,100))goto finish;
    args[0].vt=V_I4;args[0].u.number=17;args[1].vt=V_BSTR;args[1].u.str=SysAllocString((W*)text);
    timeout.vt=V_I4;timeout.u.number=4500;
    if(!args[1].u.str||!member(speaker,L"Speak",METHOD,args,2,0)||!member(speaker,L"WaitUntilDone",METHOD,&timeout,1,&done)||
       done.vt!=V_BOOL||!done.u.number){speechProblem=L"语音引擎未能及时生成声音。请试一句短句并检查已安装的语音。";goto finish;}
    if(member(mem,L"GetData",METHOD,0,0,&raw))wav=pcm_wave(&raw);
    if(!wav)speechProblem=L"语音引擎未生成可播放的声音。请核对所选语言的文本转语音功能并重试。";
finish:
    SysFreeString(args[1].u.str);VariantClear(&done);VariantClear(&raw);
    release_object(speaker);release_object(mem);release_object(fmt);return wav;
}
