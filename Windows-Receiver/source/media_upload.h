// 上传编号贯穿开始、分块和提交。重复确认只返回进度，不能再次执行已提交的展示命令。
/* GUI thread only. One transfer ID survives a switch between relay and LAN. */
#define MEDIA_UPLOAD_HEADER 27
#define MEDIA_UPLOAD_CHUNK (256*1024)
#define MEDIA_UPLOAD_TTL 180000u
typedef struct {
    unsigned char id[16],*data,type;
    U total,stored;
    int displayRevision,result;
    uint64_t expires;
} MediaUpload;

static MediaUpload uploads[8];

static void expire_uploads(uint64_t tick){
    for(size_t i=0;i<sizeof uploads/sizeof *uploads;i++){
        MediaUpload *u=uploads+i;
        if(u->expires&&tick>=u->expires){
            free(u->data);memset(u,0,sizeof *u);
        }
    }
}
static int handle_request(Command *);
// 固定头依次包含三字节操作与类型、16 字节上传编号、两个小端 32 位数值（总长度和偏移）。
static int media_upload(Command *command){
    const unsigned char *p=command->data;
    if(command->size<MEDIA_UPLOAD_HEADER||command->size>MEDIA_UPLOAD_HEADER+MEDIA_UPLOAD_CHUNK||
       (p[1]!='B'&&p[1]!='D')||(p[2]!='P'&&p[2]!='A'&&p[2]!='V'))return 400;
    U total=le32(p+19),offset=le32(p+23),bytes=(U)command->size-MEDIA_UPLOAD_HEADER;
    if(!total||total>LIMIT_DATA||offset>total||bytes>total-offset||
       (p[1]=='B'&&(bytes||offset))||(p[1]=='D'&&!bytes))return 400;
    uint64_t tick=GetTickCount64();
    expire_uploads(tick);
    MediaUpload *u=0,*slot=0;
    size_t reserved=0;
    for(size_t i=0;i<sizeof uploads/sizeof *uploads;i++){
        MediaUpload *item=uploads+i;
        if(!item->expires){if(!slot)slot=item;continue;}
        if(bytes_eq(item->id,(const char*)p+3,sizeof item->id))u=item;
        if(item->data)reserved+=item->total;
    }
    if(!u){
        if(p[1]!='B'){sprintf(command->result,"upload-expired");return 409;}
        if(!slot||reserved+total>2u*LIMIT_DATA)return 503;
        u=slot;
        u->data=malloc(total);
        if(!u->data)return 503;
        memcpy(u->id,p+3,sizeof u->id);
        u->total=total;u->type=p[2];u->displayRevision=revision;
    }
    if(u->total!=total||u->type!=p[2])return 400;
    if(!u->result)u->expires=tick+MEDIA_UPLOAD_TTL;
    // 只接受连续的新数据。重复块或跳过中间块时返回已有长度，由发送方从该位置恢复。
    if(p[1]=='D'&&!u->result&&offset==u->stored){
        memcpy(u->data+offset,p+MEDIA_UPLOAD_HEADER,bytes);
        u->stored+=bytes;
        if(u->stored==total){
            int w=0,h=0;
            Command media=*command;
            media.action=u->type=='P'?A_PHOTO:u->type=='A'?A_AUDIO:A_SCENE;
            media.data=u->data;media.size=(int)total;media.revision=u->displayRevision;
            int valid=media.action==A_PHOTO?jpeg_size(media.data,media.size,&w,&h):
                media.action==A_AUDIO?valid_audio(media.data,media.size):media.size>=2&&media.data[0]==u->type;
            // 传输期间用户可能已换图。完整性检查通过也不能覆盖后来发布的画面。
            if(u->displayRevision!=revision){
                u->result=409;
            }else{
                u->result=valid?handle_request(&media):415;
            }
            // 内容已处理即可释放大块内存，保留编号和结果供确认丢失后的重试查询。
            free(u->data);u->data=0;
        }
    }
    if(u->result&&u->result!=200){
        if(u->result==409)sprintf(command->result,"upload-changed");
        return u->result;
    }
    sprintf(command->result,u->result==200?"U2|%u":"U1|%u",u->stored);
    return 200;
}
