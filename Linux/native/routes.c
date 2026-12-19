// 学校管理员、教师会话和白板设备使用不同凭据。新增路由时同时检查身份、教室范围和允许的正文长度。
#include "board.h"
#include <ctype.h>
#include <openssl/crypto.h>
#include <stdlib.h>
#include <string.h>

#include "release.h"
#include "downloads_html.h"
static int release_admin(Request *r);
typedef struct {char *key,*v;} Field;
typedef struct {Field fields[10];int count;} Form;
static int unescape(char *s){
    char *out=s;
    while(*s){
        if(*s=='%'){
            if(!isxdigit((unsigned char)s[1])||!isxdigit((unsigned char)s[2]))return 0;
            char hex[3]={s[1],s[2],0};int ch=(int)strtol(hex,NULL,16);if(!ch)return 0;
            *out++=ch;s+=3;
        }else{*out++=*s=='+'?' ':*s;s++;}
    }
    *out=0;return 1;
}
static int parse_form(Request *r,Form *f){
    if(r->length>8192||memchr(r->body,0,r->length))return 0;
    char *save=NULL;
    for(char *p=strtok_r((char*)r->body,"&",&save);p;p=strtok_r(NULL,"&",&save)){
        char *v=strchr(p,'=');
        if(!v||f->count>=10)return 0;
        *v++=0;if(!unescape(p)||!unescape(v))return 0;
        for(int i=0;i<f->count;i++)if(!strcmp(f->fields[i].key,p))return 0;
        f->fields[f->count++]=(Field){p,v};
    }
    return 1;
}
static const char *field(Form *f,const char *name){
    for(int i=0;i<f->count;i++)if(!strcmp(f->fields[i].key,name))return f->fields[i].v;
    return "";
}
static Reply list_reply(char *s){
    if(!s)return message(500,"storage");
    Reply v=message(200,s);free(s);return v;
}
typedef struct {char ip[48];double since;int count;} Bucket;
static Bucket attempts[256];
static Bucket admin_attempts[64];
static int active_hashes;
static int admin_failures;
static double admin_lock_until;
static pthread_mutex_t throttle=PTHREAD_MUTEX_INITIALIZER;
static int login_slot(const char *ip){
    pthread_mutex_lock(&throttle);
    size_t slot=0;
    for(size_t i=0;i<256;i++){
        if(!strcmp(attempts[i].ip,ip)){slot=i;break;}
        if(attempts[i].since<attempts[slot].since)slot=i;
    }
    Bucket *b=&attempts[slot];
    if(strcmp(b->ip,ip)||now()-b->since>=60){snprintf(b->ip,sizeof b->ip,"%s",ip);b->since=now();b->count=0;}
    int ok=b->count<25&&active_hashes<4;if(ok){b->count++;active_hashes++;}
    pthread_mutex_unlock(&throttle);return ok;
}
// 管理员登录独立限流：单 IP 5 分钟内最多 5 次；全局连续失败达 5 次触发指数退避锁定（60s 起翻倍，最高 30 分钟），锁定期直接拒绝对齐 PBKDF2 防护。
static int admin_login_slot(const char *ip){
    pthread_mutex_lock(&throttle);
    double t=now();
    if(t<admin_lock_until){pthread_mutex_unlock(&throttle);return 0;}
    size_t slot=0;
    for(size_t i=0;i<64;i++){
        if(!strcmp(admin_attempts[i].ip,ip)){slot=i;break;}
        if(admin_attempts[i].since<admin_attempts[slot].since)slot=i;
    }
    Bucket *b=&admin_attempts[slot];
    if(strcmp(b->ip,ip)||t-b->since>=300){snprintf(b->ip,sizeof b->ip,"%s",ip);b->since=t;b->count=0;}
    int ok=b->count<5&&active_hashes<4;if(ok){b->count++;active_hashes++;}
    pthread_mutex_unlock(&throttle);return ok;
}
static Reply login(Request *r,Form *form,int admin){
    if(admin?!admin_login_slot(r->peer):!login_slot(r->peer))return message(429,"wait");
    char token[33];
    int code=authenticate(field(form,"user"),field(form,"password"),admin,token);
    pthread_mutex_lock(&throttle);
    active_hashes--;
    if(admin){
        if(code==200){
            admin_failures=0;
            admin_lock_until=0;
        }else{
            admin_failures++;
            if(admin_failures>=5){
                int step=admin_failures-5;if(step>5)step=5;
                double wait_sec=(double)(60<<step);if(wait_sec>1800.0)wait_sec=1800.0;
                admin_lock_until=now()+wait_sec;
            }
        }
    }
    pthread_mutex_unlock(&throttle);
    if(code!=200)return message(code,"denied");
    Reply res=message(200,admin?"ok":token);
    if(admin)snprintf(res.extra,sizeof res.extra,"Set-Cookie: __Host-classboard=%s; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=28800\r\n",token);
    return res;
}
static int parts(const char *path,char room[32],char channel[10],char action[20]){
    char end;
    return sscanf(path,"/b/%31[a-z0-9-]/%9[a-z]/%19[a-z]%c",room,channel,action,&end)==3&&room_id(room);
}
// 这里只决定是否接受大请求体，实际操作仍须在对应路由内完成鉴权。
int allowed_large(Request *r){
    const char *op=NULL;
    if(!strncmp(r->path,"/admin/",7)&&match_admin_slot(r->path+7,&op)>=0&&!strcmp(op,"chunk"))return r->length<=UPDATE_CHUNK&&release_admin(r);
    char room[32],channel[10],action[20];
    if(parts(r->path,room,channel,action)&&!strcmp(channel,"board")&&
       ((!strcmp(action,"ack")&&r->length<=2097216)||
        (!strcmp(action,"eventimage")&&r->length<=INBOX_IMAGE_LIMIT+1234))){
        char key[65];return room_key(room,key)&&constant_equal(key,r->device);
    }
    if(parts(r->path,room,channel,action)&&
       ((!strcmp(action,"media")&&r->length<=376002)||(!strcmp(action,"audio")&&r->length<=32002)||(!strcmp(action,"video")&&r->length<=360000)||(!strcmp(action,"signal")&&r->length<=32768))&&
       call_auth(r,room,channel))return 1;
    if(parts(r->path,room,channel,action)&&!strcmp(channel,"api")&&!strcmp(action,"filechunk"))
        return r->length<=FILE_CHUNK+32&&!strcmp(r->client,"1")&&permitted(r->token,room,0,NULL);
    if(parts(r->path,room,channel,action)&&!strcmp(channel,"later")&&!strcmp(r->client,"1")&&permitted(r->token,room,0,NULL))return 1;
    return parts(r->path,room,channel,action)&&!strcmp(channel,"api")&&
        (!strcmp(action,"scene")||!strcmp(action,"photo")||!strcmp(action,"audio")||!strcmp(action,"addtask"))&&!strcmp(r->client,"1")&&permitted(r->token,room,0,NULL);
}
// 管理接口要求专用请求头。浏览器提供 Origin 时还要与当前 HTTPS 站点匹配。
static int safe_admin_request(Request *r){
    if(strcmp(r->admin_header,"1"))return 0;
    if(!*r->origin)return 1;
    char expected[150];snprintf(expected,sizeof expected,"https://%s",r->host);
    return !strcasecmp(expected,r->origin);
}
static void admin_cookie(char *cookies,char token[33]){
    char *save=NULL;
    for(char *p=strtok_r(cookies,";",&save);p;p=strtok_r(NULL,";",&save)){
        while(*p==' ')p++;
        const char *key="__Host-classboard=";size_t n=strlen(key);
        if(!strncmp(p,key,n)&&is_hex(p+n,32)){memcpy(token,p+n,33);return;}
    }
}
static int release_admin(Request *r){
    char token[33]="",cookies[sizeof r->cookie];memcpy(cookies,r->cookie,sizeof cookies);admin_cookie(cookies,token);
    return safe_admin_request(r)&&permitted(token,"",1,NULL);
}
// 管理会话从 Cookie 读取，避免把管理权限和教师的 X-Board-Key 混用。
static Reply admin_api(Request *r,const char *action){
    if(!safe_admin_request(r))return message(403,"origin");
    if(!strcmp(action,"asr-info")){
        if(!release_admin(r))return message(401,"login");
        return read_release(r,1,2);
    }
    const char *op=NULL;
    int slot=match_admin_slot(action,&op);
    if(slot>=0){
        if(!release_admin(r))return message(401,"login");
        pthread_mutex_lock(&release_lock);Reply result=upload_release(r,op,slot);pthread_mutex_unlock(&release_lock);return result;
    }
    Form f={0};if(!parse_form(r,&f))return message(400,"form");
    if(!strcmp(action,"login"))return login(r,&f,1);
    char token[33]="";admin_cookie(r->cookie,token);
    if(!permitted(token,"",1,NULL))return message(401,"login");
    if(!strcmp(action,"logout")){
        logout(token);Reply v=message(200,"ok");strcpy(v.extra,"Set-Cookie: __Host-classboard=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0\r\n");return v;
    }
    // 指标沿用管理员会话检查，公共健康探针不包含运行数据。
    if(!strcmp(action,"runtime"))return runtime_summary();
    if(!strcmp(action,"rooms"))return list_reply(room_list(NULL));
    if(!strcmp(action,"users"))return list_reply(user_list());
    if(!strcmp(action,"settings")){
        pthread_mutex_lock(&settings_lock);
        char line[96];snprintf(line,sizeof line,"%s\t%d\t%s",network.ip,network.port,network.public_ip);
        pthread_mutex_unlock(&settings_lock);return message(200,line);
    }
    if(!strcmp(action,"network")){
        char why[160]="";int code=change_listener(field(&f,"ip"),field(&f,"port"),why,sizeof why);
        return message(code,why);
    }
    if(!strcmp(action,"create-room")||!strcmp(action,"rename-room")){
        int rc=room_save(field(&f,"id"),field(&f,"label"),NULL,!strcmp(action,"create-room"));return message(rc,rc==200?"ok":"room");
    }
    if(!strcmp(action,"create-user")||!strcmp(action,"edit-user")){
        const char *enabled=field(&f,"enabled");if(strcmp(enabled,"0")&&strcmp(enabled,"1"))return message(400,"enabled");
        int rc=account_save(field(&f,"user"),field(&f,"password"),field(&f,"rooms"),*enabled=='1',!strcmp(action,"create-user"),0);
        return message(rc,rc==200?"ok":"account");
    }
    if(!strcmp(action,"board-password")){
        const char *id=field(&f,"id");
        int code=board_password_save(id,field(&f,"password"));
        if(code==200)revoke_board_session(id);
        return message(code,code==200?"ok":"board-password");
    }
    if(!strcmp(action,"ini")){
        const char *id=field(&f,"id");char key[65];if(!room_id(id)||!room_key(id,key))return message(404,"room");
        if(board_has_account(id))return message(409,"board-account-required");
        int ext_port=0;const char *colon=strrchr(r->host,':');
        if(colon&&colon[1]&&strlen(colon+1)<=5&&strspn(colon+1,"0123456789")==strlen(colon+1)){
            int p=atoi(colon+1);if(p>0&&p<=65535)ext_port=p;
        }
        char text[230];pthread_mutex_lock(&settings_lock);
        int port=ext_port?ext_port:network.port;
        snprintf(text,sizeof text,"[server]\r\nHost=%s\r\nPort=%d\r\nRoom=%s\r\nBoardKey=%s\r\n",network.public_ip,port,id,key);
        pthread_mutex_unlock(&settings_lock);return message(200,text);
    }
    return message(404,"route");
}
// 分派顺序决定同一教室路径由哪个模块处理。专用文件、会话和消息接口须先于普通中转。
Reply dispatch(Request *r){
    int post=!strcmp(r->method,"POST");
    if(!post){
        if(!strcmp(r->path,"/android")||!strcmp(r->path,"/android/"))return asset("teacher.html");
        const char *android_files[]={"android.webmanifest","android-worker.js","android-192.png","android-512.png"};
        const char *types[]={"application/manifest+json","application/javascript","image/png","image/png"};
        for(size_t i=0;i<sizeof android_files/sizeof *android_files;i++){
            if(!strcmp(r->path+1,android_files[i])){
                Reply page=asset(android_files[i]);if(page.code==200)page.type=(char*)types[i];return page;
            }
        }
        if(!strcmp(r->path,"/teacher")||!strcmp(r->path,"/teacher/"))return asset("teacher.html");
        if(!strcmp(r->path,"/call")){Reply page=asset("call.html");page.allow_worklet=1;return page;}
        if(!strcmp(r->path,"/pcm.js")){Reply js=asset("pcm.js");js.type="application/javascript";return js;}
        if(!strcmp(r->path,"/health"))return message(200,"ClassBoard");
        if(!strcmp(r->path,"/version")){
#ifdef CB_VERSION
            return message(200,CB_VERSION);
#else
            return message(200,"3.3.0");
#endif
        }
        if(!strcmp(r->path,"/downloads")||!strcmp(r->path,"/downloads/")){
            Reply page=asset("downloads.html");
            if(page.code==200)return page;
            free(page.data);
            return bytes(200,"text/html; charset=utf-8",DOWNLOADS_HTML,sizeof(DOWNLOADS_HTML));
        }
        if(!strcmp(r->path,"/downloads/list"))return downloads_list_json();
        if(!strncmp(r->path,"/downloads/",11)&&r->path[11]&&!strchr(r->path+11,'/'))return stream_download(r->path+11);
        if(!strcmp(r->path,"/")||!strcmp(r->path,"/admin")||!strcmp(r->path,"/admin/"))return asset("admin.html");
        char room[32],rest[3]="";
        int n=sscanf(r->path,"/b/%31[a-z0-9-]%2s",room,rest);
        if(n>=1&&room_id(room)&&(!*rest||rest[0]=='?'||(rest[0]=='/'&&(!rest[1]||rest[1]=='?'))))return asset("phone.html");
        return message(404,"route");
    }
    if(!strncmp(r->path,"/admin/",7))return admin_api(r,r->path+7);
    if(!strcmp(r->path,"/account/login")&&!strcmp(r->client,"1")){
        Form f={0};if(!parse_form(r,&f))return message(400,"form");return login(r,&f,0);
    }
    if(!strcmp(r->path,"/account/register")&&!strcmp(r->client,"1")){
        Form f={0};if(!parse_form(r,&f))return message(400,"form");
        if(!login_slot(r->peer))return message(429,"wait");
        char token[33]={0};
        int code=account_register(field(&f,"user"),field(&f,"password"),token);
        pthread_mutex_lock(&throttle);active_hashes--;pthread_mutex_unlock(&throttle);
        return message(code,code==200?token:code==409?"exists":"invalid");
    }
    if(!strcmp(r->path,"/account/teacher-release")||!strcmp(r->path,"/account/teacher-download")){
        if(strcmp(r->client,"1")||!permitted(r->token,"",0,NULL))return message(403,"denied");
        return read_release(r,!strcmp(r->path,"/account/teacher-release"),1);
    }
    if(!strcmp(r->path,"/board-login")&&!strcmp(r->client,"1")){
        Form f={0};if(!parse_form(r,&f))return message(400,"form");
        if(!login_slot(r->peer))return message(429,"wait");
        char key[65]={0};
        int code=board_authenticate(field(&f,"user"),field(&f,"password"),key);
        pthread_mutex_lock(&throttle);active_hashes--;pthread_mutex_unlock(&throttle);
        Reply response=message(code,code==200?key:"denied");
        OPENSSL_cleanse(key,sizeof key);return response;
    }
    if(!strcmp(r->path,"/account/logout")&&!strcmp(r->client,"1")){
        if(!is_hex(r->token,32))return message(403,"denied");
        logout(r->token);
        return message(200,"ok");
    }
    if(!strcmp(r->path,"/account/bark"))return bark_settings(r);
    if(!strcmp(r->path,"/account/who")&&!strcmp(r->client,"1")){char user[32];if(permitted(r->token,"",0,user))return message(200,user);return message(403,"denied");}
    if(!strcmp(r->path,"/account/inbox-heads")){
        char user[32];
        if(strcmp(r->client,"1")||!permitted(r->token,"",0,user))return message(403,"denied");
        if(r->length)return message(400,"inbox-heads");
        return list_reply(inbox_heads(user));
    }
    if(!strcmp(r->path,"/account/rooms")&&!strcmp(r->client,"1")){
        char user[32];if(!permitted(r->token,"",0,user))return message(403,"denied");
        return list_reply(room_list(user));
    }
    if(!strcmp(r->path,"/account/owned-rooms")&&!strcmp(r->client,"1")){
        char user[32];if(!permitted(r->token,"",0,user))return message(403,"denied");
        return list_reply(teacher_owned_rooms(user));
    }
    if(!strcmp(r->path,"/account/create-room")&&!strcmp(r->client,"1")){
        char user[32];if(!permitted(r->token,"",0,user))return message(403,"denied");
        Form f={0};if(!parse_form(r,&f))return message(400,"form");
        if(!login_slot(r->peer))return message(429,"wait");
        int code=teacher_room_create(user,field(&f,"id"),field(&f,"label"),field(&f,"password"));
        pthread_mutex_lock(&throttle);active_hashes--;pthread_mutex_unlock(&throttle);
        return message(code,code==200?"ok":code==409?"exists":"invalid");
    }
    if(!strcmp(r->path,"/account/rename-room")&&!strcmp(r->client,"1")){
        char user[32];if(!permitted(r->token,"",0,user))return message(403,"denied");
        Form f={0};if(!parse_form(r,&f))return message(400,"form");
        int code=teacher_room_rename(user,field(&f,"id"),field(&f,"label"));
        return message(code,code==200?"ok":code==403?"denied":code==404?"missing":"invalid");
    }
    if(!strcmp(r->path,"/account/board-password")&&!strcmp(r->client,"1")){
        char user[32];if(!permitted(r->token,"",0,user))return message(403,"denied");
        Form f={0};if(!parse_form(r,&f))return message(400,"form");
        if(!login_slot(r->peer))return message(429,"wait");
        const char *id=field(&f,"id");
        int code=teacher_board_password_save(user,id,field(&f,"password"));
        pthread_mutex_lock(&throttle);active_hashes--;pthread_mutex_unlock(&throttle);
        if(code==200)revoke_board_session(id);
        return message(code,code==200?"ok":code==403?"denied":code==404?"missing":"invalid");
    }
    if(!strcmp(r->path,"/account/delete-room")&&!strcmp(r->client,"1")){
        char user[32];if(!permitted(r->token,"",0,user))return message(403,"denied");
        Form f={0};if(!parse_form(r,&f))return message(400,"form");
        const char *id=field(&f,"id");
        int code=teacher_room_delete(user,id);
        if(code==200)revoke_board_session(id);
        return message(code,code==200?"ok":code==403?"denied":code==404?"missing":"invalid");
    }
    char room[32],channel[10],action[20];
    if(parts(r->path,room,channel,action)&&!strcmp(channel,"board")&&(!strcmp(action,"release")||!strcmp(action,"download")||!strcmp(action,"asrrelease")||!strcmp(action,"asrdownload"))){
        char key[65];if(!room_key(room,key)||!constant_equal(key,r->device))return message(403,"denied");
        int is_asr=!strncmp(action,"asr",3);
        int is_meta=!strcmp(action,"release")||!strcmp(action,"asrrelease");
        return read_release(r,is_meta,is_asr?2:0);
    }
    if(parts(r->path,room,channel,action)&&!strcmp(channel,"board")&&(!strcmp(action,"event")||!strcmp(action,"eventimage")||!strcmp(action,"taskfeedback"))){
        char key[65];
        if(!room_key(room,key)||!constant_equal(key,r->device))return message(403,"denied");
        return !strcmp(action,"eventimage")?board_image_event(r,room):board_event(r,room,!strcmp(action,"taskfeedback"));
    }
    if(parts(r->path,room,channel,action)&&!strcmp(channel,"board")&&!strcmp(action,"replies")){
        char key[65];if(!room_key(room,key)||!constant_equal(key,r->device))return message(403,"denied");
        return r->length?message(400,"replies"):board_replies(room);
    }
    if(parts(r->path,room,channel,action)&&!strcmp(channel,"api")&&(!strcmp(action,"reply")||!strcmp(action,"replydisplay")||!strcmp(action,"replyhistory")||!strcmp(action,"inbox")||!strcmp(action,"chatclear")||!strcmp(action,"inboxdelete")||!strcmp(action,"inboximage")||!strcmp(action,"messagepolicy"))){
        char user[32];
        if(strcmp(r->client,"1")||!permitted(r->token,room,0,user))return message(403,"denied");
        if(!strcmp(action,"chatclear"))return clear_conversation(r,room,user);
        if(!strcmp(action,"inboxdelete"))return delete_inbox_entry(r,room,user);
        if(!strcmp(action,"reply")||!strcmp(action,"replydisplay"))return save_teacher_reply(r,room,!strcmp(action,"replydisplay"));
        long long before=INT64_MAX;
        if((!strcmp(action,"replyhistory")||!strcmp(action,"inbox"))&&r->rev[0]){
            if(strspn(r->rev,"0123456789")!=strlen(r->rev)||(before=strtoll(r->rev,NULL,10))<=0)
                return message(400,"cursor");
        }
        if(!strcmp(action,"replyhistory")){
            if(r->length==5&&!memcmp(r->body,"stamp",5))return reply_stamp(room,user);
            int receipts=r->length==4&&!memcmp(r->body,"read",4);
            return r->length&&!receipts?message(400,"replyhistory"):teacher_reply_history(room,user,receipts,before);
        }
        if(!strcmp(action,"inboximage"))return inbox_image(r,room);
        if(!strcmp(action,"messagepolicy"))return message_policy(r,room);
        return room_inbox(room,user,r->length==6&&!memcmp(r->body,"images",6),before);
    }
    if(parts(r->path,room,channel,action)&&!strncmp(action,"file",4)&&
       (!strcmp(channel,"api")||!strcmp(channel,"board")))
        return classroom_file(r,room,!strcmp(channel,"board"),action);
    if(parts(r->path,room,channel,action)&&(!strcmp(channel,"station")||!strcmp(channel,"call")))return call_request(r,room,channel,action);
    if(parts(r->path,room,channel,action))return room_request(r,room,channel,action);
    return message(404,"route");
}
