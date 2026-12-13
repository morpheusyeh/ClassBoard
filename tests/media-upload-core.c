// 通过模拟接收端检查重复数据块和最终提交，确保丢失确认后重试不会重复应用媒体。
/* Run with cc -std=c11 -Wall -Wextra tests/media-upload-core.c -o /tmp/cb-upload-test */
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define LIMIT_DATA (64u*1024*1024)
typedef unsigned int U;
enum {A_PHOTO,A_AUDIO,A_SCENE};
typedef struct {
    unsigned char *data;
    int size,action,revision;
    unsigned cloudLease;
    char result[160];
} Command;
static uint64_t tick=1000;
static int revision=1,applied;
static uint64_t GetTickCount64(void){return tick;}
static U le32(const unsigned char *bytes){
    return bytes[0]|(U)bytes[1]<<8|(U)bytes[2]<<16|(U)bytes[3]<<24;
}
static int bytes_eq(const unsigned char *a,const char *b,int size){return !memcmp(a,b,(size_t)size);}
static int jpeg_size(const unsigned char *p,int n,int *w,int *h){
    *w=*h=1;
    return n==6&&bytes_eq(p,"abcdef",6);
}
static int valid_audio(const unsigned char *p,int n){return n==6&&bytes_eq(p,"ghijkl",6);}
#include "../Windows-Receiver/source/media_upload.h"

static int handle_request(Command *command){
    assert(command->revision==revision);
    applied++;revision++;
    return 200;
}
static int upload(unsigned char id,char phase,char type,int offset,const char *data,unsigned lease, const char *reply){
    unsigned char packet[33]={'U',(unsigned char)phase,(unsigned char)type,id};
    packet[19]=6;
    packet[23]=(unsigned char)offset;
    int size=(int)strlen(data);
    memcpy(packet+27,data,(size_t)size);
    Command cmd={.data=packet,.size=27+size,.cloudLease=lease};
    int code=media_upload(&cmd);
    if(reply)assert(!strcmp(cmd.result,reply));
    return code;
}
int main(void){
    assert(upload(1,'B','P',0,"",1,"U1|0")==200);
    assert(upload(1,'D','P',0,"abc",1,"U1|3")==200);
    assert(upload(1,'D','P',0,"abc",0,"U1|3")==200);
    assert(upload(1,'D','P',4,"ef",0,"U1|3")==200);
    assert(upload(1,'D','P',3,"def",0,"U2|6")==200);
    assert(upload(1,'D','P',3,"def",1,"U2|6")==200);
    assert(applied==1);

    assert(upload(2,'B','A',0,"",1,"U1|0")==200);
    assert(upload(2,'D','A',0,"ghi",1,"U1|3")==200);
    revision++;
    assert(upload(2,'D','A',3,"jkl",0,"upload-changed")==409);
    assert(upload(2,'D','A',3,"jkl",1,"upload-changed")==409);
    assert(applied==1);

    assert(upload(3,'B','A',0,"",1,"U1|0")==200);
    assert(upload(3,'D','A',0,"ghijkl",1,"U2|6")==200);
    assert(upload(3,'D','A',0,"ghijkl",0,"U2|6")==200);
    tick+=MEDIA_UPLOAD_TTL;
    assert(upload(3,'D','A',0,"ghijkl",0,"upload-expired")==409);
    assert(applied==2);
    puts("PASS: offset, duplicate acknowledgement, transport switch, changed display, expiry and exactly-once apply");
}
