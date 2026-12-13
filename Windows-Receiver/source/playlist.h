// 任务队列、媒体槽和重复日期分别存储。修改任务时先准备候选状态，持久化成功才能替换当前计划。
/* All queue operations and timer ticks run on the Windows message thread. */
#define TASK_LIMIT 24
#define PLAN_REPLY 4096
#define PLAN_TIMER 0x4342
extern void GetSystemTimeAsFileTime(uint64_t *);
extern H CreateFileW(const W *,U,U,void *,U,U,H);
extern U GetFileSize(H,U *);
extern int ReadFile(H,void *,U,U *,void *);
extern int WriteFile(H,const void *,U,U *,void *);
extern int FlushFileBuffers(H);
extern int CreateDirectoryW(const W *,void *);
extern int DeleteFileW(const W *);
extern int MoveFileExW(const W *,const W *,U);
extern L SHGetFolderPathW(H,int,H,U,W *);
extern UP SetTimer(H,UP,U,void *);
typedef struct {char id[17],preview[65];U due,hold,kind,slot,bytes;} BoardTask;
typedef struct {U magic,version,volume,font,count;char last[12];U extra,face,colorXor;BoardTask tasks[TASK_LIMIT];U rateIndex;} BoardPlan;
static BoardPlan plan={.magic=0x31514243,.version=1,.volume=100,.rateIndex=2},candidate;
static W planDir[420];
static int planReady,planBusy;
static char activeTask[17];
static uint64_t taskEnd;
static U lastTick;
static unsigned char *adjustedSound;
static U plan_time(void){
    uint64_t t=0;GetSystemTimeAsFileTime(&t);
    return t<116444736000000000ULL?0:(U)((t-116444736000000000ULL)/10000000);
}
static int append_path(W *out,int cap,const W *part){
    int i=0;while(i<cap&&out[i])i++;
    if(i>=cap-1)return 0;
    out[i++]='\\';while(*part&&i<cap-1)out[i++]=*part++;out[i]=0;return !*part;
}
static int folder(const W *p){return CreateDirectoryW(p,0)||GetLastError()==183;}
static void task_path(W path[455],const char *file){
    W tail[32];wide(file,tail,32);memcpy(path,planDir,sizeof planDir);append_path(path,455,tail);
}
static void slot_name(char name[20],U slot){sprintf(name,"media-%u.bin",slot);}
static void discard_slot(U slot){W path[455];char name[20];slot_name(name,slot);task_path(path,name);DeleteFileW(path);}
// 临时文件与目标文件位于同一配置目录。先刷盘再更名，避免崩溃后留下半份配置。
static int write_atomic(const char *name,const void *data,U size){
    W path[455],temp[455];task_path(path,name);task_path(temp,"pending.tmp");
    H f=CreateFileW(temp,0x40000000,0,0,2,0x80,0);if(f==(H)(IP)-1)return 0;
    U wrote=0;int ok=WriteFile(f,data,size,&wrote,0)&&wrote==size&&FlushFileBuffers(f);CloseHandle(f);
    if(ok&&MoveFileExW(temp,path,1|8))return 1;
    DeleteFileW(temp);return 0;
}
/* 0 means missing, -1 means unreadable or invalid. */
static int read_file(const char *name,void *data,U size){
    W path[455];task_path(path,name);
    H f=CreateFileW(path,0x80000000,1,0,3,0x80,0);
    if(f==(H)(IP)-1)return GetLastError()==2?0:-1;
    U got=0,high=0;int ok=GetFileSize(f,&high)==size&&!high&&ReadFile(f,data,size,&got,0)&&got==size;
    CloseHandle(f);return ok?1:-1;
}
enum { TASK_FEEDBACK=100, TASK_READ_FEEDBACK, TASK_PHOTO_FEEDBACK, TASK_AUDIO_FEEDBACK };
static int task_feedback(U kind){return kind>=TASK_FEEDBACK&&kind<=TASK_AUDIO_FEEDBACK;}
static enum Action task_content(U kind){
    switch(kind){
    case TASK_FEEDBACK:return A_TEXT;
    case TASK_READ_FEEDBACK:return A_READ;
    case TASK_PHOTO_FEEDBACK:return A_PHOTO;
    case TASK_AUDIO_FEEDBACK:return A_AUDIO;
    default:return (enum Action)kind;
    }
}
static int task_kind(U k){return k==A_READ||k==A_TEXT||k==A_PHOTO||k==A_AUDIO||task_feedback(k);}
static int task_id(const char *s){
    for(int i=0;i<16;i++)if(!((s[i]>='0'&&s[i]<='9')||(s[i]>='a'&&s[i]<='f')))return 0;
    return !s[16];
}
static int plan_valid(const BoardPlan *p){
    if(p->magic!=0x31514243||!p->version||p->volume>100||p->font>192||p->count>TASK_LIMIT||p->last[11]||p->extra>9||p->face>4||p->rateIndex>4||p->colorXor>0xffffff)return 0;
    U slots=0;
    for(U i=0;i<p->count;i++){
        const BoardTask *t=&p->tasks[i];
        if(!task_id(t->id)||t->preview[64]||!task_kind(t->kind)||t->slot>=TASK_LIMIT||
           !t->bytes||t->bytes>LIMIT_DATA||!t->hold||t->hold>3600||(i&&t->due<p->tasks[i-1].due))return 0;
        if(slots&(1u<<t->slot))return 0;
        slots|=1u<<t->slot;
    }
    return 1;
}
static int commit_plan(void){
    candidate.version=plan.version==999999999?1:plan.version+1;
    if(!write_atomic("queue.dat",&candidate,sizeof candidate))return 0;
    if(rateBox&&plan.rateIndex!=candidate.rateIndex)SendMessageW(rateBox,0x14e,candidate.rateIndex,0);
    plan=candidate;return 1;
}
static __attribute__((noinline)) void plan_open(const char *host,const char *room){
    char ascii[84];W scope[84];if(*host)sprintf(ascii,"%s-%s",host,room);else sprintf(ascii,"local");
    wide(ascii,scope,84);
    if(SHGetFolderPathW(0,0x801c,0,0,planDir)<0||!append_path(planDir,420,L"ClassBoard")||!folder(planDir)||
       !append_path(planDir,420,scope)||!folder(planDir))return;
    int rc=read_file("queue.dat",&candidate,sizeof candidate);
    if(rc<0){
        rc=read_file("queue.dat",&candidate,offsetof(BoardPlan,rateIndex));
        if(rc==1)candidate.rateIndex=2;
    }
    if(rc<0||(rc==1&&!plan_valid(&candidate)))return;
    if(rc==1)plan=candidate;
    else if(!write_atomic("queue.dat",&plan,sizeof plan))return;
    /* An interrupted add or completed removal can only leave data in an unused slot. */
    U used=0;for(U i=0;i<plan.count;i++)used|=1u<<plan.tasks[i].slot;
    for(U i=0;i<TASK_LIMIT;i++)if(!(used&(1u<<i)))discard_slot(i);
    lastTick=plan_time();planReady=1;
}
static int valid_task_data(U kind,unsigned char *data,U n){
    int w=0,h=0;kind=task_content(kind);
    if(kind==A_PHOTO)return jpeg_size(data,(int)n,&w,&h);
    if(kind==A_AUDIO)return valid_audio(data,(int)n);
    if(!n||n>4000||(U)strlen((char*)data)!=n)return 0;
    W txt[601];int size=MultiByteToWideChar(65001,8,(char*)data,(int)n,txt,600),lines=1;
    for(int i=0;i<size;i++)if(txt[i]=='\n')lines++;
    return size>0&&lines<=16;
}
static int unsigned_field(const char *s,U *n){
    uint64_t v=0;if(!*s)return 0;
    while(*s){if(*s<'0'||*s>'9')return 0;v=v*10+(U)(*s++-'0');if(v>0xffffffffu)return 0;}
    *n=(U)v;return 1;
}
static int fields(char *line,char **out,int count){
    out[0]=line;for(int i=1;i<count;i++){char *p=strchr(out[i-1],'|');if(!p)return 0;*p=0;out[i]=p+1;}
    return !strchr(out[count-1],'|');
}
static U task_type(const char *name){
    if(!strcmp(name,"text"))return A_TEXT;
    if(!strcmp(name,"read"))return A_READ;
    if(!strcmp(name,"photo"))return A_PHOTO;
    if(!strcmp(name,"audio"))return A_AUDIO;
    if(!strcmp(name,"feedback"))return TASK_FEEDBACK;
    if(!strcmp(name,"readfeedback"))return TASK_READ_FEEDBACK;
    if(!strcmp(name,"photofeedback"))return TASK_PHOTO_FEEDBACK;
    if(!strcmp(name,"audiofeedback"))return TASK_AUDIO_FEEDBACK;
    return 0;
}
static const char *task_label(U kind){
    if(kind==TASK_FEEDBACK)return "feedback";
    if(kind==TASK_READ_FEEDBACK)return "readfeedback";
    if(kind==TASK_PHOTO_FEEDBACK)return "photofeedback";
    if(kind==TASK_AUDIO_FEEDBACK)return "audiofeedback";
    if(kind==A_TEXT)return "text";
    if(kind==A_READ)return "read";
    if(kind==A_AUDIO)return "audio";
    return "photo";
}
/* A series stores exact calendar occurrences alongside its immutable media. */
#define MAX_DATES 370
typedef struct {char id[17];U count,dates[MAX_DATES];} Series;
static void series_name(char name[20],U slot){sprintf(name,"dates-%u.dat",slot);}
static int load_series(const BoardTask *t,Series *s){
    char name[20];series_name(name,t->slot);
    return read_file(name,s,sizeof *s)==1&&bytes_eq((unsigned char*)t->id,s->id,17)&&s->count<=MAX_DATES;
}
static int snapshot(Command *c){
    char *s=malloc(PLAN_REPLY);if(!s)return 503;
    int speed=c->action==A_PLAN&&c->data&&(!strcmp((char*)c->data,"list4")||!strcmp((char*)c->data,"prefs4"));
    int repeats=speed||(c->action==A_PLAN&&c->data&&(!strcmp((char*)c->data,"list3")||!strcmp((char*)c->data,"prefs")));
    int styled=repeats||(c->action==A_PLAN&&c->data&&(!strcmp((char*)c->data,"list2")||!strcmp((char*)c->data,"style")));
    int n=sprintf(s,"B1|%u|%u|%u|%u|%s|%s\n",plan.version,plan.font,plan.volume,plan_time(),activeTask,plan.last);
    if(styled)n+=sprintf(s+n-1,"|%u|%u\n",plan.face,plan.colorXor^0xf8faf0u)-1;
    if(repeats)n+=sprintf(s+n-1,"|%u\n",plan.extra+1)-1;
    if(speed)n+=sprintf(s+n-1,"|%u\n",plan.rateIndex)-1;
    for(U i=0;i<plan.count;i++){
        BoardTask *t=&plan.tasks[i];Series dates;U left=1;
        if(load_series(t,&dates))for(U j=0;j<dates.count;j++)if(dates.dates[j]>t->due)left++;
        n+=sprintf(s+n,"%s|%u|%u|%s|",t->id,t->due,t->hold,task_label(t->kind));
        if(left>1)n+=sprintf(s+n,"[循环 %u 次] ",left);
        n+=sprintf(s+n,"%s\n",t->preview);
    }
    c->details=s;return 200;
}
static int plan_error(Command *c,int code,const char *why){sprintf(c->result,"%s",why);return code;}
static void remove_task(BoardPlan *p,U i){
    for(;i+1<p->count;i++)p->tasks[i]=p->tasks[i+1];
    memset(&p->tasks[--p->count],0,sizeof(BoardTask));
}
static int add_task(Command *c){
    unsigned char *d=c->data;U pos=0;
    while(pos<(U)c->size&&pos<100&&d[pos]!='\n'&&d[pos])pos++;
    if(pos>=(U)c->size||pos>=100||d[pos]!='\n')return 400;
    d[pos++]=0;char *f[5];U version,at,hold;
    if(!fields((char*)d,f,5)||!unsigned_field(f[0],&version)||!task_id(f[1])||
       !unsigned_field(f[2],&at)||!unsigned_field(f[3],&hold)||!hold||hold>3600)return 400;
    U kind=task_type(f[4]+(*f[4]=='~'));
    Series series={0};
    if(*f[4]=='~'){
        U prev=at;
        for(;;){
            U begin=pos;while(pos<(U)c->size&&pos-begin<=10&&d[pos]>='0'&&d[pos]<='9')pos++;
            if(pos>=(U)c->size||pos==begin||series.count==MAX_DATES)return 400;
            int delim=d[pos];d[pos++]=0;U next;
            if(!unsigned_field((char*)d+begin,&next)||next<=prev)return 400;
            series.dates[series.count++]=prev=next;
            if(delim=='\n')break;
            if(delim!=',')return 400;
        }
    }
    U n=(U)c->size-pos,used=0,total=n;
    if(!task_kind(kind)||!valid_task_data(kind,d+pos,n))return 415;
    for(U i=0;i<plan.count;i++){
        BoardTask *t=&plan.tasks[i];if(!strcmp(t->id,f[1]))return snapshot(c);
        total+=t->bytes;used|=1u<<t->slot;
    }
    if(version!=plan.version)return plan_error(c,409,"plan-changed");
    U now=plan_time();
    if(at<=now)return plan_error(c,400,"past");
    if(plan.count==TASK_LIMIT||total>192u*1024*1024)return plan_error(c,413,"queue-full");
    U slot=0;while(used&(1u<<slot))slot++;
    candidate=plan;
    U i=candidate.count++;while(i&&candidate.tasks[i-1].due>at){candidate.tasks[i]=candidate.tasks[i-1];i--;}
    BoardTask *t=&candidate.tasks[i];memset(t,0,sizeof *t);
    memcpy(t->id,f[1],17);t->due=at;t->kind=kind;t->hold=hold;t->slot=slot;t->bytes=n;
    if(task_content(kind)==A_READ||task_content(kind)==A_TEXT){
        U limit=n<64?n:64;while(limit<n&&limit&&(d[pos+limit]&0xc0)==0x80)limit--;
        for(U j=0;j<limit;j++){unsigned char ch=d[pos+j];t->preview[j]=(ch<32||ch=='|')?' ':ch;}
    }
    char name[20];slot_name(name,slot);
    if(!write_atomic(name,d+pos,n))return plan_error(c,503,"storage");
    char dates[20];series_name(dates,slot);
    memcpy(series.id,t->id,17);
    if(!write_atomic(dates,&series,sizeof series)){discard_slot(slot);return plan_error(c,503,"storage");}
    if(!commit_plan()){discard_slot(slot);return plan_error(c,503,"storage");}
    return snapshot(c);
}
#include "receipts.h"
#include "output.h"
#include "voicecontrol.h"
// 同一入口同时处理读取和变更。任务版本、播放记录序号和文件偏移属于不同命令，不能混作同一游标。
static int plan_command(Command *c){
    if(!planReady)return plan_error(c,503,"storage");
    if(c->action==A_ADDTASK)return add_task(c);
    char *body=(char*)c->data;if(!body||c->size>100||(int)strlen(body)!=c->size)return 400;
    if(!strcmp(body,"voices"))return remote_voices(c,0);
    if(!strncmp(body,"voice|",6))return remote_voices(c,body+6);
    if(!strcmp(body,"receipts")||!strcmp(body,"receipts2")){check_receipt();return receipt_list(c,body[8]=='2',0);}
    if(!strncmp(body,"receipts2|",10)||!strncmp(body,"clearlogs|",10)){
        U serial;if(!unsigned_field(body+10,&serial)||!serial)return 400;
        check_receipt();
        return body[0]=='c'?receipt_clear(c,serial):receipt_list(c,1,serial);
    }
    if(!strcmp(body,"list")||!strcmp(body,"list2")||!strcmp(body,"list3")||!strcmp(body,"list4"))return snapshot(c);
    int speed=!strncmp(body,"prefs4|",7);
    int prefs=speed||!strncmp(body,"prefs|",6);
    int style=prefs||!strncmp(body,"style|",6);
    char *f[8];int drop=!strncmp(body,"drop|",5),move=!strncmp(body,"move|",5),set=!strncmp(body,"set|",4);
    if((!drop&&!move&&!set&&!style)||!fields(body,f,speed?8:prefs?7:style?6:drop?3:4))return 400;
    U ver;if(!unsigned_field(f[1],&ver))return 400;
    if(ver!=plan.version)return plan_error(c,409,"plan-changed");
    U oldVol=plan.volume,removed=TASK_LIMIT;candidate=plan;
    if(set||style){
        U size,vol;if(!unsigned_field(f[2],&size)||!unsigned_field(f[3],&vol)||(size&&(size<24||size>192))||vol>100)return 400;
        if(prefs){U count;if(!unsigned_field(f[6],&count)||count<1||count>10)return 400;candidate.extra=count-1;}
        if(speed&&(!unsigned_field(f[7],&candidate.rateIndex)||candidate.rateIndex>4))return 400;
        candidate.volume=vol;candidate.font=size;
        if(style){
            U face,color;
            if(!unsigned_field(f[4],&face)||face>4||!unsigned_field(f[5],&color)||color>0xffffff)return 400;
            candidate.face=face;candidate.colorXor=color^0xf8faf0u;
        }
    }else{
        U i=0;while(i<plan.count&&strcmp(plan.tasks[i].id,f[2]))i++;
        if(i==plan.count)return plan_error(c,409,"plan-changed");
        if(drop){removed=candidate.tasks[i].slot;remove_task(&candidate,i);}
        else{
            int j=!strcmp(f[3],"up")?(int)i-1:!strcmp(f[3],"down")?(int)i+1:-1;
            if(j<0||(U)j>=plan.count||candidate.tasks[j].due!=candidate.tasks[i].due)return 400;
            BoardTask temp=candidate.tasks[j];candidate.tasks[j]=candidate.tasks[i];candidate.tasks[i]=temp;
        }
    }
    if(!commit_plan())return plan_error(c,503,"storage");
    if(removed<TASK_LIMIT)discard_slot(removed);
    if(set||style){InvalidateRect(overlay,0,0);if(oldVol!=plan.volume&&!apply_volume())return plan_error(c,503,"volume-playback");}
    return snapshot(c);
}
