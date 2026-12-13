// 区分同网和虚拟组网地址，地址选择只决定连接路径，教室身份仍由配对或学校会话确定。
/* IPv4 on the active Tailscale adapter. The listener also serves ordinary LAN clients. */
typedef struct UniAddress UniAddress;
struct UniAddress {
    U length, flags;
    UniAddress *next;
    Address *address;
    int size;
};
typedef struct Adapter Adapter;
struct Adapter {
    U length,index;
    Adapter *next;
    char *name;
    UniAddress *unicast;
    void *anycast,*multicast,*dns;
    W *suffix,*description,*friendly;
    unsigned char mac[8];
    U macLength,flags,mtu,type,status;
};
_Static_assert(offsetof(Adapter,status)==104,"IP_ADAPTER_ADDRESSES x64 layout");
_Static_assert(offsetof(UniAddress,address)==16,"IP_ADAPTER_UNICAST_ADDRESS x64 layout");
extern U GetAdaptersAddresses(U,U,void *,Adapter *,U *);
extern int getsockname(Socket,void *,int *);
extern int getpeername(Socket,void *,int *);

static uint64_t remoteSession;
static int private_ip(U a){
    int x=a&255,y=(a>>8)&255;
    return x==10||x==127||(x==192&&y==168)||(x==172&&y>=16&&y<=31)||(x==169&&y==254);
}
static int mesh_ip(U a){return (a&255)==100 && ((a>>8)&0xc0)==0x40;}
static int tailscale_name(const W *s){
    const W *word=L"tailscale";
    if(!s)return 0;
    while(*word){
        W ch=*s++;
        if(ch>='A'&&ch<='Z')ch+=32;
        if(ch!=*word++)return 0;
    }
    return !*s||*s==' '||*s=='-';
}
static U mesh_adapter(const Adapter *a){
    for(;a;a=a->next){
        if(a->status!=1||(!tailscale_name(a->friendly)&&!tailscale_name(a->description)))continue;
        for(const UniAddress *p=a->unicast;p;p=p->next){
            if(p->size>=(int)sizeof(Address)&&p->address&&p->address->family==2&&mesh_ip(p->address->addr))
                return p->address->addr;
        }
    }
    return 0;
}
static U find_mesh(void){
    U bytes=15360;
    for(int i=0;i<3&&bytes<=4*1024*1024;i++){
        Adapter *a=malloc(bytes);
        if(!a)return 0;
        U result=GetAdaptersAddresses(2,0x0e,0,a,&bytes);
        U ip=result==0?mesh_adapter(a):0;
        free(a);
        if(result!=111)return ip;
    }
    return 0;
}
static uint64_t mesh_state(void){return __atomic_load_n(&remoteSession,__ATOMIC_ACQUIRE);}
static void set_mesh(U ip){
    uint64_t generation=(mesh_state()>>32)+1;
    __atomic_store_n(&remoteSession,(generation<<32)|ip,__ATOMIC_RELEASE);
}
static int connection_route(Socket s,uint64_t *lease){
    Address local={0},peer={0};int size=sizeof(local);
    if(getsockname(s,&local,&size)||local.family!=2)return 0;
    size=sizeof(peer);
    if(getpeername(s,&peer,&size)||peer.family!=2)return 0;
    *lease=0;
    if(mesh_ip(local.addr)){
        uint64_t state=mesh_state();
        if(local.addr!=(U)state||!mesh_ip(peer.addr))return 0;
        *lease=state;return 1;
    }
    return private_ip(local.addr)&&private_ip(peer.addr);
}
