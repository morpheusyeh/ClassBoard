// 当前窗口只绘制一页。翻页不会确认整页已读，只有前台实际露出的教师回复才进入回执队列。
/* The lower part of the message window renders the classroom's shared conversation. */
typedef struct {U size,mask;int min,max;U page;int pos,track;} ChatScroll;
typedef struct {unsigned short year,month,weekday,day,hour,minute,second,millisecond;} ChatTime;
extern H GetForegroundWindow(void);
extern size_t strspn(const char *,const char *);
extern int GetScrollInfo(H,int,ChatScroll *);
extern int SetScrollInfo(H,int,const ChatScroll *,int);
extern int FileTimeToSystemTime(const void *,ChatTime *);
extern int SystemTimeToTzSpecificLocalTime(const void *,const ChatTime *,ChatTime *);

typedef struct {
    char id[20];
    W stamp[28],body[1232];
    int incoming,unread;
    Rect copy,link;
} ChatRow;
static const W chatClass[]=L"ClassBoardMessageHistory";
static ChatRow chatRows[24];
static char chatSeen[24][20];
static unsigned chatCount,chatSeenCount;
static U replyFeedGeneration,chatSeenGeneration;
static int chatFollowing=1,chatScrollY,chatMaxScroll;
static int chatReady,chatLegacy;
static char lastChatFeed[32769];
static H composerReplies;

static void chat_timestamp(const char *field,W *stamp){
    uint64_t seconds=0;
    size_t length=strlen(field);
    if(!length||length>12||strspn(field,"0123456789")!=length){stamp[0]=0;return;}
    for(const char *p=field;*p;p++)seconds=seconds*10+(unsigned)(*p-'0');
    if(seconds>253402300799ULL){stamp[0]=0;return;}
    uint64_t ticks=(seconds+11644473600ULL)*10000000ULL;
    U filetime[2]={(U)ticks,(U)(ticks>>32)};
    ChatTime utc,local;
    if(!FileTimeToSystemTime(filetime,&utc)){stamp[0]=0;return;}
    if(!SystemTimeToTzSpecificLocalTime(0,&utc,&local))local=utc;
    _snwprintf(stamp,28,L"%04u-%02u-%02u %02u:%02u",local.year,local.month,local.day,local.hour,local.minute);
}

// 切换设备连接时重置滚动位置。相同内容直接复用现有布局，避免轮询打断阅读。
static void composer_show_replies(const char *feed,int legacy){
    if(!composerReplies)return;
    if(feed&&replyFeedGeneration==cloudGeneration&&chatReady&&chatLegacy==legacy&&!strcmp(lastChatFeed,feed))return;
    if(replyFeedGeneration!=cloudGeneration||!feed){
        chatScrollY=0;chatFollowing=1;
    }
    replyFeedGeneration=feed?cloudGeneration:0;
    chatReady=feed!=0;
    chatLegacy=legacy;
    if(feed)memcpy(lastChatFeed,feed,strlen(feed)+1);
    else lastChatFeed[0]=0;
    chatCount=0;
    for(const char *row=feed;row&&*row&&chatCount<24;){
        const char *end=strchr(row,'\n');
        if(!end)break;
        ChatRow item={0};
        char fields[4][32],body[1232];
        const char *next=row;
        int valid=1;
        for(int i=0;i<(legacy?2:4);i++){
            const char *tab=strchr(next,'\t');
            if(!tab||tab>=end||tab-next>=32){valid=0;break;}
            size_t size=(size_t)(tab-next);
            memcpy(fields[i],next,size);fields[i][size]=0;next=tab+1;
        }
        size_t size=(size_t)(end-next);
        if(valid&&size<sizeof body){
            memcpy(body,next,size);body[size]=0;
            if(legacy){
                item.incoming=1;
                wide(fields[1],item.stamp,25);
                size_t n=0;while(item.stamp[n])n++;
                if(n&&n<23){item.stamp[n++]=' ';item.stamp[n++]='U';item.stamp[n++]='T';item.stamp[n++]='C';item.stamp[n]=0;}
            }else{
                size_t idlen=strlen(fields[1]);
                item.incoming=!strcmp(fields[0],"1");
                if(idlen&&idlen<sizeof item.id&&strspn(fields[1],"0123456789")==idlen){
                    memcpy(item.id,fields[1],idlen+1);
                    item.unread=item.incoming&&!strcmp(fields[3],"0");
                }
                chat_timestamp(fields[2],item.stamp);
            }
            wide(body,item.body,1232);
            if(item.body[0])chatRows[chatCount++]=item;
        }
        row=end+1;
    }
    InvalidateRect(composerReplies,0,0);
}

static void chat_note_seen(const ChatRow *row){
    if(!row->unread||!row->id[0])return;
    if(chatSeenGeneration!=replyFeedGeneration){chatSeenGeneration=replyFeedGeneration;chatSeenCount=0;}
    for(unsigned i=0;i<chatSeenCount;i++)if(!strcmp(chatSeen[i],row->id))return;
    if(chatSeenCount<24)memcpy(chatSeen[chatSeenCount++],row->id,sizeof row->id);
}

// 先将可见回复编号复制给网络线程，服务器确认后才从待发队列移除对应批次。
static void composer_receipts(ChatReceipts *receipt){
    if(!receipt->count){
        if(chatSeenGeneration!=cloudGeneration)return;
        receipt->count=chatSeenCount;
        char *next=receipt->ids;
        for(unsigned i=0;i<chatSeenCount;i++){
            if(i)*next++='\n';
            size_t size=strlen(chatSeen[i]);
            memcpy(next,chatSeen[i],size);next+=size;
        }
        *next=0;
    }else if(chatSeenGeneration==cloudGeneration&&receipt->count<=chatSeenCount){
        chatSeenCount-=receipt->count;
        memmove(chatSeen,chatSeen+receipt->count,chatSeenCount*sizeof(chatSeen[0]));
    }
}

static void chat_scroll(H hwnd,int y){
    if(y<0)y=0;
    if(y>chatMaxScroll)y=chatMaxScroll;
    chatScrollY=y;chatFollowing=y==chatMaxScroll;
    InvalidateRect(hwnd,0,0);
}

static IP chat_proc(H hwnd,U msg,UP wp,IP lp){
    if(msg==20)return 1;
    if(msg==0x201){SetFocus(hwnd);return 0;}
    if(msg==0x202){
        int x=(short)lp,y=(short)(lp>>16);
        for(unsigned i=0;i<chatCount;i++){
            ChatRow *row=&chatRows[i];
            if(y<row->copy.top||y>=row->copy.bottom)continue;
            if(x>=row->copy.left&&x<row->copy.right)copy_message(hwnd,row->body);
            else if(x>=row->link.left&&x<row->link.right)open_message_url(hwnd,row->body);
            return 0;
        }
        return 0;
    }
    if(msg==0x20a){
        chat_scroll(hwnd,chatScrollY-(short)(wp>>16)*dp(54)/120);
        return 0;
    }
    if(msg==0x115||msg==0x100){
        ChatScroll scroll={.size=sizeof scroll,.mask=0x17};
        GetScrollInfo(hwnd,1,&scroll);
        int action=(int)(wp&65535);
        if(msg==0x100){
            switch(action){
            case 38:action=0;break;case 40:action=1;break;case 33:action=2;break;case 34:action=3;break;
            case 36:action=6;break;case 35:action=7;break;
            default:return DefWindowProcW(hwnd,msg,wp,lp);
            }
        }
        switch(action){
        case 0:chat_scroll(hwnd,chatScrollY-dp(30));break;
        case 1:chat_scroll(hwnd,chatScrollY+dp(30));break;
        case 2:chat_scroll(hwnd,chatScrollY-(int)scroll.page);break;
        case 3:chat_scroll(hwnd,chatScrollY+(int)scroll.page);break;
        case 4:case 5:chat_scroll(hwnd,scroll.track);break;
        case 6:chat_scroll(hwnd,0);break;
        case 7:chat_scroll(hwnd,chatMaxScroll);break;
        }
        return 0;
    }
    if(msg==15){
        Paint paint;H dc=BeginPaint(hwnd,&paint);Rect area;GetClientRect(hwnd,&area);
        solid(dc,&area,RGB(240,246,251));
        if(!chatCount){
            label(dc,chatReady?L"暂无对话":L"等待学校服务器同步对话",area,dp(18),500,UI_MUTED,1|4|32);
        }
        int bubbleWidth=area.right*83/100,margin=dp(10),gap=dp(9),meta=dp(36);
        int heights[24],total=gap;
        H bodyFont=font(dp(20),500),old=SelectObject(dc,bodyFont);
        for(unsigned i=0;i<chatCount;i++){
            Rect measure=rect(0,0,bubbleWidth-margin*2,0);
            DrawTextW(dc,chatRows[i].body,-1,&measure,16|0x400|0x800);
            heights[i]=meta+measure.bottom+margin+dp(5);
            total+=heights[i]+gap;
        }
        SelectObject(dc,old);DeleteObject(bodyFont);
        chatMaxScroll=total>area.bottom?total-area.bottom:0;
        if(chatFollowing||chatScrollY>chatMaxScroll)chatScrollY=chatMaxScroll;
        ChatScroll scroll={.size=sizeof scroll,.mask=0xf,.max=total-1,.page=(U)area.bottom,.pos=chatScrollY};
        SetScrollInfo(hwnd,1,&scroll,1);
        int front=GetForegroundWindow()==messageWindow&&IsWindowVisible(messageWindow)&&replyFeedGeneration==cloudGeneration;
        int top=gap-chatScrollY;
        for(unsigned i=0;i<chatCount;i++){
            ChatRow *row=&chatRows[i];
            int bottom=top+heights[i],left=row->incoming?margin:area.right-margin-bubbleWidth;
            row->copy=row->link=rect(0,0,0,0);
            if(bottom>0&&top<area.bottom){
                Rect bubble=rect(left,top,left+bubbleWidth,bottom);
                ui_round(dc,bubble,dp(16),row->incoming?RGB(255,255,255):RGB(217,237,250));
                W caption[62];
                _snwprintf(caption,62,L"%ls  %ls",row->incoming?L"教师":L"白板",row->stamp);
                row->copy=rect(bubble.right-dp(62),top,bubble.right,top+meta);
                label(dc,L"复制",row->copy,dp(16),600,UI_ACCENT,1|4|32);
                int right=row->copy.left;
                if(message_url(row->body,0)){
                    row->link=rect(right-dp(86),top,right,top+meta);
                    label(dc,L"打开链接",row->link,dp(16),600,UI_ACCENT,1|4|32);
                    right=row->link.left;
                }
                label(dc,caption,rect(left+margin,top,right,top+meta),dp(14),600,UI_MUTED,4|32);
                Rect body=rect(left+margin,top+meta,bubble.right-margin,bottom-dp(5));
                label(dc,row->body,body,dp(20),500,UI_INK,16);
                if(front&&body.top>=0&&body.top+dp(24)<=area.bottom&&
                   body.top>=paint.area.top&&body.top+dp(24)<=paint.area.bottom)chat_note_seen(row);
            }
            top=bottom+gap;
        }
        EndPaint(hwnd,&paint);
        return 0;
    }
    return DefWindowProcW(hwnd,msg,wp,lp);
}
