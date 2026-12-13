// 这里手工声明 Win32 接口。指针、句柄和消息参数的宽度必须与目标架构的 Windows ABI 一致。
/* Win32 x64 ABI declarations used by the standalone build.
   Fixed-width declarations also support compilation by conventional MinGW-w64. */
#include <stdint.h>
#include <stddef.h>
typedef void *H;
typedef uint32_t U;
typedef int32_t L;
typedef uintptr_t UP;
typedef intptr_t IP;
typedef __WCHAR_TYPE__ W;
typedef struct {L x,y;} Point;
typedef struct {L left,top,right,bottom;} Rect;
typedef struct {H dc;int erase; Rect area;int restore,inc;unsigned char reserved[32];} Paint;
typedef struct {H hwnd;U message;UP wp;IP lp;U time;Point point;U priv;} Msg;
typedef IP (*WndProc)(H,U,UP,IP);
typedef struct {U size,style;WndProc proc;int ce,we;H instance,icon,cursor,brush;const W *menu,*name;H smallIcon;} WClass;
typedef struct {U size;Rect monitor,work;U flags;} MonitorInfo;
typedef struct {U v;void *debug;int nobg,nocodecs;} GdiInit;
typedef struct {U d1;unsigned short d2,d3;unsigned char d4[8];} Guid;
typedef struct {unsigned short vt,a,b,c;union {L number;W *str;void *p;unsigned char reserve[16];} u;} Variant;
typedef struct {Variant *args;L *named;U count,namedCount;} DispParams;
typedef struct Dispatch Dispatch;
struct Dispatch {struct {void *query,*add;U (*release)(Dispatch *);void *typeCount,*typeInfo;
L (*ids)(Dispatch *,const Guid *,W **,U,U,L *);
L (*invoke)(Dispatch *,L,const Guid *,U,unsigned short,DispParams *,Variant *,void *,U *);} *vt;};
typedef struct {short family;uint16_t port;U addr;unsigned char pad[8];} Address;
typedef struct {char *name;char **aliases;short type,len;char **list;} HostEntry;
#define REF extern
REF void *malloc(size_t);REF void free(void *); REF void *memcpy(void *,const void *,size_t); REF void *memset(void *,int,size_t);
REF size_t strlen(const char *);REF int strcmp(const char *,const char *);REF int strncmp(const char *,const char *,size_t);
REF char *strstr(const char *,const char *);REF char *strchr(const char *,int);REF int sprintf(char *,const char *,...);
REF H GetModuleHandleW(const W *);REF void ExitProcess(U);REF int CloseHandle(H);
REF H CreateThread(void *,size_t,U (*)(void *),void *,U,U *);
REF uint64_t GetTickCount64(void);REF L InterlockedIncrement(volatile L *);REF L InterlockedDecrement(volatile L *);
REF L InterlockedCompareExchange(volatile L *,L,L);REF void Sleep(U);
REF int MultiByteToWideChar(U,U,const char *,int,W *,int);
REF U GetLastError(void);REF int BCryptGenRandom(H,unsigned char *,U,U);
REF unsigned short RegisterClassExW(const WClass *);REF H CreateWindowExW(U,const W *,const W *,U,int,int,int,int,H,H,H,void *);
REF IP DefWindowProcW(H,U,UP,IP);REF IP SendMessageW(H,U,UP,IP);REF int ShowWindow(H,int);REF int UpdateWindow(H);
REF int GetMessageW(Msg *,H,U,U);REF int TranslateMessage(const Msg *);REF IP DispatchMessageW(const Msg *);
REF H LoadCursorW(H,const W *);REF H LoadIconW(H,const W *);REF int MessageBoxW(H,const W *,const W *,U);
REF H BeginPaint(H,Paint *);REF int EndPaint(H,Paint *);REF int GetClientRect(H,Rect *);REF int FillRect(H,const Rect *,H);REF int DrawTextW(H,const W *,int,Rect *,U);
REF int InvalidateRect(H,const Rect *,int);REF void PostQuitMessage(int);REF int DestroyWindow(H);REF int SetProcessDPIAware(void);
REF H MonitorFromWindow(H,U);REF int GetMonitorInfoW(H,MonitorInfo *);REF int SetWindowPos(H,H,int,int,int,int,U);
REF int GetWindowTextW(H,W *,int);REF int RoundRect(H,int,int,int,int,int,int);
REF int SetWindowTextW(H,const W *);REF H GetDC(H);REF int ReleaseDC(H,H);REF int GetDeviceCaps(H,int);
REF H CreateFontW(int,int,int,int,int,U,U,U,U,U,U,U,U,const W *);
REF H SelectObject(H,H);REF int DeleteObject(H);REF H CreateSolidBrush(U);REF U SetTextColor(H,U);REF int SetBkMode(H,int);
REF int GetSystemMetrics(int);REF H GetStockObject(int);
REF int GdiplusStartup(UP *,const GdiInit *,void *);REF void GdiplusShutdown(UP);REF H SHCreateMemStream(const unsigned char *,U);
REF int GdipLoadImageFromStream(H,H *);REF int GdipDisposeImage(H);REF int GdipGetImageWidth(H,U *);REF int GdipGetImageHeight(H,U *);
REF int GdipCreateFromHDC(H,H *);REF int GdipSetInterpolationMode(H,int);
REF int GdipDrawImageRectI(H,H,int,int,int,int);REF int GdipDeleteGraphics(H);
REF int PlaySoundW(const W *,H,U);
REF L CoInitializeEx(void *,U);REF void CoUninitialize(void);REF L CLSIDFromProgID(const W *,Guid *);REF L CoCreateInstance(const Guid *,void *,U,const Guid *,void **);
REF W *SysAllocString(const W *);REF void SysFreeString(W *);
REF int WSAStartup(unsigned short,void *);REF int WSAGetLastError(void);REF int WSACleanup(void);
REF UP socket(int,int,int);REF int bind(UP,const void *,int);REF int listen(UP,int);REF UP accept(UP,void *,int *);
REF int recv(UP,char *,int,int);REF int send(UP,const char *,int,int);REF int closesocket(UP);REF int setsockopt(UP,int,int,const char *,int);
REF int gethostname(char *,int);REF HostEntry *gethostbyname(const char *);
#define RGB(r,g,b) ((U)(r)|((U)(g)<<8)|((U)(b)<<16))
REF int GetTextExtentExPointW(H,const W *,int,int,int *,int *,Point *);
REF int TextOutW(H,int,int,const W *,int);
REF int GetTextExtentPoint32W(H,const W *,int,Point *);

extern int SaveDC(H);extern int RestoreDC(H,int);extern int IntersectClipRect(H,int,int,int,int);
