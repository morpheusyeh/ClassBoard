// 磁盘页长固定为 20 条以兼容旧文件。教师端每次展示 30 条，跨页拼接由客户端完成。
/* The whiteboard records its display and playback actions on the message thread. */
enum {R_PLAYING=1,R_DONE,R_STOPPED,R_UNKNOWN,R_FAILED};
enum {R_NORMAL,R_KEEP_FRAME,R_ON_PICTURE,R_INTERRUPT};
enum {R_NO_ERROR,R_VOICE_ERROR,R_AUDIO_ERROR,R_DECODE_ERROR};
#define RECEIPT_LIMIT 20
#define RECEIPT_TEXT_LIMIT 4000
#define RECEIPT_REPLY_LIMIT 112000
typedef struct {U serial,started,ended,state,kind;char title[65],task[17];} LegacyReceipt;
typedef struct {
    U serial,started,ended,state,kind,style,plays,clipMs,error,legacy;
    char task[17],text[RECEIPT_TEXT_LIMIT+1];
} Receipt;
typedef struct {U magic,count;Receipt rows[RECEIPT_LIMIT];} ReceiptPage;
static ReceiptPage history,archive;
static void archive_name(char name[32],U serial){sprintf(name,"history-%u.dat",serial);}
static int read_archive(U serial){
    char name[32];archive_name(name,serial);
    int rc=read_file(name,&archive,sizeof archive);
    if(rc!=1)return rc;
    if(archive.magic!=0x32504352||archive.count!=RECEIPT_LIMIT)return -1;
    for(U i=0;i<archive.count;i++){
        Receipt *r=&archive.rows[i];
        if(r->serial!=serial-i||r->text[RECEIPT_TEXT_LIMIT]||r->task[16])return -1;
    }
    return 1;
}
static int historyLoaded,historyDirty;
static const char *scheduledId;
static U playbackReceipt,noticeReceipt;

// 保存失败时单独保留结算信息。重读原页再修改，避免覆盖同页其他播放结果。
typedef struct PendingEnd {U page,serial,state,ended,error;struct PendingEnd *next;} PendingEnd;
static PendingEnd *pendingEnds;
static void retry_ends(void){
    while(pendingEnds){
        PendingEnd *e=pendingEnds;
        if(read_archive(e->page)!=1)return;
        Receipt *r=&archive.rows[e->page-e->serial];
        r->state=e->state;r->ended=e->ended;r->error=e->error;
        char name[32];archive_name(name,e->page);
        if(!write_atomic(name,&archive,sizeof archive))return;
        pendingEnds=e->next;free(e);
    }
}
static void save_history(void){
    if(planReady)historyDirty=!write_atomic("receipts-v2.dat",&history,sizeof history);
}
static void load_history(void){
    if(!planReady)return;
    retry_ends();
    if(historyLoaded)return;
    historyLoaded=1;
    int rc=read_file("receipts-v2.dat",&history,sizeof history);
    if(rc==0){
        struct {U magic,count;LegacyReceipt rows[RECEIPT_LIMIT];} old;
        rc=read_file("receipts.dat",&old,sizeof old);
        if(rc<0||(rc==1&&(old.magic!=0x31504352||old.count>RECEIPT_LIMIT))){historyLoaded=-1;return;}
        history.count=rc==1?old.count:0;
        history.magic=0x32504352;
        for(U i=0;i<history.count;i++){
            const LegacyReceipt *prior=&old.rows[i];Receipt *r=&history.rows[i];
            r->serial=prior->serial;r->started=prior->started;r->ended=prior->ended;
            r->state=prior->state;r->kind=prior->kind;r->legacy=1;
            memcpy(r->text,prior->title,sizeof prior->title);r->text[64]=0;
            memcpy(r->task,prior->task,sizeof r->task);
        }
        if(history.count)historyDirty=1;
    }else if(rc<0||history.magic!=0x32504352||history.count>RECEIPT_LIMIT){historyLoaded=-1;return;}
    for(U i=0;i<history.count;i++){
        Receipt *r=&history.rows[i];
        if(r->text[RECEIPT_TEXT_LIMIT]||r->task[16]||(r->task[0]&&!task_id(r->task))||
           r->state<R_PLAYING||r->state>R_FAILED||r->style>R_INTERRUPT||r->error>R_DECODE_ERROR||
           (r->kind!=A_READ&&r->kind!=A_AUDIO&&r->kind!=A_TEXT&&r->kind!=A_PHOTO)){
            historyLoaded=-1;return;
        }
        if(r->state==R_PLAYING){r->state=R_UNKNOWN;historyDirty=1;}
    }
    if(historyDirty)save_history();
}
// 当前页写满后先归档再复用缓冲，归档失败时保留原页，避免覆盖尚未保存的记录。
static U receipt_start(const Command *c,U state,U style,U plays,const unsigned char *wav,U error){
    load_history();if(historyLoaded!=1)return 0;
    U serial=history.rows[0].serial+1;
    if(history.count==RECEIPT_LIMIT){
        char name[32];archive_name(name,history.rows[0].serial);
        if(!write_atomic(name,&history,sizeof history)){historyDirty=1;return 0;}
        history.count=0;
    }
    history.count++;
    for(U i=history.count-1;i;i--)history.rows[i]=history.rows[i-1];
    Receipt *r=&history.rows[0];memset(r,0,sizeof *r);
    r->serial=serial;r->started=plan_time();r->state=state;r->kind=c->action;
    r->style=style;r->plays=plays;r->error=error;
    if(state!=R_PLAYING)r->ended=r->started;
    if(wav&&le32(wav+28))r->clipMs=(U)(((uint64_t)le32(wav+40)*1000+le32(wav+28)-1)/le32(wav+28));
    if(scheduledId)memcpy(r->task,scheduledId,17);
    if(c->action==A_READ||c->action==A_TEXT){
        U n=(U)c->size;
        if(n>RECEIPT_TEXT_LIMIT)n=RECEIPT_TEXT_LIMIT;
        memcpy(r->text,c->data,n);
    }
    save_history();
    return serial;
}
// 长语音结束前可能已有其他展示写满当前页。按开始时的序号定位原页，不能默认结算最新一条。
static void receipt_finish(U *active,U state,U error){
    U serial=*active;*active=0;
    if(!serial||historyLoaded!=1)return;
    if(history.count&&serial<history.rows[history.count-1].serial){
        U top=history.rows[history.count-1].serial-1;
        U page=top-((top-serial)/RECEIPT_LIMIT)*RECEIPT_LIMIT;
        PendingEnd *e=malloc(sizeof *e);
        if(e){
            *e=(PendingEnd){page,serial,state,plan_time(),error,pendingEnds};
            pendingEnds=e;retry_ends();
        }
        return;
    }
    for(U i=0;i<history.count;i++){
        Receipt *r=&history.rows[i];
        if(r->serial==serial&&r->state==R_PLAYING){
            r->state=state;r->ended=plan_time();r->error=error;save_history();return;
        }
    }
}
static const char *receipt_kind(U kind){
    switch(kind){
    case A_READ:return "read";
    case A_AUDIO:return "audio";
    case A_TEXT:return "text";
    default:return "photo";
    }
}
static int receipt_base64(char *out,const char *text){
    static const char symbols[]="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    const unsigned char *p=(const unsigned char *)text;
    size_t n=strlen(text);
    int used=0;
    for(size_t i=0;i<n;i+=3){
        U a=p[i],b=i+1<n?p[i+1]:0,c=i+2<n?p[i+2]:0;
        out[used++]=symbols[a>>2];out[used++]=symbols[((a&3)<<4)|(b>>4)];
        out[used++]=i+1<n?symbols[((b&15)<<2)|(c>>6)]:'=';
        out[used++]=i+2<n?symbols[c&63]:'=';
    }
    return used;
}
// 清理以教师确认时的最新序号为条件，期间新增播放时返回冲突，要求重新读取。
static int receipt_clear(Command *c,U latest){
    load_history();
    if(historyLoaded!=1)return 503;
    if(!history.count||history.rows[0].serial!=latest)return 409;
    U top=history.rows[history.count-1].serial-1;
    // 从最旧页向当前页删除。中断后余下文件仍连续，可用原确认序号重新清理。
    U oldest=0;
    for(U page=top;page;){
        int found=read_archive(page);
        if(found<0)return 503;
        if(!found)break;
        oldest=page;
        page=page>RECEIPT_LIMIT?page-RECEIPT_LIMIT:0;
    }
    W path[455];task_path(path,"receipts.dat");
    if(!DeleteFileW(path)&&GetLastError()!=2)return 503;
    while(oldest){
        char name[32];archive_name(name,oldest);task_path(path,name);
        if(!DeleteFileW(path)&&GetLastError()!=2)return 503;
        if(oldest==top)break;
        oldest+=RECEIPT_LIMIT;
    }
    while(pendingEnds){PendingEnd *e=pendingEnds;pendingEnds=e->next;free(e);}
    memset(&archive,0,sizeof archive);archive.magic=0x32504352;
    archive.rows[0].serial=latest; /* Avoid reusing a stale confirmation after a clear. */
    if(!write_atomic("receipts-v2.dat",&archive,sizeof archive))return 503;
    history=archive;historyDirty=0;playbackReceipt=noticeReceipt=0;
    return snapshot(c);
}
static int receipt_list(Command *c,int detailed,U page){
    load_history();if(historyLoaded!=1)return 503;
    if(historyDirty)save_history();
    ReceiptPage *source=&history;
    if(page){
        if(!history.count||page>=history.rows[history.count-1].serial)return 409;
        int rc=read_archive(page);
        if(rc<0)return 503;
        if(!rc)archive.count=0;
        source=&archive;
    }
    char *s=malloc(detailed?RECEIPT_REPLY_LIMIT:PLAN_REPLY);if(!s)return 503;
    int n=sprintf(s,"H%d|%d\n",detailed?2:1,historyDirty||pendingEnds);
    for(U i=0;i<source->count;i++){
        Receipt *r=&source->rows[i];
        if(page&&r->state==R_PLAYING&&r->serial!=playbackReceipt&&r->serial!=noticeReceipt)r->state=R_UNKNOWN;
        if(detailed){
            n+=sprintf(s+n,"%u|%u|%u|%u|%s|%s|%u|%u|%u|%u|%u|",r->serial,r->started,r->ended,r->state,
                       receipt_kind(r->kind),r->task,r->style,r->plays,r->clipMs,r->error,r->legacy);
            n+=receipt_base64(s+n,r->text);s[n++]='\n';s[n]=0;
        }else if(r->kind==A_READ||r->kind==A_AUDIO){
            char title[65];
            size_t len=strlen(r->text);if(len>64)len=64;
            while(len&&((unsigned char)r->text[len]&0xc0)==0x80)len--;
            for(size_t j=0;j<len;j++)title[j]=((unsigned char)r->text[j]<32||r->text[j]=='|')?' ':r->text[j];
            title[len]=0;
            n+=sprintf(s+n,"%u|%u|%u|%u|%s|%s|%s\n",r->serial,r->started,r->ended,r->state,receipt_kind(r->kind),r->task,title);
        }
    }
    c->details=s;return 200;
}
