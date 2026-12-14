"""用本机 TCP 跑白板实际 HTTP 解析和应答，只替换 Win32 及业务依赖。"""
from pathlib import Path
import http.client
import socket
import subprocess
import tempfile
import shutil

src = Path(__file__).resolve().parents[1]/'Windows-Receiver/source'
fixture = r'''
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>
typedef unsigned U;
typedef int Socket;
static U cloudGeneration=1;
static int writes;
static int net_send(int s,const char*p,int n){writes++;return send(s,p,n,0);}
static int net_recv(int s,char*p,int n){return recv(s,p,n,0);}
static int next_request(int s,char*p,int n){
    struct timeval t={0,250000};
    setsockopt(s,SOL_SOCKET,SO_RCVTIMEO,&t,sizeof t);
    return net_recv(s,p,n);
}
static int connection_route(int s,uint64_t *lease){*lease=0;return 1;}
#define lan_signature(...) 0
#define lan_sign(...) 0
#define GetTickCount64() 0
#include "server.h"
static int dispatch(Command*c){strcpy(c->result,"ok");return 200;}
static int local_file_action(const char*a,unsigned char*b,int n,int rev,char out[160]){
    if(n!=1048608||b[n-1]!='z')return 400;
    strcpy(out,"saved");return 200;
}
int main(int argc,char**argv){
    strcpy(sessionKey,"test");
    int s=accept(atoi(argv[1]),NULL,NULL);
    if(s<0)return 2;
    serve(s);close(s);
    printf("%d",writes);
    return idleSlots!=0;
}
'''
with tempfile.TemporaryDirectory() as tmp:
    root=Path(tmp)
    for name in ('server.h','transfer_limits.h'):
        shutil.copy(src/name,root/name)
    (root/'phone.inc').write_text('0')
    (root/'lan_route.h').touch()
    (root/'main.c').write_text(fixture)
    subprocess.run(['cc','-std=c11','-fsanitize=undefined','-fno-sanitize-recover=all','main.c','-o','fixture'],cwd=root,check=True)
    with socket.socket() as listener:
        listener.bind(('127.0.0.1',0))
        listener.listen()
        def start():
            return subprocess.Popen([root/'fixture',str(listener.fileno())],pass_fds=[listener.fileno()],stdout=subprocess.PIPE)
        def finish(proc,count):
            assert proc.communicate(timeout=4)[0]==str(count).encode() and proc.returncode==0
        def client():
            return http.client.HTTPConnection(*listener.getsockname(),timeout=3)
        headers={'X-Board-Client':'1','X-Board-Key':'test'}
        def status(c,**extras):
            c.request('POST','/api/status',b'',{**headers,**extras})
            res=c.getresponse()
            return res.status,res.read(),res.will_close

        # 连续 64 条回执均只写一次，最后一条通知客户端换连接。
        proc=start()
        c=client()
        for i in range(64):
            assert status(c)==(200,b'ok',i==63)
        finish(proc,64)
        proc=start()
        c=client()
        assert status(c)==(200,b'ok',False)
        assert status(c,**{'X-Board-Key':'wrong'})==(403,b'pair',True)
        finish(proc,2)
        proc=start()
        c=client()
        assert status(c,Connection='close')==(200,b'ok',True)
        finish(proc,1)
        proc=start()
        c=client()
        assert status(c)==(200,b'ok',False)
        finish(proc,1)
        c.close()
        # 模拟先等 100 Continue 再上传，复用同一连接查询状态。
        proc=start()
        c=client()
        c.putrequest('POST','/api/filechunk')
        for name,value in {**headers,'Expect':'100-continue','Content-Length':'1048608'}.items():
            c.putheader(name,value)
        c.endheaders()
        assert c.sock.recv(25,socket.MSG_WAITALL)==b'HTTP/1.1 100 Continue\r\n\r\n'
        c.send(b'z'*1048608)
        assert c.getresponse().read()==b'saved'
        assert status(c,Connection='close')==(200,b'ok',True)
        finish(proc,3)
print('PASS: LAN TCP reuse, per-request credentials, close, idle, 100 Continue and chunk response')
