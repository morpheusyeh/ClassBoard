/* The receiver owns these records. No microphone or recording device is opened. */
enum {R_PLAYING=1,R_DONE,R_STOPPED,R_UNKNOWN,R_FAILED};
typedef struct {U serial,started,ended,state,kind;char title[65],task[17];} Receipt;
static struct {U magic,count;Receipt rows[20];} history;
static int historyLoaded,historyDirty;
static const char *scheduledId;
static void save_history(void){
    if(planReady)historyDirty=!write_atomic("receipts.dat",&history,sizeof history);
}
static void load_history(void){
    if(historyLoaded||!planReady)return;
    historyLoaded=1;
    int rc=read_file("receipts.dat",&history,sizeof history);
    if(rc<0||(rc==1&&(history.magic!=0x31504352||history.count>20))){historyLoaded=-1;return;}
    history.magic=0x31504352;
    for(U i=0;i<history.count;i++){
        Receipt *r=&history.rows[i];
        if(r->title[64]||r->task[16]||r->state<R_PLAYING||r->state>R_FAILED){historyLoaded=-1;return;}
        if(r->state==R_PLAYING){r->state=R_UNKNOWN;historyDirty=1;}
    }
    if(historyDirty)save_history();
}
static void receipt_start(Command *c,U state){
    load_history();if(historyLoaded!=1)return;
    U serial=history.count?history.rows[0].serial+1:1;
    if(history.count<20)history.count++;
    for(U i=history.count-1;i;i--)history.rows[i]=history.rows[i-1];
    Receipt *r=&history.rows[0];memset(r,0,sizeof *r);
    r->serial=serial;r->started=plan_time();r->state=state;r->kind=c->action;
    if(state==R_FAILED)r->ended=r->started;
    if(scheduledId)memcpy(r->task,scheduledId,17);
    if(c->action==A_READ){
        U n=(U)c->size<64?(U)c->size:64;
        while(n<(U)c->size&&n&&(c->data[n]&0xc0)==0x80)n--;
        for(U i=0;i<n;i++){unsigned char b=c->data[i];r->title[i]=(b<32||b=='|')?' ':b;}
    }
    save_history();
}
static void receipt_finish(U state){
    if(historyLoaded==1&&history.count&&history.rows[0].state==R_PLAYING){
        history.rows[0].state=state;history.rows[0].ended=plan_time();save_history();
    }
}
static int receipt_list(Command *c){
    load_history();if(historyLoaded!=1)return 503;
    if(historyDirty)save_history();
    char *s=malloc(PLAN_REPLY);if(!s)return 503;
    int n=sprintf(s,"H1|%d\n",historyDirty);
    for(U i=0;i<history.count;i++){
        Receipt *r=&history.rows[i];
        n+=sprintf(s+n,"%u|%u|%u|%u|%s|%s|%s\n",r->serial,r->started,r->ended,r->state,
             r->kind==A_READ?"read":"audio",r->task,r->title);
    }
    c->details=s;return 200;
}
