// 图片发送期间保留事件编号以便安全重试。用户更换图片后必须重新关联发件内容。
/* Keep selected JPEG/PNG bytes as a draft. Network I/O runs off the window thread. */
#define INBOX_IMAGE_LIMIT (8u*1024u*1024u)
#define MSG_IMAGE_RESULT 0x8067
typedef struct {
    U size;H owner,instance;const W *filter;W *custom;U customSize,filterIndex;
    W *file;U fileSize;W *fileTitle;U fileTitleSize;const W *directory,*title;U flags;
    unsigned short fileOffset,extensionOffset;const W *defaultExtension;
    IP userData;void *hook;const W *templateName;void *reserved;U reservedFlags,flagsEx;
} ImageFileDialog;
_Static_assert(sizeof(ImageFileDialog)==152,"OPENFILENAMEW x64 layout");
extern int GetOpenFileNameW(ImageFileDialog *);
typedef struct {CloudClient client;H composer;int length;unsigned char payload[];} ImageUpload;
static H imageButton;
static unsigned char *draftImage;
static U draftImageSize;
static char draftImageId[33];
static int imageSending,draftImageEdited;
static const unsigned char pngSignature[]={137,80,78,71,13,10,26,10};

static void composer_clear_image(void){
    free(draftImage);draftImage=0;draftImageSize=0;draftImageEdited=0;
    if(imageButton)SetWindowTextW(imageButton,L"选择原图");
}
static int composer_new_image_id(void){
    unsigned char random[16];
    if(BCryptGenRandom(0,random,sizeof random,2)<0)return 0;
    for(unsigned i=0;i<sizeof random;i++)sprintf(draftImageId+2*i,"%02x",random[i]);
    return 1;
}
static void composer_choose_image(void){
    if(voiceInput||voiceDecoding||imageSending)return;
    if(draftImage){composer_clear_image();composer_status(0,0);return;}
    W path[1024]={0};
    ImageFileDialog dialog={.size=sizeof dialog,.owner=messageWindow,.filter=L"JPEG 和 PNG 图片\0*.jpg;*.jpeg;*.png\0",
        .filterIndex=1,.file=path,.fileSize=1024,.title=L"选择原尺寸图片（最多 8 MB）",.flags=0x81808};
    if(!GetOpenFileNameW(&dialog))return;
    H file=CreateFileW(path,0x80000000,1,0,3,0x80,0);
    if(file==(H)(IP)-1){composer_status(L"无法打开图片。",1);return;}
    U high=0,size=GetFileSize(file,&high),got=0;
    unsigned char *data=!high&&size>=8&&size<=INBOX_IMAGE_LIMIT?malloc(size):0;
    int ok=data&&ReadFile(file,data,size,&got,0)&&got==size;
    CloseHandle(file);
    if(!ok){free(data);composer_status(L"无法读取图片，文件大小需在 8 MB 以内。",1);return;}
    if(memcmp(data,pngSignature,sizeof pngSignature)&&(data[0]!=255||data[1]!=216||data[2]!=255)){
        free(data);composer_status(L"请选择 JPEG 或 PNG 图片。",1);return;
    }
    if(!composer_new_image_id()){free(data);composer_status(L"无法准备原图，请重试。",1);return;}
    draftImage=data;draftImageSize=size;
    SetWindowTextW(imageButton,L"移除图片");
    composer_status(0,0);
}
static U composer_image_worker(void *arg){
    ImageUpload *upload=arg;
    CloudClient *client=&upload->client;
    client->session=WinHttpOpen(L"ClassBoard/2.0",4,0,0,0);
    if(client->session){
        WinHttpSetTimeouts(client->session,5000,5000,60000,60000);
        client->connection=WinHttpConnect(client->session,client->whost,client->port,0);
    }
    unsigned char *reply=0;int len=0;
    int code=client->connection?cloud_call_n(client,"eventimage",upload->payload,upload->length,48,&reply,&len):0;
    free(reply);
    if(client->connection)WinHttpCloseHandle(client->connection);
    if(client->session)WinHttpCloseHandle(client->session);
    PostMessageW(upload->composer,MSG_IMAGE_RESULT,code,0);
    free(upload);
    return 0;
}
static void composer_image_result(int code){
    imageSending=0;
    if(code==423)SendMessageW(home,CLOUD_MESSAGE_POLICY,cloudGeneration,1);
    if(code==200){
        int edited=draftImageEdited;
        composer_clear_image();SetWindowTextW(composerEdit,L"");
        composer_status(edited?L"编辑后的图片已发送给本教室教师。":L"原图已发送给本教室教师。",0);
    }else if(code==404)composer_status(L"学校服务器需要升级后才能接收原图。",1);
    else composer_status(L"图片未确认送达，可检查连接后重试。",1);
    composer_update_policy();
}
static void composer_send_image(const char *caption,int length){
    ImageUpload *upload=malloc(sizeof *upload+34u+(U)length+draftImageSize);
    if(upload)memset(&upload->client,0,sizeof upload->client);
    if(!upload||!config(&upload->client)){free(upload);composer_status(L"无法准备发送，请检查学校服务器配置。",1);return;}
    upload->composer=messageWindow;upload->length=34+length+(int)draftImageSize;
    memcpy(upload->payload,draftImageId,32);upload->payload[32]='\n';
    memcpy(upload->payload+33,caption,(size_t)length);upload->payload[33+length]='\n';
    memcpy(upload->payload+34+length,draftImage,draftImageSize);
    imageSending=1;
    composer_update_policy();
    composer_status(draftImageEdited?L"正在发送编辑后的图片…":L"正在发送原图…",0);
    H thread=CreateThread(0,0,composer_image_worker,upload,0,0);
    if(thread)CloseHandle(thread);else{free(upload);composer_image_result(0);}
}
