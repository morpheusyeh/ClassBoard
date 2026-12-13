// 二维码矩阵同时包含定位图形、格式位和数据位。写入数据时要跳过预留位置。
/* QR Model 2, version 4-L, byte mode, mask 0. 33x33, one RS block. */
#define QRSIDE 33
static unsigned char qr[QRSIDE][QRSIDE], qrfunc[QRSIDE][QRSIDE];
static void qmark(int x,int y,int dark){
    if(x>=0 && y>=0 && x<QRSIDE && y<QRSIDE){qr[y][x]=(unsigned char)dark;qrfunc[y][x]=1;}
}
static int qabs(int a){return a<0?-a:a;}
static void qfinder(int cx,int cy){
    for(int y=-4;y<=4;y++) for(int x=-4;x<=4;x++){
        int d=qabs(x)>qabs(y)?qabs(x):qabs(y);qmark(cx+x,cy+y,d!=2 && d!=4);
    }
}
static unsigned char qmul(unsigned char x,unsigned char y){
    unsigned int v=0;
    for(int i=7;i>=0;i--){v=(v<<1)^((v&128)?0x11d:0);if((y>>i)&1)v^=x;}
    return (unsigned char)v;
}
static void qbits(unsigned char *data,int *len,unsigned val,int n){
    for(int i=n-1;i>=0;i--){int p=(*len)++;data[p>>3]|=(unsigned char)(((val>>i)&1)<<(7-(p&7)));}
}
static int make_qr(const char *url){
    unsigned char data[100]={0}, divisor[20]={0};
    int n=(int)strlen(url), bit=0;
    if(n>78)return 0;
    memset(qr,0,sizeof(qr));memset(qrfunc,0,sizeof(qrfunc));
    qbits(data,&bit,4,4);qbits(data,&bit,(unsigned)n,8);
    for(int i=0;i<n;i++)qbits(data,&bit,(unsigned char)url[i],8);
    qbits(data,&bit,0,4);
    int pad=0;while(bit<640)qbits(data,&bit,(pad++&1)?0x11:0xec,8);
    divisor[19]=1;unsigned char root=1;
    for(int i=0;i<20;i++){
        for(int j=0;j<20;j++){divisor[j]=qmul(divisor[j],root);if(j<19)divisor[j]^=divisor[j+1];}
        root=qmul(root,2);
    }
    for(int i=0;i<80;i++){
        unsigned char f=data[i]^data[80];
        for(int j=0;j<20;j++)data[80+j]=(j==19?0:data[81+j])^qmul(divisor[j],f);
    }
    for(int i=0;i<QRSIDE;i++){qmark(6,i,!(i&1));qmark(i,6,!(i&1));}
    qfinder(3,3);qfinder(29,3);qfinder(3,29);
    for(int y=-2;y<=2;y++)for(int x=-2;x<=2;x++)qmark(26+x,26+y,qabs(x)==2||qabs(y)==2||(!x&&!y));
    unsigned fmt=0x77c4;
    for(int i=0;i<=5;i++)qmark(8,i,(fmt>>i)&1);
    qmark(8,7,(fmt>>6)&1);qmark(8,8,(fmt>>7)&1);qmark(7,8,(fmt>>8)&1);
    for(int i=9;i<15;i++)qmark(14-i,8,(fmt>>i)&1);
    for(int i=0;i<8;i++)qmark(32-i,8,(fmt>>i)&1);
    for(int i=8;i<15;i++)qmark(8,18+i,(fmt>>i)&1);
    qmark(8,25,1);
    bit=0;
    for(int right=32;right>=1;right-=2){
        if(right==6)right=5;
        for(int row=0;row<33;row++){
            int y=((right+1)&2)?row:32-row;
            for(int j=0;j<2;j++){
                int x=right-j;if(qrfunc[y][x])continue;
                int val=bit<800?((data[bit>>3]>>(7-(bit&7)))&1):0;
                qr[y][x]=(unsigned char)(val^(!((x+y)&1)));bit++;
            }
        }
    }
    return 1;
}
