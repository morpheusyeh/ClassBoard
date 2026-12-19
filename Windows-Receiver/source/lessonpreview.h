// 预览帧按当前画面生成。相同帧标记允许教师端复用上一张图，不能把它当作空白图像解码。
/* Separate the presentation renderer from authenticated primary-display snapshots. */
extern int CreateStreamOnHGlobal(H,int,H *);
extern int GetHGlobalFromStream(H,H *);
extern void *GlobalLock(H);
extern int GlobalUnlock(H);
extern UP GlobalSize(H);
extern int GdipCreateBitmapFromHBITMAP(H,H,H *);
extern int GdipSaveImageToStream(H,H,const Guid *,void *);
extern int GdiFlush(void);
extern H CreateDIBSection(H,const void *,U,void **,H,U);
typedef struct {
    U size;L width,height;unsigned short planes,bitCount;
    U compression,imageSize;L xpels,ypels;U clrUsed,clrImportant;
} PreviewBitmapHeader;
_Static_assert(sizeof(PreviewBitmapHeader)==40,"BITMAPINFOHEADER x64");
static U fnv1a32(const unsigned char *p,size_t n){
    U h=2166136261u;
    for(size_t i=0;i<n;i++){h^=p[i];h*=16777619u;}
    return h;
}
/* 对 32bpp 缩放画面忽略高 8 位未定义通道计算快速哈希，用于在静止帧跳过 JPEG 编码。 */
static uint64_t preview_pixel_hash(const void *bits,int w,int h){
    const U *px=(const U *)bits;
    size_t count=(size_t)w*(size_t)h;
    uint64_t hash=14695981039346656037ULL;
    for(size_t i=0;i<count;i++){
        hash^=(uint64_t)(px[i]&0x00ffffffu);
        hash*=1099511628211ULL;
    }
    return hash;
}
typedef struct {
    U count;
    struct {Guid id;U count,type;void *value;} param;
} FrameEncoderOptions;
_Static_assert(offsetof(FrameEncoderOptions,param)==8&&sizeof(FrameEncoderOptions)==40,"x64 EncoderParameters layout");
static int encode_preview(H bitmap,const Guid *jpeg,U quality,H *output,H *memory){
    static const Guid qualityId={0x1d5be4b5,0xfa4a,0x452d,{0x9c,0xdd,0x5d,0xb3,0x51,0x05,0xe7,0xeb}};
    FrameEncoderOptions settings={1,{qualityId,1,4,&quality}};
    return CreateStreamOnHGlobal(0,1,output)>=0&&
        !GdipSaveImageToStream(bitmap,*output,jpeg,quality?&settings:0)&&
        GetHGlobalFromStream(*output,memory)>=0;
}

// 采集尺寸与实际编码尺寸可能不同，缓存判断需要与当前质量档位一起使用。
#include "preview_delta.h"
extern int GdipCloneBitmapAreaI(int,int,int,int,int,H,H *);
extern H OpenInputDesktop(U,int,U);
extern int CloseDesktop(H);
static int system_pipe_capture(int,unsigned char **,U *);
static int lesson_frame_ex(Command *cmd,int desktop,const char *prevHex,int delta){
    static TileGrid grids[2];
    static int slot,cacheDelta,patches;
    FrameArea area={0};
    static int cacheValid,cacheMode,cacheW,cacheH;
    static uint64_t cacheRawHash;
    static char cacheHex[9];
    Rect r={0};
    H owner=desktop?0:overlay;
    if(desktop){
        /* 处于 Windows 锁屏或 UAC 安全桌面时 OpenInputDesktop 返回空，交由 LocalSystem 助手采集真实画面。 */
        H inDesk=OpenInputDesktop(0,0,0x0001u);
        if(inDesk){CloseDesktop(inDesk);}
        else{
            unsigned char *sysJpeg=0;U sysLen=0;
            if(system_pipe_capture(desktop,&sysJpeg,&sysLen)){
                cacheValid=0;
                int sr=503;
                if(prevHex){
                    char hex[9];sprintf(hex,"%08x",fnv1a32(sysJpeg,sysLen));
                    if(bytes_eq((const unsigned char*)prevHex,hex,8)){
                        memcpy(cmd->result,"F3|same",8);sr=200;
                    }else if((cmd->details=malloc(12+sysLen))){
                        sprintf(cmd->details,"F3|%s|",hex);
                        memcpy(cmd->details+12,sysJpeg,sysLen);
                        cmd->detailsLen=(int)(12+sysLen);sr=200;
                    }
                }else if((cmd->details=malloc(4*((sysLen+2)/3)+4))){
                    static const char abc[]="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
                    char *out=cmd->details;*out++='F';*out++='2';*out++='|';
                    for(size_t i=0;i<sysLen;i+=3){
                        U v=((U)sysJpeg[i]<<16)|(i+1<sysLen?(U)sysJpeg[i+1]<<8:0)|(i+2<sysLen?sysJpeg[i+2]:0);
                        *out++=abc[v>>18];*out++=abc[(v>>12)&63];*out++=i+1<sysLen?abc[(v>>6)&63]:'=';*out++=i+2<sysLen?abc[v&63]:'=';
                    }
                    *out=0;sr=200;
                }
                free(sysJpeg);
                return sr;
            }
        }
        r.right=GetSystemMetrics(0);r.bottom=GetSystemMetrics(1);
    }else{
        if(showing==A_HIDE){memcpy(cmd->result,"F1|idle",8);return 200;}
        if(!GetClientRect(owner,&r))return 503;
    }
    if(r.right<1||r.bottom<1||(!desktop&&((uint64_t)r.right*r.bottom)>16000000))return 503;
    H target=GetDC(owner),full=0,small=0,src=0,dst=0,bitmap=0,encoded=0,global=0;
    if(desktop==3&&(r.right>8192||r.bottom>8192||(uint64_t)r.right*r.bottom>9000000))
        desktop=2;
    // 只提高课堂展示（desktop=0）的长边上限，旧桌面档保留 800。桌面权限由入口另行校验。
    int limit=desktop==3?8192:desktop==2?1920:desktop?800:1280;
    int w=r.right>limit?limit:r.right,h=(int)((uint64_t)w*r.bottom/r.right);
    if(h>limit){h=limit;w=(int)((uint64_t)h*r.right/r.bottom);}
    if(h<1)h=1;if(w<1)w=1;
    int result=503;
    if(!target)goto done;
    void *bits=0;
    if(prevHex){
        PreviewBitmapHeader bi={40,w,-h,1,32,0,0,0,0,0,0};
        small=CreateDIBSection(target,&bi,0,&bits,0,0);
    }
    if(!small){bits=0;small=CreateCompatibleBitmap(target,w,h);}
    if(!bitmap_surface(target,small,&dst))goto done;
    if(!desktop){
        full=CreateCompatibleBitmap(target,r.right,r.bottom);
        if(!bitmap_surface(target,full,&src))goto done;
        draw_overlay(src,r);
    }
    SetStretchBltMode(dst,4);SetBrushOrgEx(dst,0,0,0);
    if(!StretchBlt(dst,0,0,w,h,desktop?target:src,0,0,r.right,r.bottom,desktop?0x40cc0020:0xcc0020))goto done;
    // CPU 读取 DIB 前提交当前线程的批量绘图。失败帧不能写入哈希缓存。
    if(bits&&!GdiFlush())goto done;
    DeleteDC(dst);dst=0;
    uint64_t rawHash=0;
    if(prevHex&&bits){
        // 只基于客户端确认过的同尺寸画面裁剪。断线、切换分辨率和连续 60 个补丁后恢复整帧。
        int base=cacheValid&&cacheDelta==delta&&cacheMode==desktop&&cacheW==w&&cacheH==h&&
            bytes_eq((const unsigned char*)prevHex,cacheHex,8);
        rawHash=delta?measure_tiles(bits,w,h,base&&patches<60?&grids[slot]:0,&grids[1-slot],&area)
                     :preview_pixel_hash(bits,w,h);
        /* 缩放像素与上次编码帧完全一致且客户端已持有同哈希帧，直接跳过 GDI+ JPEG 编码。 */
        if(base&&cacheRawHash==rawHash){
            memcpy(cmd->result,"F3|same",8);result=200;goto done;
        }
    }
    static const Guid jpeg={0x557cf401,0x1a04,0x11d3,{0x9a,0x73,0,0,0xf8,0x1e,0xf3,0x2e}};
    if(GdipCreateBitmapFromHBITMAP(small,0,&bitmap))goto done;
    UP count=0,maxBytes=desktop>=2?1572864u:180000u;
    if(area.w){
        H crop=0;
        if(!GdipCloneBitmapAreaI(area.x,area.y,area.w,area.h,0x21808,bitmap,&crop)&&crop){
            GdipDisposeImage(bitmap);bitmap=crop;maxBytes-=10;
        }else area.w=0;
    }
    // 原画优先保留细字边缘，沿用包体上限；复杂画面降质量后仍可回退至高清。
    const U qualities[]={desktop==3?90u:82u,65,45,32};
    // 从最近可用档开始编码。小于预算一半时，下一帧尝试提升一档，避免复杂画面反复试遍所有档。
    static unsigned preferred[4];
    unsigned mode=desktop>=2&&desktop<=3?(unsigned)desktop:0;
    unsigned attempts=4;
    for(unsigned i=preferred[mode];i<attempts;i++){
        if(encode_preview(bitmap,&jpeg,qualities[i],&encoded,&global))count=GlobalSize(global);
        if(count&&count<=maxBytes){
            preferred[mode]=i&&count<maxBytes/2?i-1:i;
            break;
        }
        release_stream(encoded);encoded=0;global=0;count=0;
    }
    if(!count)goto done;
    unsigned char *p=GlobalLock(global);if(!p)goto done;
    size_t n=count;
    while(n>2 && !(p[n-2]==255&&p[n-1]==217))n--;
    if(n>2){
        if(prevHex){
            U id=delta&&bits?(U)(rawHash^(rawHash>>32)):fnv1a32(p,n);
            char hex[9];sprintf(hex,"%08x",id?id:1);
            size_t prefix=area.w?22:12;
            if((cmd->details=malloc(prefix+n))){
                sprintf(cmd->details,"F3|%s|",hex);
                // D1 后为小端 x、y、完整画布宽高。JPEG 自带局部尺寸。
                if(area.w){
                    unsigned short rect[4]={(unsigned short)area.x,(unsigned short)area.y,(unsigned short)w,(unsigned short)h};
                    memcpy(cmd->details+12,"D1",2);memcpy(cmd->details+14,rect,8);
                }
                memcpy(cmd->details+prefix,p,n);
                cmd->detailsLen=(int)(prefix+n);result=200;
                cacheValid=bits!=0;cacheDelta=delta;cacheMode=desktop;cacheW=w;cacheH=h;cacheRawHash=rawHash;
                memcpy(cacheHex,hex,9);slot=1-slot;patches=area.w?patches+1:0;
            }
        }else if((cmd->details=malloc(4*((n+2)/3)+4))){
            static const char abc[]="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
            char *out=cmd->details;*out++='F';*out++=desktop?'2':'1';*out++='|';
            for(size_t i=0;i<n;i+=3){
                U v=((U)p[i]<<16)|(i+1<n?(U)p[i+1]<<8:0)|(i+2<n?p[i+2]:0);
                *out++=abc[v>>18];*out++=abc[(v>>12)&63];*out++=i+1<n?abc[(v>>6)&63]:'=';*out++=i+2<n?abc[v&63]:'=';
            }
            *out=0;result=200;
        }
    }
    GlobalUnlock(global);
done:
    release_stream(encoded);if(bitmap)GdipDisposeImage(bitmap);
    free_surface(&src,&full);free_surface(&dst,&small);if(target)ReleaseDC(owner,target);
    if(result==503&&desktop==3)return lesson_frame_ex(cmd,2,prevHex,delta);
    return result;
}
static int lesson_frame(Command *cmd,int desktop){return lesson_frame_ex(cmd,desktop,0,0);}
static int lesson_frame_bin(Command *cmd,const char *prevHex,int mode){return lesson_frame_ex(cmd,(mode&1)?3:2,prevHex,mode>=4);}
