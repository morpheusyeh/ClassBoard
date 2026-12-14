"""模拟摘要计算期间授权失效与并发收件，运行白板实际的二次校验及序号窗口。"""
from pathlib import Path
import tempfile
import subprocess

src=(Path(__file__).resolve().parents[1]/'Windows-Receiver/source/lan_route.h').read_text()
code=r'''
#include <assert.h>
#include <stdint.h>
#include <string.h>
#include <stdio.h>
typedef unsigned U;
typedef uintptr_t UP;
static int held,mode;
static uint64_t tick=1;
static uint64_t GetTickCount64(void){return tick;}
static void AcquireSRWLockExclusive(void *lock){assert(!held);held=1;}
static void ReleaseSRWLockExclusive(void *lock){assert(held);held=0;}
''' + src[src.index('typedef struct {'):src.index('static void lan_hex')] + r'''
static int lan_sign(unsigned char *key,unsigned char *body,U size,const char *prefix,char mac[65]){
    assert(!held);
    memset(mac,'a',64);mac[64]=0;
    if(mode==1)lanGrants[0].generation++;
    if(mode==2)lanGrants[0].key[0]++;
    if(mode==3)tick=10;
    if(mode==4){lanGrants[0].highest=3;lanGrants[0].received=1;}
    return 1;
}
''' + src[src.index('static int lan_match'):src.index('static void lan_reset')] + r'''
int main(void){
    char mac[65];memset(mac,'a',64);mac[64]=0;
    unsigned char out[32];
    LanGrant grant={.id="0123456789abcdef0123456789abcdef",.generation=1,.expires=10};
    for(mode=1;mode<=4;mode++){
        tick=1;lanGrants[0]=grant;
        assert(!lan_signature(grant.id,3,"status",0,NULL,0,mac,1,out));
        assert(!held);
    }
    // 序号 3 已由并发请求确认，仍应接受窗口内首次到达的序号 2。
    mode=0;
    assert(lan_signature(grant.id,2,"status",0,NULL,0,mac,1,out));
    assert(!lan_signature(grant.id,2,"status",0,NULL,0,mac,1,out));
    assert(!held);
}
'''
with tempfile.TemporaryDirectory() as tmp:
    subprocess.run(['cc','-std=c11','-x','c','-','-o','check'],cwd=tmp,input=code,text=True,check=True)
    subprocess.run(['./check'],cwd=tmp,check=True)
print('PASS: LAN grant changes, expiry, concurrent duplicates and reordered requests')
