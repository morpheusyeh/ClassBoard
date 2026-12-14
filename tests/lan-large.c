// 用 Linux 临时文件替代 Win32 下载目录，以实际接收端分块代码写入并逐块校验 2 GiB。
#define _FILE_OFFSET_BITS 64
#include <assert.h>
#include <stdint.h>
#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include <wchar.h>
typedef FILE *H;
typedef wchar_t W;
typedef intptr_t IP;
typedef uintptr_t UP;
typedef unsigned U;
static int savingDownloads;
static H output;
#define _snwprintf swprintf
static int CloseHandle(H file){return fflush(file)==0;}
#define FlushFileBuffers(file) (fflush(file)==0)
#define CreateFileW(...) (output=tmpfile())
#define DeleteFileW(path) ((void)0)
#define CoTaskMemFree(dir) ((void)0)
#define file_mark_download(path) ((void)0)
#define save_download_name(...) 1
#define GetTickCount64() 1
#define AcquireSRWLockExclusive(x) ((void)(x))
#define ReleaseSRWLockExclusive(x) ((void)(x))
#define file_name_valid(name) 1
#define BCryptGenRandom(a,b,c,d) (memset(b,0,c),0)
#define SHGetKnownFolderPath(a,b,c,d) (*(d)=L".",0)
#define MultiByteToWideChar(a,b,c,d,e,f) mbstowcs(e,c,f)
#define wide(a,b,c) mbstowcs(b,a,c)
#define lan_hex(a,b,c) strcpy(c,"0123456789abcdef0123456789abcdef")
#define ishexstr(a,b) (strlen(a)==b)
unsigned char TryAcquireSRWLockExclusive(void *p){(void)p;return 1;}
static int WriteFile(H file,const void *data,U len,U *written,void *unused){
    (void)unused; *written=fwrite(data,1,len,file);return *written==len;
}
#include "../Windows-Receiver/source/transfer_limits.h"
#include "../Windows-Receiver/source/local_files.h"

int main(void){
    static unsigned char packet[32+LAN_FILE_CHUNK],compare[LAN_FILE_CHUNK];
    char response[160];
    unsigned char bad[]="2147483649\nfixture.bin",ok[]="2147483648\nfixture.bin";
    assert(local_file_action("filebegin",bad,sizeof bad-1,0,response)==400);
    assert(local_file_action("filebegin",ok,sizeof ok-1,0,response)==200);
    memcpy(packet,response,32);
    for(U i=0;i<2048;i++){
        int offset;
        char value[32];sprintf(value,"%u",i*LAN_FILE_CHUNK);
        assert(decimal_limit(value,LAN_FILE_LIMIT-1,&offset));
        memset(packet+32,i,LAN_FILE_CHUNK);
        memcpy(packet+32,&i,sizeof i);
        assert(local_file_action("filechunk",packet,sizeof packet,offset,response)==200);
    }
    assert(local_file_action("filefinish",packet,32,0,response)==200);
    assert(!savingDownloads);
    rewind(output);
    for(U i=0;i<2048;i++){
        memset(packet+32,i,LAN_FILE_CHUNK);
        memcpy(packet+32,&i,sizeof i);
        assert(fread(compare,1,sizeof compare,output)==sizeof compare);
        assert(!memcmp(compare,packet+32,sizeof compare));
    }
    assert(fgetc(output)==EOF);
    fclose(output);poll_local_files();
    puts("PASS: 2048 MiB write/read, reject limit+1");
}
