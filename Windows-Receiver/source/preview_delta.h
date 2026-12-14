// 8192 边长内按 64 像素分块，缓存只含摘要。两套表用于区分最近成功帧与尚未发出的候选帧。
#define TILE_EDGE 64
typedef struct {uint64_t tiles[128*128];} TileGrid;
typedef struct {int x,y,w,h;} FrameArea;
static uint64_t measure_tiles(const U *pixels,int width,int height,const TileGrid *prior,TileGrid *next,FrameArea *area){
    uint64_t hash=(uint64_t)width*65537u+(U)height;
    int left=width,top=height,right=0,bottom=0;
    for(int y=0;y<height;y+=TILE_EDGE){
        int endY=y+TILE_EDGE<height?y+TILE_EDGE:height;
        for(int x=0;x<width;x+=TILE_EDGE){
            int endX=x+TILE_EDGE<width?x+TILE_EDGE:width;
            uint64_t tile=14695981039346656037ULL;
            for(int j=y;j<endY;j++){
                const U *row=pixels+j*width;
                for(int i=x;i<endX;i++)tile=(tile^(row[i]&0xffffffu))*1099511628211ULL;
            }
            int k=(y/TILE_EDGE)*128+x/TILE_EDGE;
            hash=(hash^tile)*1099511628211ULL;
            next->tiles[k]=tile;
            if(prior&&prior->tiles[k]!=tile){
                if(x<left)left=x;
                if(y<top)top=y;
                if(endX>right)right=endX;
                if(endY>bottom)bottom=endY;
            }
        }
    }
    *area=(FrameArea){0};
    // 变化跨越大半个屏幕时，整帧可避免合成开销。
    if(right>left&&bottom>top&&(right-left)*(bottom-top)*2<width*height)
        *area=(FrameArea){left,top,right-left,bottom-top};
    return hash;
}
