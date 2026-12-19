// SQLite 连接由多个请求线程共享。带 locked 后缀的内部操作复用外层锁，事务内不要等待白板网络回执。
#include "board.h"
#include <sqlite3.h>
#include <openssl/crypto.h>
#include <openssl/evp.h>
#include <openssl/rand.h>
#include <openssl/sha.h>
#include <ctype.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

static sqlite3 *db;
static pthread_mutex_t lock=PTHREAD_MUTEX_INITIALIZER;
const char *dbpath="state/db/classboard.db";

// 仅统计队列长度，不向管理界面暴露推送密钥或消息内容。
int bark_backlog(void){
    sqlite3_stmt *query=NULL;
    int count=-1;
    pthread_mutex_lock(&lock);
    if(sqlite3_prepare_v2(db,"SELECT count(*) FROM bark_queue",-1,&query,NULL)==SQLITE_OK &&
       sqlite3_step(query)==SQLITE_ROW)count=sqlite3_column_int(query,0);
    sqlite3_finalize(query);
    pthread_mutex_unlock(&lock);
    return count;
}
void random_hex(char *out,int n){
    static const char digits[]="0123456789abcdef";
    unsigned char buf[32];
    if(n<1 || n>32 || RAND_bytes(buf,n)!=1) abort();
    for(int i=0;i<n;i++){out[2*i]=digits[buf[i]>>4];out[2*i+1]=digits[buf[i]&15];}
    out[2*n]=0;
}
int is_hex(const char *s,size_t n){return strlen(s)==n && strspn(s,"0123456789abcdef")==n;}
int identifier(const char *s){
    size_t n=strlen(s);return n>0 && n<32 && isalnum((unsigned char)s[0]) &&
        strspn(s,"abcdefghijklmnopqrstuvwxyz0123456789-")==n;
}
int room_id(const char *s){return identifier(s);}
int good_label(const char *s){
    size_t n=strlen(s);if(!n||n>96)return 0;
    for(size_t i=0;i<n;i++)if((unsigned char)s[i]<32||s[i]==127)return 0;
    return 1;
}
int constant_equal(const char *a,const char *b){
    size_t n=strlen(a);return n && n==strlen(b) && CRYPTO_memcmp(a,b,n)==0;
}
/* All database operations run under lock. Bind every external value. */
static sqlite3_stmt *statement(const char *sql){
    sqlite3_stmt *s=NULL;
    if(sqlite3_prepare_v2(db,sql,-1,&s,NULL)!=SQLITE_OK) return NULL;
    return s;
}
static void bindstr(sqlite3_stmt *s,int i,const char *v){sqlite3_bind_text(s,i,v,-1,SQLITE_TRANSIENT);}
static const char *value(sqlite3_stmt *s,int i){const unsigned char *v=sqlite3_column_text(s,i);return v?(const char *)v:"";}
static int done(sqlite3_stmt *s){int rc=sqlite3_step(s);sqlite3_finalize(s);return rc==SQLITE_DONE;}
static int sql(const char *q){return sqlite3_exec(db,q,NULL,NULL,NULL)==SQLITE_OK;}
// 新装与原地升级共用入口。依赖新增列的索引和触发器必须在旧表补列之后创建。
int storage_open(void){
    if(sqlite3_open(dbpath,&db)!=SQLITE_OK)return 0;
    sqlite3_busy_timeout(db,5000);
    if(!sql("PRAGMA foreign_keys=ON; PRAGMA journal_mode=WAL;"
        "CREATE TABLE IF NOT EXISTS rooms(id TEXT PRIMARY KEY,label TEXT NOT NULL,secret TEXT NOT NULL);"
        "CREATE TABLE IF NOT EXISTS board_accounts(room TEXT PRIMARY KEY REFERENCES rooms(id) ON DELETE CASCADE,salt TEXT NOT NULL,hash TEXT NOT NULL);"
        "CREATE TABLE IF NOT EXISTS users(id TEXT PRIMARY KEY,salt TEXT NOT NULL,hash TEXT NOT NULL,enabled INTEGER NOT NULL,admin INTEGER NOT NULL);"
        "CREATE TABLE IF NOT EXISTS grants(uid TEXT REFERENCES users(id),room TEXT REFERENCES rooms(id),PRIMARY KEY(uid,room));"
        "CREATE TABLE IF NOT EXISTS tokens(hash TEXT PRIMARY KEY,uid TEXT REFERENCES users(id),expires INTEGER);"
        "CREATE TABLE IF NOT EXISTS pending(id TEXT PRIMARY KEY,uid TEXT NOT NULL,room TEXT NOT NULL,action TEXT NOT NULL,body BLOB NOT NULL,expires INTEGER NOT NULL);"
        "CREATE TABLE IF NOT EXISTS quiet(room TEXT PRIMARY KEY,start INTEGER,end INTEGER,tz INTEGER,manual INTEGER NOT NULL DEFAULT 0);"
        "CREATE TABLE IF NOT EXISTS room_message_policy(room TEXT PRIMARY KEY REFERENCES rooms(id) ON DELETE CASCADE,blocked INTEGER NOT NULL CHECK(blocked IN (0,1)));"
        "CREATE TABLE IF NOT EXISTS inbox(seq INTEGER PRIMARY KEY AUTOINCREMENT,room TEXT NOT NULL,event TEXT NOT NULL,body TEXT NOT NULL,created INTEGER NOT NULL,UNIQUE(room,event));"
        "CREATE INDEX IF NOT EXISTS inbox_room ON inbox(room,seq DESC);"
        "CREATE TABLE IF NOT EXISTS teacher_replies(seq INTEGER PRIMARY KEY AUTOINCREMENT,room TEXT NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,source INTEGER NOT NULL,nonce TEXT NOT NULL,body TEXT NOT NULL,created INTEGER NOT NULL,mode INTEGER NOT NULL DEFAULT 0,read_at INTEGER NOT NULL DEFAULT 0,UNIQUE(room,nonce));"
        "CREATE INDEX IF NOT EXISTS teacher_replies_room ON teacher_replies(room,seq DESC);"
        "CREATE INDEX IF NOT EXISTS chat_received_time ON inbox(room,created DESC,seq DESC);"
        "CREATE TABLE IF NOT EXISTS chat_limits(room TEXT NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,uid TEXT NOT NULL,received INTEGER NOT NULL,sent INTEGER NOT NULL,PRIMARY KEY(room,uid));"
        "CREATE TRIGGER IF NOT EXISTS drop_chat_limits AFTER DELETE ON users BEGIN DELETE FROM chat_limits WHERE uid=OLD.id; END;"
        "CREATE TABLE IF NOT EXISTS inbox_hidden(uid TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,seq INTEGER NOT NULL REFERENCES inbox(seq) ON DELETE CASCADE,PRIMARY KEY(uid,seq));"
        "CREATE TABLE IF NOT EXISTS inbox_images(seq INTEGER PRIMARY KEY REFERENCES inbox(seq) ON DELETE CASCADE,type INTEGER NOT NULL,data BLOB NOT NULL);"
        "DROP TRIGGER IF EXISTS inbox_push;"
        "CREATE TABLE IF NOT EXISTS bark_subscriptions(uid TEXT PRIMARY KEY REFERENCES users(id),device_key TEXT NOT NULL);"
        "CREATE TABLE IF NOT EXISTS bark_queue(seq INTEGER NOT NULL REFERENCES inbox(seq) ON DELETE CASCADE,uid TEXT NOT NULL REFERENCES bark_subscriptions(uid) ON DELETE CASCADE,attempts INTEGER NOT NULL DEFAULT 0,next INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(seq,uid));"
        "CREATE TRIGGER IF NOT EXISTS inbox_bark AFTER INSERT ON inbox BEGIN "
        "INSERT INTO bark_queue(seq,uid) SELECT new.seq,b.uid FROM bark_subscriptions b JOIN users u ON u.id=b.uid AND u.enabled=1 JOIN grants g ON g.uid=b.uid AND g.room=new.room; END;"
        "CREATE TRIGGER IF NOT EXISTS bark_changed AFTER UPDATE OF device_key ON bark_subscriptions WHEN new.device_key<>old.device_key BEGIN "
        "DELETE FROM bark_queue WHERE uid=old.uid; END;"
        "CREATE INDEX IF NOT EXISTS token_user ON tokens(uid);"
        "CREATE TABLE IF NOT EXISTS network(id INTEGER PRIMARY KEY,ip TEXT NOT NULL,port INTEGER NOT NULL,publicip TEXT NOT NULL);"))return 0;
    sqlite3_stmt *mode=statement("SELECT mode FROM teacher_replies LIMIT 0");
    if(mode)sqlite3_finalize(mode);
    else if(!sql("ALTER TABLE teacher_replies ADD COLUMN mode INTEGER NOT NULL DEFAULT 0"))return 0;
    if(!sql("CREATE INDEX IF NOT EXISTS chat_sent_time ON teacher_replies(room,mode,created DESC,seq DESC)"))return 0;
    sqlite3_stmt *read_at=statement("SELECT read_at FROM teacher_replies LIMIT 0");
    if(read_at)sqlite3_finalize(read_at);
    else if(!sql("ALTER TABLE teacher_replies ADD COLUMN read_at INTEGER NOT NULL DEFAULT 0"))return 0;
    sqlite3_stmt *room_owner=statement("SELECT owner FROM rooms LIMIT 0");
    if(room_owner)sqlite3_finalize(room_owner);
    else if(!sql("ALTER TABLE rooms ADD COLUMN owner TEXT NOT NULL DEFAULT ''"))return 0;
    // 旧库新增列默认为关闭，升级不改变已有每日时段，也不自动开启即时免打扰。
    sqlite3_stmt *quiet_manual=statement("SELECT manual FROM quiet LIMIT 0");
    if(quiet_manual)sqlite3_finalize(quiet_manual);
    else if(!sql("ALTER TABLE quiet ADD COLUMN manual INTEGER NOT NULL DEFAULT 0"))return 0;
    return sql("CREATE TABLE IF NOT EXISTS reply_reads(room TEXT PRIMARY KEY REFERENCES rooms(id) ON DELETE CASCADE,version INTEGER NOT NULL);"
               "CREATE TRIGGER IF NOT EXISTS bump_reads AFTER UPDATE OF read_at ON teacher_replies WHEN new.read_at<>old.read_at BEGIN "
               "INSERT INTO reply_reads VALUES(new.room,1) ON CONFLICT(room) DO UPDATE SET version=version+1; END;");
}
int config_store(const Network *cfg){
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("INSERT OR REPLACE INTO network VALUES(1,?,?,?)");
    bindstr(s,1,cfg->ip);sqlite3_bind_int(s,2,cfg->port);bindstr(s,3,cfg->public_ip);
    int ok=done(s);pthread_mutex_unlock(&lock);return ok;
}
int config_load(Network *cfg){
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("SELECT ip,port,publicip FROM network WHERE id=1");
    int ok=sqlite3_step(s)==SQLITE_ROW;
    if(ok){snprintf(cfg->ip,sizeof cfg->ip,"%s",value(s,0));cfg->port=sqlite3_column_int(s,1);snprintf(cfg->public_ip,sizeof cfg->public_ip,"%s",value(s,2));}
    sqlite3_finalize(s);pthread_mutex_unlock(&lock);return ok;
}
int room_save(const char *id,const char *label,const char *key,int create){
    if(!room_id(id)||!good_label(label)||(key&&!is_hex(key,64)))return 400;
    char generated[65];if(!key){random_hex(generated,32);key=generated;}
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement(create?"INSERT INTO rooms(label,id,secret) VALUES(?,?,?)":"UPDATE rooms SET label=? WHERE id=?");
    bindstr(s,1,label);bindstr(s,2,id);if(create)bindstr(s,3,key);
    int ok=done(s),changed=sqlite3_changes(db);
    pthread_mutex_unlock(&lock);return !ok?409:changed?200:404;
}
int room_key(const char *id,char out[65]){
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("SELECT secret FROM rooms WHERE id=?");bindstr(s,1,id);
    int found=sqlite3_step(s)==SQLITE_ROW;
    if(found)snprintf(out,65,"%s",value(s,0));
    sqlite3_finalize(s);pthread_mutex_unlock(&lock);return found;
}
static char *listing(const char *query,const char *user,int cols){
    char *result=NULL;size_t size=0;FILE *stream=open_memstream(&result,&size);
    if(!stream)return NULL;
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement(query);if(s&&user)bindstr(s,1,user);
    int rc=SQLITE_ERROR;
    while(s&&(rc=sqlite3_step(s))==SQLITE_ROW){
        for(int i=0;i<cols;i++)fprintf(stream,"%s%s",i?"\t":"",value(s,i));
        fputc('\n',stream);
    }
    sqlite3_finalize(s);pthread_mutex_unlock(&lock);
    if(fclose(stream)!=0||rc!=SQLITE_DONE){free(result);return NULL;}
    return result;
}
char *room_list(const char *user){
    return user?listing("SELECT id,label FROM rooms JOIN grants ON id=room WHERE uid=? ORDER BY id",user,2):
        listing("SELECT id,label FROM rooms ORDER BY id",NULL,2);
}
char *user_list(void){
    return listing("SELECT id,enabled,coalesce((SELECT group_concat(room,',') FROM grants WHERE uid=id),'') FROM users WHERE admin=0 ORDER BY id",NULL,3);
}
static int derive(const char *password,const char *salt,char out[65]){
    unsigned char hash[32];if(!PKCS5_PBKDF2_HMAC(password,(int)strlen(password),(const unsigned char*)salt,32,600000,EVP_sha256(),32,hash))return 0;
    for(int i=0;i<32;i++)sprintf(out+2*i,"%02x",hash[i]);
    OPENSSL_cleanse(hash,sizeof hash);return 1;
}
int board_has_account(const char *room){
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("SELECT 1 FROM board_accounts WHERE room=?");
    int exists=0;
    if(s){bindstr(s,1,room);exists=sqlite3_step(s)==SQLITE_ROW;sqlite3_finalize(s);}
    pthread_mutex_unlock(&lock);
    return exists;
}
int board_password_save(const char *room,const char *password){
    size_t length=strlen(password),characters=0;
    for(size_t i=0;i<length;i++)if(((unsigned char)password[i]&0xc0)!=0x80)characters++;
    if(!identifier(room)||characters<10||length>128)return 400;
    char salt[33],hash[65],key[65];random_hex(salt,16);random_hex(key,32);
    if(!derive(password,salt,hash))return 500;
    pthread_mutex_lock(&lock);
    int result=500;
    if(sql("BEGIN IMMEDIATE")){
        sqlite3_stmt *s=statement("UPDATE rooms SET secret=? WHERE id=?");
        if(s){
            bindstr(s,1,key);bindstr(s,2,room);
            if(done(s)){
                if(!sqlite3_changes(db))result=404;
                else{
                    s=statement("INSERT INTO board_accounts(room,salt,hash) VALUES(?,?,?) "
                                "ON CONFLICT(room) DO UPDATE SET salt=excluded.salt,hash=excluded.hash");
                    if(s){
                        bindstr(s,1,room);bindstr(s,2,salt);bindstr(s,3,hash);
                        if(done(s)&&sql("COMMIT"))result=200;
                    }
                }
            }
        }
        if(result!=200)sql("ROLLBACK");
    }
    pthread_mutex_unlock(&lock);
    OPENSSL_cleanse(hash,sizeof hash);OPENSSL_cleanse(key,sizeof key);
    return result;
}
int board_authenticate(const char *room,const char *password,char key[65]){
    if(!identifier(room)||strlen(password)>128)return 403;
    char salt[33]="00000000000000000000000000000000",stored[65]="",computed[65];
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("SELECT salt,hash FROM board_accounts WHERE room=?");
    if(s){
        bindstr(s,1,room);
        if(sqlite3_step(s)==SQLITE_ROW){
            snprintf(salt,sizeof salt,"%s",value(s,0));snprintf(stored,sizeof stored,"%s",value(s,1));
        }
        sqlite3_finalize(s);
    }
    pthread_mutex_unlock(&lock);
    int verified=derive(password,salt,computed)&&constant_equal(stored,computed);
    OPENSSL_cleanse(computed,sizeof computed);
    if(!verified)return 403;
    int result=403;
    pthread_mutex_lock(&lock);
    s=statement("SELECT secret FROM rooms JOIN board_accounts ON room=id WHERE room=? AND hash=?");
    if(s){
        bindstr(s,1,room);bindstr(s,2,stored);
        if(sqlite3_step(s)==SQLITE_ROW){snprintf(key,65,"%s",value(s,0));result=200;}
        sqlite3_finalize(s);
    }
    pthread_mutex_unlock(&lock);OPENSSL_cleanse(stored,sizeof stored);return result;
}
static void token_digest(const char *token,char out[65]){
    unsigned char hash[32];SHA256((const unsigned char*)token,strlen(token),hash);
    for(int i=0;i<32;i++)sprintf(out+2*i,"%02x",hash[i]);
}
int account_save(const char *name,const char *password,const char *rooms,int enabled,int create,int admin){
    if(!identifier(name)||(!admin&&!strcmp(name,"admin"))||strlen(rooms)>4096)return 400;
    size_t n=strlen(password);
    size_t chars=0;
    for(size_t i=0;i<n;i++)if(((unsigned char)password[i]&0xC0)!=0x80)chars++;
    if((n||create||admin)&&(chars<10||n>128))return 400;
    char salt[33]="",hash[65]="";
    if(n){random_hex(salt,16);if(!derive(password,salt,hash))return 500;}
    char *grants=strdup(rooms);if(!grants)return 500;
    pthread_mutex_lock(&lock);
    int ok=sql("BEGIN IMMEDIATE"),result=500;
    if(!ok)goto finish;
    sqlite3_stmt *s=statement(create?"INSERT INTO users(salt,hash,enabled,id,admin) VALUES(?,?,?,?,?)":
        "UPDATE users SET salt=CASE WHEN ?1='' THEN salt ELSE ?1 END,hash=CASE WHEN ?2='' THEN hash ELSE ?2 END,enabled=?3 WHERE id=?4 AND admin=?5");
    bindstr(s,1,salt);bindstr(s,2,hash);sqlite3_bind_int(s,3,enabled);bindstr(s,4,name);sqlite3_bind_int(s,5,admin);
    if(!done(s)||!sqlite3_changes(db)){result=create?409:404;goto rollback;}
    s=statement("DELETE FROM grants WHERE uid=?");bindstr(s,1,name);if(!done(s))goto rollback;
    char *save=NULL;
    for(char *r=strtok_r(grants,",",&save);r;r=strtok_r(NULL,",",&save)){
        if(!room_id(r)){result=400;goto rollback;}
        s=statement("INSERT INTO grants(uid,room) VALUES(?,?)");bindstr(s,1,name);bindstr(s,2,r);
        if(!done(s)){result=400;goto rollback;}
    }
    s=statement("DELETE FROM pending WHERE uid=? AND (?=0 OR NOT EXISTS (SELECT 1 FROM grants g WHERE g.uid=pending.uid AND g.room=pending.room))");
    bindstr(s,1,name);sqlite3_bind_int(s,2,enabled);if(!done(s))goto rollback;
    if(n||!enabled){
        s=statement("DELETE FROM tokens WHERE uid=?");bindstr(s,1,name);if(!done(s))goto rollback;
    }
    if(sql("COMMIT")){result=200;goto finish;}
rollback:
    sql("ROLLBACK");
finish:
    pthread_mutex_unlock(&lock);free(grants);OPENSSL_cleanse(hash,sizeof hash);return result;
}
// 教师自助注册：只允许创建普通启用账号，禁止占用 admin 或覆盖已有账号，并直接签发 30 天会话。
int account_register(const char *name,const char *password,char token[33]){
    if(!identifier(name)||!strcmp(name,"admin"))return 400;
    size_t n=strlen(password),chars=0;
    for(size_t i=0;i<n;i++)if(((unsigned char)password[i]&0xC0)!=0x80)chars++;
    if(chars<10||n>128)return 400;
    char salt[33],hash[65],digest[65];
    random_hex(salt,16);
    if(!derive(password,salt,hash))return 500;
    random_hex(token,16);token_digest(token,digest);
    pthread_mutex_lock(&lock);
    int result=500;
    if(sql("BEGIN IMMEDIATE")){
        sqlite3_stmt *chk=statement("SELECT 1 FROM users WHERE id=?");
        int exists=0;
        if(chk){bindstr(chk,1,name);exists=sqlite3_step(chk)==SQLITE_ROW;sqlite3_finalize(chk);}
        if(exists){result=409;}
        else{
            sqlite3_stmt *s=statement("INSERT INTO users(id,salt,hash,enabled,admin) VALUES(?,?,?,1,0)");
            if(s){
                bindstr(s,1,name);bindstr(s,2,salt);bindstr(s,3,hash);
                if(done(s)){
                    sql("DELETE FROM tokens WHERE expires<=CAST(strftime('%s','now') AS INTEGER)");
                    s=statement("INSERT INTO tokens(hash,uid,expires) VALUES(?,?,CAST(strftime('%s','now') AS INTEGER)+?)");
                    if(s){
                        bindstr(s,1,digest);bindstr(s,2,name);sqlite3_bind_int(s,3,30*86400);
                        if(done(s)&&sql("COMMIT"))result=200;
                    }
                }
            }
        }
        if(result!=200)sql("ROLLBACK");
    }
    pthread_mutex_unlock(&lock);
    if(result!=200)token[0]=0;
    OPENSSL_cleanse(hash,sizeof hash);OPENSSL_cleanse(digest,sizeof digest);
    return result;
}
// 仅返回由该教师账号注册归属的教室列表（id、名称、是否已配置白板密码），与管理员授权的公用教室区分。
char *teacher_owned_rooms(const char *user){
    if(!identifier(user))return NULL;
    return listing("SELECT r.id,r.label,CASE WHEN b.room IS NOT NULL THEN 1 ELSE 0 END FROM rooms r LEFT JOIN board_accounts b ON b.room=r.id WHERE r.owner=? ORDER BY r.id",user,3);
}
// 教师工作台注册新教室：原子写入教室、归属者授权和白板登录密码，防止出现无主或无密码的半成品教室。
int teacher_room_create(const char *user,const char *id,const char *label,const char *password){
    if(!identifier(user)||!room_id(id)||!good_label(label))return 400;
    size_t n=strlen(password),chars=0;
    for(size_t i=0;i<n;i++)if(((unsigned char)password[i]&0xC0)!=0x80)chars++;
    if(chars<10||n>128)return 400;
    char salt[33],hash[65],secret[65];
    random_hex(salt,16);random_hex(secret,32);
    if(!derive(password,salt,hash))return 500;
    pthread_mutex_lock(&lock);
    int result=500;
    if(sql("BEGIN IMMEDIATE")){
        sqlite3_stmt *chk=statement("SELECT 1 FROM rooms WHERE id=?");
        int exists=0;
        if(chk){bindstr(chk,1,id);exists=sqlite3_step(chk)==SQLITE_ROW;sqlite3_finalize(chk);}
        if(exists){result=409;}
        else{
            sqlite3_stmt *s=statement("INSERT INTO rooms(id,label,secret,owner) VALUES(?,?,?,?)");
            if(s){
                bindstr(s,1,id);bindstr(s,2,label);bindstr(s,3,secret);bindstr(s,4,user);
                if(done(s)){
                    s=statement("INSERT INTO grants(uid,room) VALUES(?,?)");
                    if(s){
                        bindstr(s,1,user);bindstr(s,2,id);
                        if(done(s)){
                            s=statement("INSERT INTO board_accounts(room,salt,hash) VALUES(?,?,?)");
                            if(s){
                                bindstr(s,1,id);bindstr(s,2,salt);bindstr(s,3,hash);
                                if(done(s)&&sql("COMMIT"))result=200;
                            }
                        }
                    }
                }
            }
        }
        if(result!=200)sql("ROLLBACK");
    }
    pthread_mutex_unlock(&lock);
    OPENSSL_cleanse(hash,sizeof hash);OPENSSL_cleanse(secret,sizeof secret);
    return result;
}
int teacher_room_rename(const char *user,const char *id,const char *label){
    if(!identifier(user)||!room_id(id)||!good_label(label))return 400;
    pthread_mutex_lock(&lock);
    int result=500;
    sqlite3_stmt *chk=statement("SELECT owner FROM rooms WHERE id=?");
    if(chk){
        bindstr(chk,1,id);
        int row=sqlite3_step(chk);
        if(row!=SQLITE_ROW){result=404;sqlite3_finalize(chk);}
        else if(strcmp(value(chk,0),user)!=0){result=403;sqlite3_finalize(chk);}
        else{
            sqlite3_finalize(chk);
            sqlite3_stmt *s=statement("UPDATE rooms SET label=? WHERE id=? AND owner=?");
            if(s){bindstr(s,1,label);bindstr(s,2,id);bindstr(s,3,user);result=done(s)&&sqlite3_changes(db)?200:500;}
        }
    }
    pthread_mutex_unlock(&lock);
    return result;
}
int teacher_board_password_save(const char *user,const char *id,const char *password){
    if(!identifier(user)||!room_id(id))return 400;
    size_t n=strlen(password),chars=0;
    for(size_t i=0;i<n;i++)if(((unsigned char)password[i]&0xC0)!=0x80)chars++;
    if(chars<10||n>128)return 400;
    char salt[33],hash[65],secret[65];
    random_hex(salt,16);random_hex(secret,32);
    if(!derive(password,salt,hash))return 500;
    pthread_mutex_lock(&lock);
    int result=500;
    if(sql("BEGIN IMMEDIATE")){
        sqlite3_stmt *chk=statement("SELECT owner FROM rooms WHERE id=?");
        if(chk){
            bindstr(chk,1,id);
            int row=sqlite3_step(chk);
            if(row!=SQLITE_ROW){result=404;sqlite3_finalize(chk);}
            else if(strcmp(value(chk,0),user)!=0){result=403;sqlite3_finalize(chk);}
            else{
                sqlite3_finalize(chk);
                sqlite3_stmt *s=statement("UPDATE rooms SET secret=? WHERE id=? AND owner=?");
                if(s){
                    bindstr(s,1,secret);bindstr(s,2,id);bindstr(s,3,user);
                    if(done(s)&&sqlite3_changes(db)){
                        s=statement("INSERT INTO board_accounts(room,salt,hash) VALUES(?,?,?) "
                                    "ON CONFLICT(room) DO UPDATE SET salt=excluded.salt,hash=excluded.hash");
                        if(s){
                            bindstr(s,1,id);bindstr(s,2,salt);bindstr(s,3,hash);
                            if(done(s)&&sql("COMMIT"))result=200;
                        }
                    }
                }
            }
        }
        if(result!=200)sql("ROLLBACK");
    }
    pthread_mutex_unlock(&lock);
    OPENSSL_cleanse(hash,sizeof hash);OPENSSL_cleanse(secret,sizeof secret);
    return result;
}
// 删除教师名下教室：必须先清理无外键级联的 grants/pending/quiet/inbox，再删除 rooms 触发其余级联清理。
int teacher_room_delete(const char *user,const char *id){
    if(!identifier(user)||!room_id(id))return 400;
    pthread_mutex_lock(&lock);
    int result=500;
    if(sql("BEGIN IMMEDIATE")){
        sqlite3_stmt *chk=statement("SELECT owner FROM rooms WHERE id=?");
        if(chk){
            bindstr(chk,1,id);
            int row=sqlite3_step(chk);
            if(row!=SQLITE_ROW){result=404;sqlite3_finalize(chk);}
            else if(strcmp(value(chk,0),user)!=0){result=403;sqlite3_finalize(chk);}
            else{
                sqlite3_finalize(chk);
                int ok=1;
                const char *cleanups[]={"DELETE FROM grants WHERE room=?","DELETE FROM pending WHERE room=?","DELETE FROM quiet WHERE room=?","DELETE FROM inbox WHERE room=?"};
                for(size_t i=0;ok&&i<sizeof cleanups/sizeof cleanups[0];i++){
                    sqlite3_stmt *s=statement(cleanups[i]);
                    if(!s){ok=0;break;}
                    bindstr(s,1,id);ok=done(s);
                }
                if(ok){
                    sqlite3_stmt *s=statement("DELETE FROM rooms WHERE id=? AND owner=?");
                    if(s){bindstr(s,1,id);bindstr(s,2,user);ok=done(s)&&sqlite3_changes(db);}
                    else ok=0;
                }
                if(ok&&sql("COMMIT"))result=200;
            }
        }
        if(result!=200)sql("ROLLBACK");
    }
    pthread_mutex_unlock(&lock);
    return result;
}
int authenticate(const char *name,const char *password,int admin,char token[33]){
    if(!identifier(name)||strlen(password)>128)return 403;
    char salt[33]="00000000000000000000000000000000",stored[65]="",computed[65],digest[65];
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("SELECT salt,hash FROM users WHERE id=? AND enabled=1 AND admin=?");
    bindstr(s,1,name);sqlite3_bind_int(s,2,admin);
    if(sqlite3_step(s)==SQLITE_ROW){snprintf(salt,sizeof salt,"%s",value(s,0));snprintf(stored,sizeof stored,"%s",value(s,1));}
    sqlite3_finalize(s);pthread_mutex_unlock(&lock);
    if(!derive(password,salt,computed)||!constant_equal(stored,computed))return 403;
    random_hex(token,16);token_digest(token,digest);
    pthread_mutex_lock(&lock);
    sql("DELETE FROM tokens WHERE expires<=CAST(strftime('%s','now') AS INTEGER)");
    s=statement("INSERT INTO tokens SELECT ?,id,CAST(strftime('%s','now') AS INTEGER)+? FROM users WHERE id=? AND enabled=1 AND hash=? AND admin=?");
    bindstr(s,1,digest);sqlite3_bind_int(s,2,admin?8*3600:30*86400);bindstr(s,3,name);bindstr(s,4,stored);sqlite3_bind_int(s,5,admin);
    int ok=done(s)&&sqlite3_changes(db)==1;pthread_mutex_unlock(&lock);return ok?200:403;
}
int permitted(const char *token,const char *room,int admin,char user[32]){
    if(!is_hex(token,32))return 0;
    char digest[65];token_digest(token,digest);
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("SELECT id FROM users JOIN tokens ON uid=id WHERE tokens.hash=? AND expires>CAST(strftime('%s','now') AS INTEGER) AND enabled=1 AND admin=? AND (?3='' OR EXISTS(SELECT 1 FROM grants WHERE uid=id AND room=?3))");
    bindstr(s,1,digest);sqlite3_bind_int(s,2,admin);bindstr(s,3,room?room:"");
    int ok=sqlite3_step(s)==SQLITE_ROW;if(ok && user)snprintf(user,32,"%s",value(s,0));
    sqlite3_finalize(s);pthread_mutex_unlock(&lock);return ok;
}
void logout(const char *token){
    char digest[65];token_digest(token,digest);pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("DELETE FROM tokens WHERE hash=?");bindstr(s,1,digest);done(s);pthread_mutex_unlock(&lock);
}

/* Deferred messages are claimed once, before leaving the server. */
Reply defer_message(Request *r,const char *room,const char *action,int ttl){
    char user[32];
    if(!permitted(r->token,room,0,user))return message(403,"account");
    if(!r->length||r->length>MEDIA_LIMIT)return message(413,"size");
    char id[17];random_hex(id,8);
    pthread_mutex_lock(&lock);
    sql("DELETE FROM pending WHERE expires<=CAST(strftime('%s','now') AS INTEGER)");
    sqlite3_stmt *s=statement("INSERT INTO pending SELECT ?,?,?,?,?,CAST(strftime('%s','now') AS INTEGER)+? WHERE (SELECT count(*) FROM pending WHERE room=?)<24 AND (SELECT coalesce(sum(length(body)),0) FROM pending)+?<=67108864");
    int ok=0,stored=0;
    if(s){bindstr(s,1,id);bindstr(s,2,user);bindstr(s,3,room);bindstr(s,4,action);
        sqlite3_bind_blob(s,5,r->body,(int)r->length,SQLITE_TRANSIENT);sqlite3_bind_int(s,6,ttl);
        bindstr(s,7,room);sqlite3_bind_int(s,8,(int)r->length);ok=done(s);stored=sqlite3_changes(db);}
    pthread_mutex_unlock(&lock);
    return message(!ok?500:!stored?413:202,!ok?"storage":!stored?"queue-full":id);
}
Reply claim_pending(const char *room,int revision){
    Reply reply=message(204,"");
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("SELECT p.id,p.action,p.body,p.expires-CAST(strftime('%s','now') AS INTEGER) FROM pending p JOIN users u ON u.id=p.uid AND u.enabled=1 JOIN grants g ON g.uid=p.uid AND g.room=p.room WHERE p.room=? AND p.expires>CAST(strftime('%s','now') AS INTEGER) ORDER BY p.rowid LIMIT 1");
    char id[17]="";
    if(s){bindstr(s,1,room);if(sqlite3_step(s)==SQLITE_ROW){
        snprintf(id,sizeof id,"%s",value(s,0));
        int sec=sqlite3_column_int(s,3);char header[100];
        int n=snprintf(header,sizeof header,"%s|%s|%d|%d\n",id,value(s,1),revision,sec>8?8000:sec*1000);
        int len=sqlite3_column_bytes(s,2);
        unsigned char *data=malloc((size_t)n+len);
        if(data){memcpy(data,header,n);memcpy(data+n,sqlite3_column_blob(s,2),len);
            reply=(Reply){.code=200,.type="application/octet-stream",.data=data,.length=(size_t)n+len};}
    }sqlite3_finalize(s);}
    if(reply.code==200){
        s=statement("DELETE FROM pending WHERE id=?");
        if(s)bindstr(s,1,id);
        if(!s||!done(s)){free(reply.data);reply=message(500,"storage");}
    }
    pthread_mutex_unlock(&lock);return reply;
}
int quiet_period(const char *room){
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("SELECT start,end,tz,manual FROM quiet WHERE room=?");int quiet=0;
    if(s){bindstr(s,1,room);if(sqlite3_step(s)==SQLITE_ROW){
        int start=sqlite3_column_int(s,0),end=sqlite3_column_int(s,1);
        if(sqlite3_column_int(s,3))quiet=1;
        else{
            int minute=(int)((time(NULL)/60+sqlite3_column_int(s,2))%1440);
            quiet=start<end?(minute>=start&&minute<end):(start>end&&(minute>=start||minute<end));
        }
    }sqlite3_finalize(s);}
    pthread_mutex_unlock(&lock);return quiet;
}
Reply quiet_setting(Request *r,const char *room){
    int a,b,z;char extra;
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=NULL;Reply out;
    if(!r->length){
        s=statement("SELECT start,end,tz,manual FROM quiet WHERE room=?");
        char line[48]="0|0|0";if(s){bindstr(s,1,room);if(sqlite3_step(s)==SQLITE_ROW){
            int start=sqlite3_column_int(s,0),end=sqlite3_column_int(s,1),tz=sqlite3_column_int(s,2),manual=sqlite3_column_int(s,3);
            // 仅即时免打扰开启时追加第 4 段 |1，关闭时维持 3 段格式兼容旧控制端。
            if(manual)snprintf(line,sizeof line,"%d|%d|%d|1",start,end,tz);
            else snprintf(line,sizeof line,"%d|%d|%d",start,end,tz);
        }sqlite3_finalize(s);}
        out=message(200,line);
    }else if(r->length==3&&!memcmp(r->body,"now",3)){
        // 即时开启免打扰并保留已配置的每日时段。
        s=statement("INSERT INTO quiet(room,start,end,tz,manual) VALUES(?,0,0,0,1) ON CONFLICT(room) DO UPDATE SET manual=1");
        if(s)bindstr(s,1,room);
        out=s&&done(s)?message(200,"ok"):message(500,"storage");
    }else if(r->length==5&&!memcmp(r->body,"now|0",5)){
        s=statement("UPDATE quiet SET manual=0 WHERE room=?");
        if(s)bindstr(s,1,room);
        out=s&&done(s)?message(200,"ok"):message(500,"storage");
    }else if(r->length<32&&sscanf((char*)r->body,"%d|%d|%d%c",&a,&b,&z,&extra)==3&&a>=0&&b>=0&&a<1440&&b<1440&&z>=-720&&z<=840){
        // 全零明确清除两种模式。仅修改每日时段时保留当前手动开关。
        if(a==0&&b==0&&z==0){
            s=statement("INSERT OR REPLACE INTO quiet(room,start,end,tz,manual) VALUES(?,0,0,0,0)");
            if(s)bindstr(s,1,room);
        }else{
            s=statement("INSERT INTO quiet(room,start,end,tz,manual) VALUES(?,?,?,?,0) ON CONFLICT(room) DO UPDATE SET start=excluded.start,end=excluded.end,tz=excluded.tz");
            if(s){bindstr(s,1,room);sqlite3_bind_int(s,2,a);sqlite3_bind_int(s,3,b);sqlite3_bind_int(s,4,z);}
        }
        out=s&&done(s)?message(200,"ok"):message(500,"storage");
    }else out=message(400,"time");
    pthread_mutex_unlock(&lock);return out;
}

static int message_blocked_locked(const char *room){
    sqlite3_stmt *s=statement("SELECT blocked FROM room_message_policy WHERE room=?");
    if(!s)return -1;
    bindstr(s,1,room);
    int rc=sqlite3_step(s);
    int blocked=rc==SQLITE_ROW?sqlite3_column_int(s,0):rc==SQLITE_DONE?0:-1;
    sqlite3_finalize(s);
    return blocked;
}
int room_message_blocked(const char *room){
    pthread_mutex_lock(&lock);
    int blocked=message_blocked_locked(room);
    pthread_mutex_unlock(&lock);
    return blocked;
}
Reply message_policy(Request *r,const char *room){
    if(!r->length){
        int blocked=room_message_blocked(room);
        return blocked<0?message(503,"storage"):message(200,blocked?"blocked":"allowed");
    }
    int block=r->length==5&&!memcmp(r->body,"block",5);
    if(!block&&(r->length!=5||memcmp(r->body,"allow",5)))return message(400,"message-policy");
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("INSERT OR REPLACE INTO room_message_policy(room,blocked) VALUES(?,?)");
    int ok=s!=NULL;
    if(s){bindstr(s,1,room);sqlite3_bind_int(s,2,block);ok=done(s);}
    pthread_mutex_unlock(&lock);
    return ok?message(200,block?"blocked":"allowed"):message(503,"storage");
}
static Reply message_policy_failure(int blocked){
    return blocked<0?message(503,"storage"):message(423,"message-blocked");
}

// 白板断网后会用同一事件编号重投。唯一键让重复请求不会额外生成消息或推送。
static int inbox_insert(const char *room,const char *id,const char *text){
    sqlite3_stmt *s=statement("INSERT OR IGNORE INTO inbox(room,event,body,created) VALUES(?,?,?,CAST(strftime('%s','now') AS INTEGER))");
    if(!s)return 0;
    bindstr(s,1,room);bindstr(s,2,id);bindstr(s,3,text);
    return done(s);
}
Reply board_event(Request *r,const char *room,int feedback){
    if(r->length<34||r->length>1233||r->body[32]!='\n'||memchr(r->body,0,r->length))
        return message(400,"event");
    char id[33];memcpy(id,r->body,32);id[32]=0;
    if(!is_hex(id,32))return message(400,"event");
    char text[1201];size_t n=r->length-33;
    memcpy(text,r->body+33,n);text[n]=0;
    for(size_t i=0;i<n;i++)if((unsigned char)text[i]<32||text[i]==127)return message(400,"event");
    if(feedback){
        const char prefix[]="定时任务 ";
        size_t prefix_len=sizeof prefix-1;
        if(n<prefix_len+17||memcmp(text,prefix,prefix_len)||strspn(text+prefix_len,"0123456789abcdef")!=16||
           text[prefix_len+16]!=' ')return message(400,"feedback");
    }
    pthread_mutex_lock(&lock);
    int blocked=feedback?0:message_blocked_locked(room);
    if(blocked){pthread_mutex_unlock(&lock);return message_policy_failure(blocked);}
    int ok=inbox_insert(room,id,text);
    pthread_mutex_unlock(&lock);
    return message(ok?200:503,ok?"ok":"storage");
}

// 文字说明与附件在同一事务中落库，只有新插入的消息才能使用本连接最近一次插入的行号。
Reply board_image_event(Request *r,const char *room){
    if(r->length<42||r->length>INBOX_IMAGE_LIMIT+1234||r->body[32]!='\n')return message(400,"image");
    char id[33];memcpy(id,r->body,32);id[32]=0;
    if(!is_hex(id,32))return message(400,"image");
    size_t scan=r->length-33;if(scan>1201)scan=1201;
    const unsigned char *caption=r->body+33,*end=memchr(caption,'\n',scan);
    if(!end)return message(400,"image");
    for(const unsigned char *p=caption;p<end;p++)if(*p<32||*p==127)return message(400,"image");
    const unsigned char *image=end+1;size_t n=r->length-(size_t)(image-r->body);
    if(n<8||n>INBOX_IMAGE_LIMIT)return message(400,"image");
    int type=!memcmp(image,"\x89PNG\r\n\x1a\n",8)?2:image[0]==255&&image[1]==216&&image[2]==255?1:0;
    if(!type)return message(415,"image-type");
    char text[1232];snprintf(text,sizeof text,"【原图】%s%.*s",end==caption?"":" ",(int)(end-caption),caption);
    pthread_mutex_lock(&lock);
    int blocked=message_blocked_locked(room);
    if(blocked){pthread_mutex_unlock(&lock);return message_policy_failure(blocked);}
    int ok=sql("BEGIN IMMEDIATE");
    if(ok){
        ok=inbox_insert(room,id,text);
        if(ok&&sqlite3_changes(db)){
            sqlite3_stmt *s=statement("INSERT INTO inbox_images(seq,type,data) VALUES(?,?,?)");
            ok=s!=NULL;
            if(s){
                sqlite3_bind_int64(s,1,sqlite3_last_insert_rowid(db));
                sqlite3_bind_int(s,2,type);
                ok=sqlite3_bind_blob(s,3,image,(int)n,SQLITE_STATIC)==SQLITE_OK;
                if(ok)ok=done(s);else sqlite3_finalize(s);
            }
        }
        if(ok)ok=sql("COMMIT");
        if(!ok)sql("ROLLBACK");
    }
    pthread_mutex_unlock(&lock);
    return message(ok?200:503,ok?"ok":"storage");
}

Reply inbox_image(Request *r,const char *room){
    if(!r->length||r->length>19)return message(400,"image-id");
    for(size_t i=0;i<r->length;i++)if(r->body[i]<'0'||r->body[i]>'9')return message(400,"image-id");
    char id[20];memcpy(id,r->body,r->length);id[r->length]=0;
    Reply result=message(404,"image-missing");
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("SELECT a.type,a.data FROM inbox_images a JOIN inbox i ON a.seq=i.seq WHERE i.room=? AND i.seq=?");
    if(s){
        bindstr(s,1,room);bindstr(s,2,id);
        if(sqlite3_step(s)==SQLITE_ROW){
            free(result.data);int png=sqlite3_column_int(s,0)==2;
            result=bytes(200,png?"image/png":"image/jpeg",sqlite3_column_blob(s,1),(size_t)sqlite3_column_bytes(s,1));
            if(result.code==200)snprintf(result.extra,sizeof result.extra,"Content-Disposition: attachment; filename=classboard-image.%s\r\n",png?"png":"jpg");
        }
        sqlite3_finalize(s);
    }
    pthread_mutex_unlock(&lock);
    return result;
}

Reply delete_inbox_entry(Request *r,const char *room,const char *user){
    if(!r->length||r->length>19||r->body[0]<'1'||r->body[0]>'9')return message(400,"sequence");
    for(size_t i=0;i<r->length;i++)if(r->body[i]<'0'||r->body[i]>'9')return message(400,"sequence");
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("INSERT OR IGNORE INTO inbox_hidden(uid,seq) SELECT ?,seq FROM inbox WHERE room=? AND seq=?");
    int ok=0;
    if(s){
        bindstr(s,1,user);bindstr(s,2,room);bindstr(s,3,(const char *)r->body);
        ok=done(s);
    }
    pthread_mutex_unlock(&lock);
    return message(ok?200:503,ok?"deleted":"storage");
}

/* The empty uid represents the classroom display, never a teacher account.
   Cap both cursors independently so retries and stale dialogs cannot hide future rows. */
// 两个方向的序号各自增长。分别推进清空位置，不能拿一个方向的最大值覆盖另一方向。
Reply clear_conversation(const Request *r,const char *room,const char *user){
    if(!r->length||r->length>39)return message(400,"cursor");
    char input[40];
    memcpy(input,r->body,r->length);input[r->length]=0;
    size_t first=strspn(input,"0123456789");
    if(!first||first>19||input[first]!=':'||first+1>=r->length||
       r->length-first-1>19||strspn(input+first+1,"0123456789")!=r->length-first-1)return message(400,"cursor");
    input[first]=0;
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("INSERT INTO chat_limits(room,uid,received,sent) VALUES(?1,?2,"
        "min(CAST(?3 AS INTEGER),coalesce((SELECT max(seq) FROM inbox WHERE room=?1),0)),"
        "min(CAST(?4 AS INTEGER),coalesce((SELECT max(seq) FROM teacher_replies WHERE room=?1),0))) "
        "ON CONFLICT(room,uid) DO UPDATE SET received=max(received,excluded.received),sent=max(sent,excluded.sent)");
    int ok=0;
    if(s){
        bindstr(s,1,room);bindstr(s,2,user);bindstr(s,3,input);bindstr(s,4,input+first+1);
        ok=done(s);
    }
    /* Reclaim only the prefix cleared by the device AND every current teacher.
       Do not remove pending push jobs or another account's visible messages. */
    if(ok){
        const char *purge[]={
            "DELETE FROM inbox WHERE room=?1 AND seq<=(SELECT min(coalesce(c.received,0)) FROM "
            "(SELECT '' AS uid UNION SELECT uid FROM grants WHERE room=?1) a LEFT JOIN chat_limits c ON c.room=?1 AND c.uid=a.uid) "
            "AND NOT EXISTS(SELECT 1 FROM bark_queue q WHERE q.seq=inbox.seq)",
            "DELETE FROM teacher_replies WHERE room=?1 AND seq<=(SELECT min(coalesce(c.sent,0)) FROM "
            "(SELECT '' AS uid UNION SELECT uid FROM grants WHERE room=?1) a LEFT JOIN chat_limits c ON c.room=?1 AND c.uid=a.uid)"
        };
        for(int i=0;i<2;i++){
            s=statement(purge[i]);
            if(s){bindstr(s,1,room);done(s);}
        }
        sqlite3_db_release_memory(db);
    }
    pthread_mutex_unlock(&lock);
    return message(ok?200:503,ok?"cleared":"storage");
}

/* Use the same visibility predicate for the cheap poll and the full inbox.
   The grants primary key and inbox_room index allow one reverse seek per room. */
#define VISIBLE_INBOX(room_key) " AND i.seq>coalesce((SELECT received FROM chat_limits WHERE room=" room_key " AND uid=?1),0)" \
                      " AND NOT EXISTS(SELECT 1 FROM inbox_hidden h WHERE h.uid=?1 AND h.seq=i.seq)"
// 以授权教室为查询起点，保留没有消息的班级。返回零表示本账号当前没有可见来信。
char *inbox_heads(const char *user){
    return listing("SELECT g.room, coalesce((SELECT i.seq FROM inbox i WHERE i.room=g.room"
                   VISIBLE_INBOX("g.room") " ORDER BY i.seq DESC LIMIT 1),0)"
                   " FROM grants g WHERE g.uid=?1 ORDER BY g.room",user,2);
}

// before 是不含端点的上界。先按账号过滤再限制页长，避免隐藏消息挤占可见名额。
Reply room_inbox(const char *room,const char *user,int images,long long before){
    char *text=NULL;size_t n=0;
    FILE *out=open_memstream(&text,&n);
    if(!out)return message(503,"storage");
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("SELECT i.seq,i.created,i.body,a.seq IS NOT NULL FROM inbox i LEFT JOIN inbox_images a ON i.seq=a.seq WHERE i.room=?2"
                             VISIBLE_INBOX("?2") " AND i.seq<?3 ORDER BY i.seq DESC LIMIT 30");
#undef VISIBLE_INBOX
    int rc=SQLITE_ERROR;
    if(s){
        bindstr(s,1,user);bindstr(s,2,room);
        sqlite3_bind_int64(s,3,before);
        while((rc=sqlite3_step(s))==SQLITE_ROW)
            fprintf(out,"%s\t%s\t%s%s\n",value(s,0),value(s,1),value(s,2),images&&sqlite3_column_int(s,3)?"\timage":"");
        sqlite3_finalize(s);
    }
    pthread_mutex_unlock(&lock);
    int ok=fclose(out)==0&&rc==SQLITE_DONE;
    Reply res=ok?bytes(200,"text/plain; charset=utf-8",text,n):message(503,"storage");
    free(text);
    return res;
}

typedef struct ReplyInFlight {
    const char *room,*nonce;
    struct ReplyInFlight *next;
} ReplyInFlight;
static ReplyInFlight *replies_in_flight;

// 教师重发请求可能源于确认丢失。同一 nonce 只有在原消息和内容匹配时才能复用结果。
Reply save_teacher_reply(Request *r,const char *room,int display){
    // Original message sequence, stable retry ID, then one line of UTF-8.
    if(r->length<36||r->length>1253||memchr(r->body,0,r->length))return message(400,"reply");
    const char *start=(const char *)r->body,*end=start+r->length;
    const char *sep=memchr(start,'\n',r->length);
    if(!sep||sep==start||sep-start>19||end-sep<=34||sep[33]!='\n')return message(400,"reply");
    for(const char *digit=start;digit<sep;digit++)
        if(*digit<'0'||*digit>'9')return message(400,"reply");
    char source[20],nonce[33],body[1201];
    size_t source_len=(size_t)(sep-start),body_len=(size_t)(end-(sep+34));
    memcpy(source,start,source_len);source[source_len]=0;
    memcpy(nonce,sep+1,32);nonce[32]=0;
    if(!is_hex(nonce,32)||body_len>1200)return message(400,"reply");
    memcpy(body,sep+34,body_len);body[body_len]=0;
    int content=0;
    for(size_t i=0;i<body_len;i++){
        if((unsigned char)body[i]<32||body[i]==127)return message(400,"reply");
        if(body[i]!=' ')content=1;
    }
    if(!content)return message(400,"reply");
    pthread_mutex_lock(&lock);
    int code=503,shown=0;
    sqlite3_stmt *s=statement("SELECT source=? AND body=? AND mode=? FROM teacher_replies WHERE room=? AND nonce=?");
    if(s){
        bindstr(s,1,source);bindstr(s,2,body);sqlite3_bind_int(s,3,display);
        bindstr(s,4,room);bindstr(s,5,nonce);
        int rc=sqlite3_step(s);
        code=rc==SQLITE_ROW?(sqlite3_column_int(s,0)?200:409):rc==SQLITE_DONE?202:503;
        sqlite3_finalize(s);
    }
    if(code==202){
        s=statement("SELECT 1 FROM inbox WHERE room=? AND seq=?");
        if(s){
            bindstr(s,1,room);bindstr(s,2,source);
            int rc=sqlite3_step(s);
            code=rc==SQLITE_ROW?202:rc==SQLITE_DONE?404:503;
            sqlite3_finalize(s);
        }else code=503;
    }
    if(code==202){
        for(ReplyInFlight *item=replies_in_flight;item;item=item->next){
            if(!strcmp(item->room,room)&&!strcmp(item->nonce,nonce)){
                pthread_mutex_unlock(&lock);
                return message(409,"reply-in-progress");
            }
        }
    }
    if(code==202&&display){
        ReplyInFlight sending={room,nonce,replies_in_flight};
        replies_in_flight=&sending;
        pthread_mutex_unlock(&lock);
        Request text=*r;
        text.body=(unsigned char *)body;text.length=body_len;
        Reply confirmed=room_request(&text,room,"api","text");
        pthread_mutex_lock(&lock);
        ReplyInFlight **item=&replies_in_flight;
        while(*item!=&sending)item=&(*item)->next;
        *item=sending.next;
        if(confirmed.code!=200){
            pthread_mutex_unlock(&lock);
            return confirmed;
        }
        free(confirmed.data);
        shown=1;
    }
    if(code==202){
        code=503;
        s=statement("INSERT OR IGNORE INTO teacher_replies(room,source,nonce,body,created,mode) "
            "VALUES(?,?,?,?,CAST(strftime('%s','now') AS INTEGER),?)");
        if(s){
            bindstr(s,1,room);bindstr(s,2,source);bindstr(s,3,nonce);bindstr(s,4,body);sqlite3_bind_int(s,5,display);
            if(done(s))code=sqlite3_changes(db)?200:409;
        }
    }
    pthread_mutex_unlock(&lock);
    return message(code,code==200?"reply-saved":code==404?"source-missing":code==409?"reply-conflict":shown?"reply-record":"storage");
}

/* A receipt on any page invalidates the conversation, even in the same second. */
Reply reply_stamp(const char *room,const char *user){
    char stamp[72]="";
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("SELECT coalesce((SELECT max(seq) FROM teacher_replies WHERE room=?1),0),"
        "coalesce((SELECT version FROM reply_reads WHERE room=?1),0),"
        "coalesce((SELECT sent FROM chat_limits WHERE room=?1 AND uid=?2),0)");
    if(s){
        bindstr(s,1,room);bindstr(s,2,user);
        if(sqlite3_step(s)==SQLITE_ROW)snprintf(stamp,sizeof stamp,"%s:%s:%s",value(s,0),value(s,1),value(s,2));
        sqlite3_finalize(s);
    }
    pthread_mutex_unlock(&lock);
    return *stamp?message(200,stamp):message(503,"storage");
}

// read 格式在正文前增加已读时间。旧客户端仍按原列数解析，不能直接替换旧格式。
Reply teacher_reply_history(const char *room,const char *user,int receipts,long long before){
    char *text=NULL;size_t n=0;
    FILE *out=open_memstream(&text,&n);
    if(!out)return message(503,"storage");
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("SELECT seq,source,created,mode,body,read_at FROM teacher_replies WHERE room=?1 AND seq>coalesce((SELECT sent FROM chat_limits WHERE room=?1 AND uid=?2),0) AND seq<?3 ORDER BY seq DESC LIMIT 50");
    int rc=SQLITE_ERROR;
    if(s){
        bindstr(s,1,room);bindstr(s,2,user);
        sqlite3_bind_int64(s,3,before);
        while((rc=sqlite3_step(s))==SQLITE_ROW){
            fprintf(out,"%s\t%s\t%s\t%s\t",value(s,0),value(s,1),value(s,2),sqlite3_column_int(s,3)?"display":"window");
            if(receipts)fprintf(out,"%s\t",value(s,5));
            fprintf(out,"%s\n",value(s,4));
        }
        sqlite3_finalize(s);
    }
    pthread_mutex_unlock(&lock);
    int ok=fclose(out)==0&&rc==SQLITE_DONE;
    Reply res=ok?bytes(200,"text/plain; charset=utf-8",text,n):message(503,"storage");
    free(text);
    return res;
}

Reply board_replies(const char *room){
    char *text=NULL;size_t n=0;
    FILE *out=open_memstream(&text,&n);
    if(!out)return message(503,"storage");
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement("SELECT source,datetime(created,'unixepoch'),body FROM "
        "(SELECT seq,source,created,body FROM teacher_replies WHERE room=?1 AND mode=0 AND seq>coalesce((SELECT sent FROM chat_limits WHERE room=?1 AND uid=''),0) ORDER BY seq DESC LIMIT 12) ORDER BY seq");
    int rc=SQLITE_ERROR;
    if(s){
        bindstr(s,1,room);
        while((rc=sqlite3_step(s))==SQLITE_ROW)
            fprintf(out,"%s\t%s\t%s\n",value(s,0),value(s,1),value(s,2));
        sqlite3_finalize(s);
    }
    pthread_mutex_unlock(&lock);
    int ok=fclose(out)==0&&rc==SQLITE_DONE;
    Reply res=ok?bytes(200,"text/plain; charset=utf-8",text,n):message(503,"storage");
    free(text);
    return res;
}

// 同一秒内可能双向发言。时间、方向和方向内序号共同确定翻页边界。
Reply board_conversation(const char *room,const Request *r){
    /* Empty requests retain the original feed. P asks for the clear cursors too. */
    long long stamp=INT64_MAX,seq=INT64_MAX;
    int side=1;
    if(r->length){
        if(r->body[0]!='P'||r->length>=48)return message(400,"conversation");
        if(r->length>1){
            char cursor[48];memcpy(cursor,r->body,r->length);cursor[r->length]=0;
            if(strspn(cursor+1,"0123456789:")!=r->length-1)return message(400,"cursor");
            int used=0;
            if(sscanf(cursor+1,"%19lld:%1d:%19lld%n",&stamp,&side,&seq,&used)!=3||
               used!=(int)r->length-1||side>1||seq<=0)return message(400,"cursor");
        }
    }
    char *text=NULL;size_t n=0;
    FILE *out=open_memstream(&text,&n);
    if(!out)return message(503,"storage");
    pthread_mutex_lock(&lock);
    if(r->length){
        sqlite3_stmt *heads=statement("SELECT coalesce((SELECT max(seq) FROM inbox WHERE room=?1),0),"
                                      "coalesce((SELECT max(seq) FROM teacher_replies WHERE room=?1),0)");
        if(heads)bindstr(heads,1,room);
        if(!heads||sqlite3_step(heads)!=SQLITE_ROW){
            sqlite3_finalize(heads);pthread_mutex_unlock(&lock);fclose(out);free(text);
            return message(503,"storage");
        }
        fprintf(out,"%s:%s\n",value(heads,0),value(heads,1));
        sqlite3_finalize(heads);
    }
    sqlite3_stmt *s=statement("SELECT direction,seq,created,read_at,body FROM ("
        "SELECT 0 AS direction,seq,created,0 AS read_at,body FROM inbox WHERE room=?1 AND (created,0,seq)<(?2,?3,?4) AND seq>coalesce((SELECT received FROM chat_limits WHERE room=?1 AND uid=''),0) "
        "UNION ALL SELECT 1,seq,created,read_at,body FROM teacher_replies WHERE room=?1 AND mode=0 AND (created,1,seq)<(?2,?3,?4) AND seq>coalesce((SELECT sent FROM chat_limits WHERE room=?1 AND uid=''),0) "
        "ORDER BY created DESC,direction DESC,seq DESC LIMIT 24) ORDER BY created,direction,seq");
    int rc=SQLITE_ERROR;
    if(s){
        bindstr(s,1,room);sqlite3_bind_int64(s,2,stamp);sqlite3_bind_int(s,3,side);sqlite3_bind_int64(s,4,seq);
        while((rc=sqlite3_step(s))==SQLITE_ROW)
            fprintf(out,"%s\t%s\t%s\t%s\t%s\n",value(s,0),value(s,1),value(s,2),value(s,3),value(s,4));
        sqlite3_finalize(s);
    }
    pthread_mutex_unlock(&lock);
    int ok=fclose(out)==0&&rc==SQLITE_DONE;
    Reply res=ok?bytes(200,"text/plain; charset=utf-8",text,n):message(503,"storage");
    free(text);
    return res;
}

// 只确认本次实际显示过的窗口回复，重复回执不应改变首次阅读时间或触发新的刷新。
Reply mark_board_replies_read(const Request *r,const char *room){
    sqlite3_int64 ids[24];size_t count=0;
    const unsigned char *p=r->body,*end=p+r->length;
    while(p<end&&count<24){
        sqlite3_int64 id=0;
        if(*p<'1'||*p>'9')return message(400,"replyread");
        while(p<end&&*p>='0'&&*p<='9'){
            int digit=*p++-'0';
            if(id>(INT64_MAX-digit)/10)return message(400,"replyread");
            id=id*10+digit;
        }
        ids[count++]=id;
        if(p<end&&(*p++!='\n'||p==end))return message(400,"replyread");
    }
    if(!count||p!=end)return message(400,"replyread");
    pthread_mutex_lock(&lock);
    int started=sql("BEGIN"),ok=started;
    sqlite3_stmt *s=ok?statement("UPDATE teacher_replies SET read_at=CAST(strftime('%s','now') AS INTEGER) "
        "WHERE room=? AND seq=? AND mode=0 AND read_at=0"):NULL;
    ok=s!=NULL;
    for(size_t i=0;ok&&i<count;i++){
        bindstr(s,1,room);sqlite3_bind_int64(s,2,ids[i]);
        ok=sqlite3_step(s)==SQLITE_DONE;
        sqlite3_reset(s);
    }
    sqlite3_finalize(s);
    if(ok)ok=sql("COMMIT");
    if(started&&!ok)sql("ROLLBACK");
    pthread_mutex_unlock(&lock);
    return message(ok?200:503,ok?"read":"storage");
}

Reply bark_settings(Request *r){
    char user[32];
    if(strcmp(r->client,"1")||!permitted(r->token,"",0,user))return message(403,"denied");
    if(!r->length||r->length>132||memchr(r->body,0,r->length))return message(400,"bark-request");
    char request[133];memcpy(request,r->body,r->length);request[r->length]=0;
    int status=!strcmp(request,"status"),disable=!strcmp(request,"disable");
    const char *key=NULL;
    if(!status&&!disable){
        if(strncmp(request,"set\n",4))return message(400,"bark-request");
        key=request+4;
        size_t n=strlen(key);
        if(n<8||n>128||strspn(key,"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_")!=n)
            return message(400,"bark-key");
    }
    pthread_mutex_lock(&lock);
    sqlite3_stmt *s=statement(status?"SELECT 1 FROM bark_subscriptions WHERE uid=?":
        disable?"DELETE FROM bark_subscriptions WHERE uid=?":
        "INSERT INTO bark_subscriptions(uid,device_key) VALUES(?,?) ON CONFLICT(uid) DO UPDATE SET device_key=excluded.device_key");
    int ok=0,enabled=key!=NULL;
    if(s){
        bindstr(s,1,user);
        if(status){
            int rc=sqlite3_step(s);
            ok=rc==SQLITE_ROW||rc==SQLITE_DONE;enabled=rc==SQLITE_ROW;
            sqlite3_finalize(s);
        }else{
            if(key)bindstr(s,2,key);
            ok=done(s);
        }
    }
    pthread_mutex_unlock(&lock);
    return message(ok?200:503,!ok?"storage":enabled?"enabled":"disabled");
}
