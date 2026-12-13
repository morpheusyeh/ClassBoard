// 用可控的状态码和短读替代真实网络，断言重试次数、偏移和会话失效后的停止行为。
/* Test the receiver retry loop without WinHTTP or a Windows desktop. */
#include <assert.h>
#include <stdlib.h>
#include <string.h>

typedef struct { int generation,updateOffset; } CloudClient;
static int cloudGeneration=1,calls,delay,disconnect;
static int responses[3];
static void Sleep(int ms){
    delay+=ms;
    if(disconnect)cloudGeneration++;
}
static int cloud_call(CloudClient *c,const char *action,const char *id,int wanted,unsigned char **data,int *count){
    assert(!strcmp(action,"fileget")&&!strcmp(id,"test")&&wanted==17&&c->updateOffset==1048576&&calls<3);
    int code=responses[calls++];
    if(code==200||code==206){
        *count=code==200?wanted:wanted-1; /* simulate truncated 200 */
        *data=malloc(*count);
        return 200;
    }
    return code;
}
#include "../Windows-Receiver/source/file_chunk.h"
static void check(int first,int second,int third,int expected,int ok){
    CloudClient c={1,0};
    responses[0]=first;responses[1]=second;responses[2]=third;
    calls=delay=0;
    unsigned char *data=read_file_chunk(&c,"test",1048576,17);
    assert((data!=NULL)==ok&&calls==expected);
    assert(delay==(disconnect?250:expected==1?0:expected==2?250:750));
    free(data);
}
int main(void){
    check(200,0,0,1,1);
    check(0,200,0,2,1);
    check(503,206,200,3,1);
    check(502,504,408,3,0);
    check(403,200,0,1,0);
    check(409,200,0,1,0);
    check(410,200,0,1,0);
    disconnect=1;
    check(0,200,0,1,0);
}
