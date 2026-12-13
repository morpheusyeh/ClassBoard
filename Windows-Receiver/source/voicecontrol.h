// 列表顺序可能随语音包或系统音色变化。远端选择需对应当前设备返回的音色键。
/* Share the same persisted selection between the local UI and authenticated controllers. */
static int store_voice(int index){
    W id[512]={0};
    if(index>=0)copy_text(id,512,chineseVoices[index].id);
    if(!planReady||!write_atomic("voice.dat",id,sizeof id))return 0;
    chosenVoice=index;
    if(voiceBox)SendMessageW(voiceBox,0x14e,index+1,0);
    return 1;
}
static void voice_key(int index,char key[20]){
    if(index<0){sprintf(key,"auto");return;}
    if(index<packedCount){sprintf(key,"p%d",index+1);return;}
    uint64_t hash=UINT64_C(14695981039346656037);
    for(const W *p=chineseVoices[index].id;*p;p++)hash=(hash^(U)*p)*UINT64_C(1099511628211);
    sprintf(key,"s%08x%08x",(U)(hash>>32),(U)hash);
}
static int remote_voices(Command *c,const char *selection){
    if(selection){
        int index=-1;
        for(;index<voiceCount;index++){
            char key[20];voice_key(index,key);
            if(!strcmp(key,selection))break;
        }
        if(index==voiceCount)return 400;
        if(!store_voice(index))return plan_error(c,503,"storage");
    }
    char key[20];voice_key(chosenVoice,key);
    /* The relay's response limit is 4095 bytes. Each entry uses at most 58. */
    char *list=malloc(4096);if(!list)return 503;
    int n=sprintf(list,"B1|voices|%s\nauto|自动选择\n",key);
    for(int i=0;i<voiceCount;i++){
        char title[512];
        if(!WideCharToMultiByte(65001,0,chineseVoices[i].title,-1,title,sizeof title,0,0))continue;
        int len=(int)strlen(title);
        if(len>39){len=39;while(((unsigned char)title[len]&0xc0)==0x80)len--;title[len]=0;}
        for(int j=0;j<len;j++)if((unsigned char)title[j]<32||title[j]=='|')title[j]=' ';
        voice_key(i,key);n+=sprintf(list+n,"%s|%s\n",key,title);
    }
    c->details=list;return 200;
}
