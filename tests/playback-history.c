// 以临时目录替代真实白板配置，重启时清空内存状态以验证磁盘页可以独立恢复。
/* Exercise the receiver's real paging code against an isolated temporary directory. */
#define _POSIX_C_SOURCE 200809L
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <unistd.h>
typedef unsigned U;
typedef char W;
enum { A_TEXT=1,A_READ,A_AUDIO,A_PHOTO,PLAN_REPLY=4096 };
typedef struct {U action,size;unsigned char *data;char *details;} Command;
static int planReady=1,failWrite,failDelete;
static int write_atomic(const char *name,const void *data,U size){
    if(failWrite)return 0;
    FILE *f=fopen(name,"wb");assert(f);
    return fwrite(data,size,1,f)==1&&fclose(f)==0;
}
static int read_file(const char *name,void *data,U size){
    FILE *f=fopen(name,"rb");if(!f)return 0;
    int ok=fread(data,size,1,f)==1;fclose(f);return ok?1:-1;
}
static int DeleteFileW(const char *path){if(failDelete&&!strcmp(path,"history-60.dat")){errno=EACCES;return 0;}return unlink(path)==0;}
static int GetLastError(void){return errno==ENOENT?2:5;}
static void task_path(char *path,const char *name){strcpy(path,name);}
static int task_id(const char *id){return strlen(id)==16;}
static U le32(const unsigned char *buf){return *buf;}
static U plan_time(void){return 1700000000;}
static int snapshot(Command *cmd){(void)cmd;return 200;}
#include "../Windows-Receiver/source/receipts.h"

int main(void){
    char path[]="/tmp/cb-history-XXXXXX";
    assert(mkdtemp(path)&&chdir(path)==0);
    unsigned char body[4000];memset(body,'A',sizeof body);
    Command cmd={A_TEXT,sizeof body,body,NULL};
    playbackReceipt=receipt_start(&cmd,R_PLAYING,0,1,NULL,0);
    for(U i=2;i<=207;i++)assert(receipt_start(&cmd,R_DONE,0,1,NULL,0)==i);
    // 模拟归档盘瞬时写入失败，以及清理到一半权限丢失。
    failWrite=1;receipt_finish(&playbackReceipt,R_STOPPED,0);
    assert(pendingEnds);failWrite=0;load_history();assert(!pendingEnds);
    historyLoaded=0;memset(&history,0,sizeof history);
    U next=207,page=0;
    while(next){
        assert(receipt_list(&cmd,1,page)==200);
        assert(strlen(cmd.details)<RECEIPT_REPLY_LIMIT);
        char *line=strchr(cmd.details,'\n')+1;
        while(*line){
            assert(strtoul(line,NULL,10)==next);
            next--;line=strchr(line,'\n')+1;
        }
        free(cmd.details);page=next;
    }
    assert(archive.rows[19].state==R_STOPPED);
    assert(receipt_clear(&cmd,206)==409);
    assert(history.count==7);
    failDelete=1;assert(receipt_clear(&cmd,207)==503);
    failDelete=0;historyLoaded=0;
    assert(receipt_clear(&cmd,207)==200);
    historyLoaded=0;load_history();assert(history.count==0);
    assert(receipt_start(&cmd,R_DONE,0,1,NULL,0)==208);
    assert(receipt_clear(&cmd,207)==409);
    assert(receipt_clear(&cmd,208)==200);
    assert(unlink("receipts-v2.dat")==0&&chdir("/")==0&&rmdir(path)==0);
    puts("PASS: 207 records, cross-page completion, restart, stale clear and file cleanup");
}
