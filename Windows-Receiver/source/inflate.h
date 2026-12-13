// ZIP 条目提供独立的压缩长度和解压长度。解码时同时限制输入和输出，截断数据不能视为正常结束。
/* Bounded RFC 1951 decoder for stored, fixed, and dynamic ZIP entries. */
typedef struct {const unsigned char *p,*end;unsigned bits,count;int bad;} Bits;
static unsigned take(Bits *b,unsigned n){
    while(b->count<n){
        if(b->p==b->end){b->bad=1;return 0;}
        b->bits|=(unsigned)*b->p++<<b->count;b->count+=8;
    }
    unsigned v=b->bits&((1u<<n)-1);b->bits>>=n;b->count-=n;return v;
}
typedef struct {unsigned short counts[16],symbols[288];} Huffman;
static int build_tree(Huffman *t,const unsigned char *length,int n){
    int offset[16]={0},room=1;
    memset(t,0,sizeof(*t));
    for(int i=0;i<n;i++){if(length[i]>15)return 0;t->counts[length[i]]++;}
    for(int i=1;i<=15;i++){
        room=room*2-t->counts[i];if(room<0)return 0;
        if(i<15)offset[i+1]=offset[i]+t->counts[i];
    }
    for(int i=0;i<n;i++)if(length[i])t->symbols[offset[length[i]]++]=(unsigned short)i;
    return 1;
}
static int symbol(Bits *b,const Huffman *t){
    unsigned code=0,first=0,idx=0;
    for(int n=1;n<=15;n++){
        code=(code<<1)|take(b,1);
        if(code>=first&&code-first<t->counts[n])return t->symbols[idx+code-first];
        idx+=t->counts[n];first=(first+t->counts[n])<<1;
    }
    b->bad=1;return -1;
}
static int inflate_raw(const unsigned char *input,unsigned size,unsigned char *out,unsigned cap){
    static const unsigned char order[]={16,17,18,0,8,7,9,6,10,5,11,4,12,3,13,2,14,1,15};
    static const unsigned short lengths[]={3,4,5,6,7,8,9,10,11,13,15,17,19,23,27,31,35,43,51,59,67,83,99,115,131,163,195,227,258};
    Bits b={input,input+size,0,0,0};unsigned pos=0,last;
    do{
        last=take(&b,1);unsigned type=take(&b,2);
        if(type==0){
            take(&b,b.count);unsigned n=take(&b,16),inverse=take(&b,16);
            if(b.bad||(n^inverse)!=65535||n>cap-pos||(size_t)(b.end-b.p)<n)return 0;
            memcpy(out+pos,b.p,n);pos+=n;b.p+=n;continue;
        }
        if(type==3||b.bad)return 0;
        unsigned char lens[320]={0};int nl=288,nd=32;
        if(type==1){
            for(int i=0;i<288;i++)lens[i]=i<144?8:i<256?9:i<280?7:8;
            memset(lens+288,5,32);
        }else{
            nl=257+(int)take(&b,5);nd=1+(int)take(&b,5);int nc=4+(int)take(&b,4);
            if(nl>286)return 0;
            unsigned char small[19]={0};Huffman codes;
            for(int i=0;i<nc;i++)small[order[i]]=(unsigned char)take(&b,3);
            if(!build_tree(&codes,small,19))return 0;
            for(int i=0;i<nl+nd;){
                int v=symbol(&b,&codes);if(v<0||b.bad)return 0;
                if(v<16){lens[i++]=(unsigned char)v;continue;}
                if(v==16&&!i)return 0;
                int n=v==16?3+(int)take(&b,2):v==17?3+(int)take(&b,3):11+(int)take(&b,7);
                if(n>nl+nd-i)return 0;
                memset(lens+i,v==16?lens[i-1]:0,n);i+=n;
            }
        }
        Huffman lit,dist;
        if(!lens[256]||!build_tree(&lit,lens,nl)||!build_tree(&dist,lens+nl,nd))return 0;
        for(;;){
            int s=symbol(&b,&lit);if(b.bad||s<0||s>285)return 0;
            if(s<256){if(pos==cap)return 0;out[pos++]=(unsigned char)s;continue;}
            if(s==256)break;
            int k=s-257;unsigned n=lengths[k]+take(&b,k<8||k==28?0:(k-4)/4);
            int d=symbol(&b,&dist);if(d<0||d>29)return 0;
            unsigned extra=d<4?0:(d/2-1);
            unsigned back=d<4?(unsigned)d+1:((2u+(d&1))<<extra)+1+take(&b,extra);
            if(b.bad||back>pos||n>cap-pos)return 0;
            while(n--){out[pos]=out[pos-back];pos++;}
        }
    }while(!last);
    return !b.bad&&pos==cap&&b.p==b.end;
}
