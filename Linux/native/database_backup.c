// 备份通过 SQLite 在线快照读取已提交的 WAL 页。文件仅在完整性检查通过后发布。
#include "board.h"
#include <sqlite3.h>
#include <fcntl.h>
#include <string.h>
#include <stdlib.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>

static int copy_pages(sqlite3 *to,sqlite3 *from){
    sqlite3_backup *job=sqlite3_backup_init(to,"main",from,"main");
    if(!job)return 0;
    int rc,waits=0;
    do{
        rc=sqlite3_backup_step(job,256);
        if(rc==SQLITE_BUSY||rc==SQLITE_LOCKED){
            if(++waits>100)break;
            sqlite3_sleep(50);
        }
    }while(rc==SQLITE_OK||rc==SQLITE_BUSY||rc==SQLITE_LOCKED);
    return sqlite3_backup_finish(job)==SQLITE_OK&&rc==SQLITE_DONE;
}

static int valid_snapshot(sqlite3 *db){
    sqlite3_stmt *stmt=NULL;
    if(sqlite3_prepare_v2(db,"PRAGMA integrity_check",-1,&stmt,NULL)!=SQLITE_OK)return 0;
    int ok=sqlite3_step(stmt)==SQLITE_ROW&&!strcmp((const char *)sqlite3_column_text(stmt,0),"ok");
    sqlite3_finalize(stmt);
    if(!ok||sqlite3_prepare_v2(db,"PRAGMA foreign_key_check",-1,&stmt,NULL)!=SQLITE_OK)return 0;
    ok=sqlite3_step(stmt)==SQLITE_DONE;
    sqlite3_finalize(stmt);
    // 只接受当前 ClassBoard 表结构，空库或其他 SQLite 文件不能用作恢复源。
    const char *sql="SELECT EXISTS(SELECT 1 FROM users WHERE admin=1 AND enabled=1)"
        " AND EXISTS(SELECT 1 FROM network WHERE id=1 AND port BETWEEN 1 AND 65535)"
        " AND (SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ("
        "'rooms','board_accounts','users','grants','tokens','pending','quiet','room_message_policy',"
        "'inbox','teacher_replies','chat_limits','inbox_hidden','inbox_images','bark_subscriptions',"
        "'bark_queue','network','reply_reads'))=17"
        " AND NOT EXISTS(SELECT read_at,mode FROM teacher_replies LIMIT 0)";
    if(!ok||sqlite3_prepare_v2(db,sql,-1,&stmt,NULL)!=SQLITE_OK)return 0;
    ok=sqlite3_step(stmt)==SQLITE_ROW&&sqlite3_column_int(stmt,0);
    sqlite3_finalize(stmt);
    return ok;
}

// 对比表名、列名、类型和主键顺序。增量升级的库可能列顺序不同，按名称比较。
static int matching_columns(sqlite3 *left,sqlite3 *right){
    const char *sql="SELECT m.name,p.name,p.type,p.pk FROM sqlite_master m,"
        "pragma_table_info(m.name) p WHERE m.type='table' AND m.name NOT LIKE 'sqlite_%' "
        "ORDER BY m.name,p.name";
    sqlite3_stmt *a=NULL,*b=NULL;
    int ok=sqlite3_prepare_v2(left,sql,-1,&a,NULL)==SQLITE_OK&&
           sqlite3_prepare_v2(right,sql,-1,&b,NULL)==SQLITE_OK;
    while(ok){
        int x=sqlite3_step(a),y=sqlite3_step(b);
        if(x==SQLITE_DONE&&y==SQLITE_DONE)break;
        if(x!=SQLITE_ROW||y!=SQLITE_ROW){ok=0;break;}
        for(int i=0;i<4;i++){
            const unsigned char *v=sqlite3_column_text(a,i),*w=sqlite3_column_text(b,i);
            if(!v||!w||strcmp((const char *)v,(const char *)w)){ok=0;break;}
        }
    }
    sqlite3_finalize(a);sqlite3_finalize(b);
    return ok;
}

static int snapshot(sqlite3 *live,const char *dest){
    char tmp[160];
    snprintf(tmp,sizeof tmp,"%s.tmp-XXXXXX",dest);
    int fd=mkstemp(tmp);
    if(fd<0)return 0;
    close(fd);
    sqlite3 *out=NULL;
    // 固定读事务快照，持续写入时分批备份不会反复从第一页重新开始。
    int ok=sqlite3_open(tmp,&out)==SQLITE_OK&&sqlite3_exec(live,"BEGIN",NULL,NULL,NULL)==SQLITE_OK
        &&copy_pages(out,live);
    sqlite3_exec(live,"ROLLBACK",NULL,NULL,NULL);
    if(ok)ok=sqlite3_exec(out,"PRAGMA journal_mode=DELETE",NULL,NULL,NULL)==SQLITE_OK&&valid_snapshot(out);
    if(sqlite3_close(out)!=SQLITE_OK)ok=0;
    // link 不覆盖同名文件。目录项持久化后才允许后续恢复操作。
    if(ok)ok=link(tmp,dest)==0;
    unlink(tmp);
    int dir=open("state/db/backups",O_DIRECTORY|O_RDONLY);
    if(dir<0)return 0;
    ok=ok&&fsync(dir)==0;
    close(dir);
    return ok;
}

static int filename(const char *name,char path[128]){
    size_t n=strlen(name);
    if(!n||n>64||strspn(name,"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_")!=n)return 0;
    snprintf(path,128,"state/db/backups/%s.db",name);
    return 1;
}

int database_command(const char *source,const char *dest){
    char input[128],output[128];
    if(!filename(dest,output)||(source&&!filename(source,input)))return 2;
    if(mkdir("state/db/backups",0700)&&access("state/db/backups",W_OK))return 1;
    sqlite3 *live=NULL,*in=NULL,*stage=NULL;
    int ok=0,guard=-1;
    if(source){
        guard=open("state/db/service.lock",O_CREAT|O_RDWR|O_CLOEXEC,0600);
        if(guard<0||flock(guard,LOCK_EX|LOCK_NB)){
            fprintf(stderr,"Stop classboard-relay before restoring.\n");goto done;
        }
    }
    if(sqlite3_open_v2(dbpath,&live,source?SQLITE_OPEN_READWRITE:SQLITE_OPEN_READONLY,NULL)!=SQLITE_OK)goto done;
    if(!source){ok=snapshot(live,output);goto done;}
    // 在独立临时数据库清理短期状态。源快照和当前数据库均不参与预处理写入。
    if(sqlite3_open_v2(input,&in,SQLITE_OPEN_READONLY,NULL)!=SQLITE_OK||
       sqlite3_open("",&stage)!=SQLITE_OK||!copy_pages(stage,in)||!valid_snapshot(stage)||!matching_columns(stage,live))goto done;
    if(sqlite3_exec(stage,"DELETE FROM tokens;DELETE FROM pending;DELETE FROM bark_queue;",NULL,NULL,NULL)!=SQLITE_OK||
       !valid_snapshot(stage)||!snapshot(live,output))goto done;
    // SQLite backup 在目标端使用单一写事务，未完成时 finish 回滚，避免替换仍带 WAL 的文件。
    ok=copy_pages(live,stage);
done:
    sqlite3_close(stage);sqlite3_close(in);sqlite3_close(live);
    if(guard>=0)close(guard);
    if(ok)printf("Snapshot: %s\n",output);
    else fprintf(stderr,"Database operation failed. Check snapshot, name, free space and permissions.\n");
    return ok?0:1;
}
