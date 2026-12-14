// 验证局部帧边界和非整倍数尺寸，不依赖 GDI 或真实桌面。
#include <stdint.h>
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
typedef unsigned U;
#include "../Windows-Receiver/source/preview_delta.h"

int main(void){
    static TileGrid a,b;
    FrameArea r;
    int w=1921,h=1081;
    U *p=calloc(w*h,sizeof(U));
    assert(p);
    uint64_t initial=measure_tiles(p,w,h,NULL,&a,&r);
    assert(!r.w);
    p[0]=0xff000000;
    assert(measure_tiles(p,w,h,&a,&b,&r)==initial&&!r.w);
    p[w*h-1]=1;
    assert(measure_tiles(p,w,h,&a,&b,&r)!=initial);
    assert(r.x==1920&&r.y==1024&&r.w==1&&r.h==57);
    p[0]=2;
    measure_tiles(p,w,h,&a,&b,&r);
    assert(!r.w);
    p[64*w+64]=3;
    p[64*w+63]=4;
    measure_tiles(p,w,h,&b,&a,&r);
    assert(r.x==0&&r.y==64&&r.w==128&&r.h==64);
    free(p);
    puts("PASS: tile border, unchanged alpha, partial bounds, full fallback");
}
