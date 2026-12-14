// 长度允许到 2 GiB，最后一块的起始偏移仍须落在有符号 32 位范围内。
#define LAN_FILE_CHUNK 1048576
#define LAN_FILE_LIMIT (2048u*LAN_FILE_CHUNK)
static int unsigned_limit(const char *p,unsigned maximum,unsigned *v){
    unsigned n=0;if(!*p)return 0;
    while(*p){
        unsigned digit=(unsigned)(*p++-'0');
        if(digit>9||n>maximum/10||(n==maximum/10&&digit>maximum%10))return 0;
        n=10*n+digit;
    }
    *v=n;return 1;
}
static int decimal_limit(const char *p,int maximum,int *v){
    unsigned n;
    if(!unsigned_limit(p,(unsigned)maximum,&n))return 0;
    *v=(int)n;return 1;
}
