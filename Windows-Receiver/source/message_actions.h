// 复制操作保留消息原文，打开网页则需要单独识别网址，不能直接执行整段消息。
/* Clipboard and web actions are available only through a user's click. */
extern int OpenClipboard(H);
extern int EmptyClipboard(void);
extern int CloseClipboard(void);
extern void *GlobalLock(H);
extern int GlobalUnlock(H);
extern H GlobalAlloc(U,size_t);
extern H GlobalFree(H);
extern H SetClipboardData(U,H);
extern H CreatePopupMenu(void);
extern int AppendMenuW(H,U,UP,const W *);
extern int TrackPopupMenu(H,U,int,int,int,H,const Rect *);
extern int GetCursorPos(Point *);
extern int DestroyMenu(H);
extern H ShellExecuteW(H,const W *,const W *,const W *,const W *,int);
extern int lstrlenW(const W *);
extern int _wcsnicmp(const W *,const W *,size_t);
extern W *wcschr(const W *,W);

static void copy_message(H owner,const W *text){
    size_t bytes=(lstrlenW(text)+1)*sizeof(W);
    H memory=GlobalAlloc(2,bytes);
    if(!memory)return;
    void *target=GlobalLock(memory);
    if(target){
        memcpy(target,text,bytes);
        GlobalUnlock(memory);
        if(OpenClipboard(owner)){
            if(EmptyClipboard()&&SetClipboardData(13,memory))memory=0;
            CloseClipboard();
        }
    }
    if(memory)GlobalFree(memory);
}

static const W *message_url(const W *p,W *url){
    for(;*p;p++){
        int bare=!_wcsnicmp(p,L"www.",4);
        int prefix=bare?4:!_wcsnicmp(p,L"https://",8)?8:!_wcsnicmp(p,L"http://",7)?7:0;
        if(!prefix)continue;
        const W *end=p+prefix;
        while(*end&&*end>32&&!wcschr(L"<>\"'，。；！？、（）【】「」",*end))end++;
        while(end>p+prefix&&wcschr(L".,;:!?])",end[-1]))end--;
        if(end==p+prefix||wcschr(L"/?#\\",p[prefix]))continue;
        if(url){
            int offset=bare?8:0;
            if(bare)memcpy(url,L"https://",8*sizeof(W));
            memcpy(url+offset,p,(size_t)(end-p)*sizeof(W));
            url[offset+(end-p)]=0;
        }
        return end;
    }
    return 0;
}
static void open_message_url(H owner,const W *text){
    W snapshot[1232],url[1240];
    int displayed=revision,n=lstrlenW(text);
    if(n>=1232)return;
    memcpy(snapshot,text,(n+1)*sizeof(W));
    const W *next=message_url(snapshot,url);
    if(!next)return;
    if(message_url(next,0)){
        H menu=CreatePopupMenu();if(!menu)return;
        unsigned count=0;
        next=snapshot;
        while((next=message_url(next,url)))AppendMenuW(menu,0,++count,url);
        Point at={0};GetCursorPos(&at);
        int choice=TrackPopupMenu(menu,0x102,at.x,at.y,0,owner,0);
        DestroyMenu(menu);
        if(choice<=0)return;
        next=snapshot;
        while(choice--&&next)next=message_url(next,url);
        if(!next)return;
    }
    if((IP)ShellExecuteW(owner,L"open",url,0,0,1)>32&&owner==overlay&&revision==displayed)hide_message();
}
