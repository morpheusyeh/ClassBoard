// 局域网地址只用于寻找候选白板。学校会话取得的临时凭据用于确认教室及签名，重连时重置旧状态。
/* Short-lived school-authorized LAN sessions. The school bearer stays on HTTPS. */
extern L BCryptOpenAlgorithmProvider(H *,const W *,const W *,U);
extern L BCryptCloseAlgorithmProvider(H,U);
extern L BCryptHash(H,unsigned char *,U,unsigned char *,U,unsigned char *,U);
extern void AcquireSRWLockExclusive(void *);
extern void ReleaseSRWLockExclusive(void *);

typedef struct {
    char id[33];
    unsigned char key[32];
    U generation;
    uint64_t expires, highest, received;
} LanGrant;

static UP lanLock;
static LanGrant lanGrants[16];

static void lan_hex(const unsigned char *bytes,U n,char *out){
    static const char digits[]="0123456789abcdef";
    for(U i=0;i<n;i++){
        out[2*i]=digits[bytes[i]>>4];out[2*i+1]=digits[bytes[i]&15];
    }
    out[2*n]=0;
}
static int lan_sign(unsigned char *key,unsigned char *body,U size,const char *prefix,char mac[65]){
    H hash=0,hmac=0;
    unsigned char digest[32],signedDigest[32];
    if(BCryptOpenAlgorithmProvider(&hash,L"SHA256",0,0)<0)return 0;
    int ok=BCryptHash(hash,0,0,body,size,digest,sizeof digest)>=0;
    BCryptCloseAlgorithmProvider(hash,0);
    if(!ok||BCryptOpenAlgorithmProvider(&hmac,L"SHA256",0,8)<0)return 0;
    char message[256];
    int n=(int)strlen(prefix);
    if(n+65>(int)sizeof message){BCryptCloseAlgorithmProvider(hmac,0);return 0;}
    memcpy(message,prefix,(size_t)n);lan_hex(digest,sizeof digest,message+n);
    ok=BCryptHash(hmac,key,32,(unsigned char*)message,(U)(n+64),signedDigest,sizeof signedDigest)>=0;
    BCryptCloseAlgorithmProvider(hmac,0);
    if(ok)lan_hex(signedDigest,sizeof signedDigest,mac);
    return ok;
}
static int lan_match(const char *a,const char *b){
    if(strlen(b)!=64)return 0;
    unsigned diff=0;
    for(int i=0;i<64;i++)diff|=(unsigned char)a[i]^(unsigned char)b[i];
    return diff==0;
}
static int lan_signature(const char *id,int sequence,const char *route,int revision,
                         unsigned char *body,int size,const char *mac,U generation,
                         unsigned char responseKey[32]){
    if(strlen(id)!=32||sequence<1)return 0;
    char prefix[120],expected[65];
    sprintf(prefix,"request|%s|%d|%s|%d|",id,sequence,route,revision);
    // 在锁内只取授权快照。大文件摘要不能阻塞同班的操控，验签后须再次检查授权和重放窗口。
    uint64_t tick=GetTickCount64(),seq=(uint64_t)sequence;
    unsigned char key[32];int found=0;
    AcquireSRWLockExclusive(&lanLock);
    for(size_t i=0;i<sizeof lanGrants/sizeof *lanGrants;i++){
        LanGrant *g=lanGrants+i;
        if(g->generation==generation&&g->expires>tick&&!strcmp(g->id,id)){
            memcpy(key,g->key,sizeof key);found=1;break;
        }
    }
    ReleaseSRWLockExclusive(&lanLock);
    if(!found||!lan_sign(key,body,(U)size,prefix,expected)||!lan_match(expected,mac))return 0;
    int ok=0;
    AcquireSRWLockExclusive(&lanLock);
    tick=GetTickCount64();
    for(size_t i=0;i<sizeof lanGrants/sizeof *lanGrants;i++){
        LanGrant *g=lanGrants+i;
        if(g->generation!=generation||g->expires<=tick||strcmp(g->id,id))continue;
        unsigned changed=0;
        for(size_t j=0;j<sizeof key;j++)changed|=key[j]^g->key[j];
        if(changed)break;
        uint64_t delta=seq>g->highest?seq-g->highest:g->highest-seq;
        if(seq<=g->highest&&(delta>=64||(g->received&(UINT64_C(1)<<delta))))break;
        if(seq>g->highest){
            g->received=delta>=64?0:g->received<<delta;
            g->highest=seq;delta=0;
        }
        g->received|=UINT64_C(1)<<delta;
        memcpy(responseKey,g->key,32);ok=1;
        break;
    }
    ReleaseSRWLockExclusive(&lanLock);
    return ok;
}
static void lan_reset(U generation){
    AcquireSRWLockExclusive(&lanLock);
    for(size_t i=0;i<sizeof lanGrants/sizeof *lanGrants;i++)
        if(lanGrants[i].generation==generation)memset(lanGrants+i,0,sizeof *lanGrants);
    ReleaseSRWLockExclusive(&lanLock);
}
// 新凭据绑定本次学校连接，过期后由教师端重新向学校请求授权。
static int lan_issue(char *out,U generation){
    char hosts[192]="",hostname[256];size_t used=0;
    HostEntry *he=gethostname(hostname,sizeof hostname)==0?gethostbyname(hostname):0;
    if(he&&he->type==2&&he->len==4)for(char **p=he->list;*p&&used+17<sizeof hosts;p++){
        U a;memcpy(&a,*p,4);
        if(!private_ip(a)||(a&255)==127)continue;
        used+=(size_t)sprintf(hosts+used,"|%u.%u.%u.%u",a&255,(a>>8)&255,(a>>16)&255,a>>24);
    }
    if(!used)return 503;
    unsigned char nonce[16];LanGrant grant={.generation=generation,.expires=GetTickCount64()+30000};
    if(BCryptGenRandom(0,nonce,sizeof nonce,2)<0||BCryptGenRandom(0,grant.key,sizeof grant.key,2)<0)return 503;
    lan_hex(nonce,sizeof nonce,grant.id);
    AcquireSRWLockExclusive(&lanLock);
    LanGrant *oldest=lanGrants;
    for(size_t i=1;i<sizeof lanGrants/sizeof *lanGrants;i++)if(lanGrants[i].expires<oldest->expires)oldest=lanGrants+i;
    *oldest=grant;
    ReleaseSRWLockExclusive(&lanLock);
    char key[65];lan_hex(grant.key,sizeof grant.key,key);
    sprintf(out,"L1|%s|%s%s",grant.id,key,hosts);
    return 200;
}
