// 对话按授权教室分组。来信与回复各有序号，引用、删除和已读状态都必须保留所属班级。
using System;
using System.Collections.Generic;
using System.Drawing;
using System.Diagnostics;
using System.Linq;
using System.Net.Http;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Windows.Forms;

sealed partial class Teacher {
    sealed class ClassroomInbox {
        public Item Room;
        public readonly List<ConversationEntry> Entries=new List<ConversationEntry>();
        public bool InboxFailed,HistoryFailed;
        public string ReplyStamp;
        public int Version;
        public InboxMessage LatestMessage=>Entries.Where(entry=>!entry.Outgoing)
            .OrderByDescending(entry=>entry.Sequence).FirstOrDefault()?.Message;
        // 最近一条白板来信条目，用于将最新收到消息的班级排到列表最上方。
        public ConversationEntry LatestReceived=>Entries.Where(entry=>!entry.Outgoing)
            .OrderByDescending(entry=>entry.Date).ThenByDescending(entry=>entry.Sequence).FirstOrDefault();
        public override string ToString(){return Room.Name;}
    }

    sealed class ConversationDraft {
        public string Text="",Status="",RetryText="",Nonce;
        public InboxMessage Quote;
        public long RetrySource;
        public bool FullScreen,RetryDisplay,Sending;
        public NoticeTone Tone;
    }

    sealed class ConversationEntry {
        public long Sequence;
        public DateTimeOffset Date;
        public string Text,Source,Destination;
        public long? ReadAt;
        public InboxMessage Message;
        public InboxPhoto Photo;
        public bool Outgoing=>Message==null;
        public string DeliveryStatus=>Destination=="全屏展示"?"已展示":
            !ReadAt.HasValue?"已读状态未知":ReadAt.Value>0?"已读":"未读";
    }

    void AddInboxPage(){
        var inbox=new TabPage("白板消息"){BackColor=IosBg,Padding=new Padding(16,12,16,12)};
        var toolbar=new FlowLayoutPanel{Dock=DockStyle.Top,AutoSize=true,BackColor=IosCard,Padding=new Padding(12,8,12,8)};
        toolbar.Paint+=PaintSurface;
        var refresh=new PressButton{Text="刷新消息",AutoSize=true};StylePrimary(refresh);
        var summary=new Label{Text="白板消息",AutoSize=true,ForeColor=IosMuted,Margin=new Padding(8,10,8,6)};
        toolbar.Controls.Add(refresh);
        var erase=new PressButton{Text="清空对话",AutoSize=true};
        StyleDanger(erase);toolbar.Controls.Add(erase);
        ActionButton(toolbar,"当前控制教室发件设置",ChangeBoardMessaging);
        toolbar.Controls.Add(summary);

        var columns=new TableLayoutPanel{Dock=DockStyle.Fill,ColumnCount=2,RowCount=1,Padding=new Padding(0,8,0,0)};
        columns.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute,205));
        columns.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,100));
        var list=new ListBox{Dock=DockStyle.Fill,IntegralHeight=false,BackColor=IosCard,ForeColor=IosInk,AccessibleName="班级对话列表",HorizontalScrollbar=true};
        var conversation=new Panel{Dock=DockStyle.Fill,BackColor=IosBg,Padding=new Padding(8,0,0,0)};
        var heading=new Label{Dock=DockStyle.Top,AutoSize=false,Height=37,TextAlign=ContentAlignment.MiddleLeft,ForeColor=IosInk};
        var timeline=new FlowLayoutPanel{Dock=DockStyle.Fill,AutoScroll=true,FlowDirection=FlowDirection.TopDown,
            WrapContents=false,BackColor=IosBg,AccessibleName="历史对话"};
        Func<Task> load=null;
        Action render=null;
        int historyGeneration=0;
        var composer=BuildConversationComposer(list,erase,()=>historyGeneration++,()=>render(),out var syncComposer,out var quoteMessage);
        conversation.Controls.Add(timeline);
        conversation.Controls.Add(composer);
        conversation.Controls.Add(heading);
        var classroomList=new Panel{Dock=DockStyle.Fill,BackColor=IosBg};
        classroomList.Controls.Add(list);
        classroomList.Controls.Add(new Label{Text="班级对话",Dock=DockStyle.Top,Height=37,TextAlign=ContentAlignment.MiddleLeft,ForeColor=IosInk});
        columns.Controls.Add(classroomList,0,0);
        columns.Controls.Add(conversation,1,0);
        inbox.Controls.Add(columns);
        inbox.Controls.Add(toolbar);
        tabs.TabPages.Add(inbox);

        bool refilling=false,loading=false;
        render=()=>{
            syncComposer();
            var classroom=list.SelectedItem as ClassroomInbox;
            int previousScroll=-timeline.AutoScrollPosition.Y;
            bool follow=!Equals(timeline.Tag,classroom?.Room.Id)||
                previousScroll+timeline.ClientSize.Height>=timeline.DisplayRectangle.Height-24;
            timeline.Tag=classroom?.Room.Id;
            timeline.SuspendLayout();
            try{
                foreach(Control item in timeline.Controls.Cast<Control>().ToArray())item.Dispose();
                heading.Text=classroom?.Room.Name??"选择班级打开历史对话";
                if(classroom==null)return;
                if(classroom.InboxFailed)AddConversationNote(timeline,"未能读取该班消息。");
                if(classroom.HistoryFailed)AddConversationNote(timeline,"未能读取该班回复记录。");
                if(classroom.Entries.Count==0&&!classroom.InboxFailed&&!classroom.HistoryFailed)AddConversationNote(timeline,"暂无对话。");
                foreach(var entry in classroom.Entries.OrderBy(item=>item.Date).ThenBy(item=>item.Outgoing).ThenBy(item=>item.Sequence)){
                    var row=BuildConversationRow(entry,quoteMessage,
                        preview=>OpenConversationPhoto(inbox,classroom,list,entry.Photo,preview,summary));
                    timeline.Controls.Add(row);
                    RememberStyles(row,true);
                }
                ResizeConversation(timeline);
            }finally{
                timeline.ResumeLayout(true);
                if(follow&&timeline.Controls.Count>0)timeline.ScrollControlIntoView(timeline.Controls[timeline.Controls.Count-1]);
                else timeline.AutoScrollPosition=new Point(0,previousScroll);
            }
        };
        timeline.ClientSizeChanged+=(s,e)=>ResizeConversation(timeline);
        list.SelectedIndexChanged+=(s,e)=>{if(!refilling)render();};

        Action clear=()=>{
            list.Items.Clear();
            render();
        };
        load=async()=>{
            if(localRoom||key.Length==0){clear();summary.Text="请先登录学校服务器。";return;}
            if(loading)return;
            var session=key;
            loading=true;refresh.Enabled=false;summary.Text="正在读取各班消息…";
            try{
                int version=historyGeneration;
                var groups=await ReadInbox(session);
                if(version!=historyGeneration){summary.Text="白板消息";return;}
                if(IsDisposed||key!=session)return;
                // 按最新收到白板来信的时间降序排列班级，无来信班级保持原授权顺序排在后面。
                groups=groups.Select((group,index)=>new{group,index,latest=group.LatestReceived})
                    .OrderByDescending(item=>item.latest!=null)
                    .ThenByDescending(item=>item.latest?.Date??DateTimeOffset.MinValue)
                    .ThenByDescending(item=>item.latest?.Sequence??0)
                    .ThenBy(item=>item.index)
                    .Select(item=>item.group).ToList();
                string previous=(list.SelectedItem as ClassroomInbox)?.Room.Id;
                refilling=true;
                try{
                    list.Items.Clear();list.Items.AddRange(groups.ToArray());
                    list.SelectedItem=groups.FirstOrDefault(group=>group.Room.Id==previous);
                }finally{refilling=false;}
                render();
                summary.Text=groups.Count==0?"暂无授权班级":"白板消息";
            }catch(Exception ex){
                if(!IsDisposed&&key==session){clear();summary.Text="未能读取消息："+ex.GetBaseException().Message;}
            }finally{
                loading=false;
                if(!refresh.IsDisposed)refresh.Enabled=true;
            }
        };
        refresh.Click+=async(s,e)=>await load();
        tabs.SelectedIndexChanged+=async(s,e)=>{
            if(key.Length==0)clear();
            if(tabs.SelectedTab==inbox)await load();
        };
        render();
    }

    Control BuildConversationComposer(ListBox roomsList,Button erase,Action cleared,Action render,
        out Action syncComposer,out Action<InboxMessage> quoteMessage){
        var panel=new TableLayoutPanel{Dock=DockStyle.Bottom,AutoSize=true,AutoSizeMode=AutoSizeMode.GrowAndShrink,
            ColumnCount=1,BackColor=IosCard,Padding=new Padding(9,7,9,7)};
        panel.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,100));
        panel.Paint+=PaintSurface;
        var windowState=new Label{AutoSize=true,ForeColor=IosMuted};
        var fullScreen=new CheckBox{Text="全屏展示回复（全班可见）",AutoSize=true};
        var destination=new FlowLayoutPanel{AutoSize=true,Dock=DockStyle.Fill,WrapContents=true,Margin=Padding.Empty};
        destination.Controls.AddRange(new Control[]{windowState,fullScreen});
        var quoteText=new Label{AutoSize=true,AutoEllipsis=true,ForeColor=IosMuted,UseMnemonic=false};
        var clearQuote=new PressButton{Text="取消引用",AutoSize=true};StyleNeutral(clearQuote);
        var quoteBar=new FlowLayoutPanel{AutoSize=true,Dock=DockStyle.Fill,WrapContents=true,Margin=Padding.Empty};
        quoteBar.Controls.AddRange(new Control[]{quoteText,clearQuote});
        var line=new Label{Dock=DockStyle.Top,AutoSize=true,ForeColor=IosMuted};
        var length=new Label{AutoSize=true,ForeColor=IosMuted};
        var editor=new TextBox{Multiline=true,Height=48,MaxLength=300,ScrollBars=ScrollBars.Vertical,
            Dock=DockStyle.Top,AccessibleName="输入回复",BackColor=IosFill,ForeColor=IosInk};
        editor.FontChanged+=(s,e)=>editor.Height=editor.Font.Height*2+12;
        var dictate=DictationButton(editor,line,300,this,out var stopDictation);
        var send=new PressButton{Text="发送回复",AutoSize=true};StylePrimary(send);
        var buttons=new FlowLayoutPanel{AutoSize=true,Dock=DockStyle.Fill,WrapContents=true,Margin=Padding.Empty};
        buttons.Controls.AddRange(new Control[]{dictate,send,length});
        panel.Controls.Add(quoteBar,0,0);panel.Controls.Add(destination,0,1);
        panel.Controls.Add(editor,0,2);panel.Controls.Add(buttons,0,3);panel.Controls.Add(line,0,4);

        var drafts=new Dictionary<string,ConversationDraft>();
        ConversationDraft active=null;
        string session="",roomID=null;
        bool updating=false,polling=false;
        Func<ClassroomInbox> selected=()=>roomsList.SelectedItem as ClassroomInbox;
        Func<InboxMessage> target=()=>active?.Quote??selected()?.LatestMessage;
        Action updateButtons=()=>{
            var current=selected();
            erase.Enabled=active!=null&&!active.Sending&&current!=null&&!current.InboxFailed&&!current.HistoryFailed&&current.Entries.Count>0;
            bool enabled=active!=null&&!active.Sending&&target()!=null;
            length.Text=editor.TextLength+" / 300";
            editor.Enabled=fullScreen.Enabled=enabled;
            if(dictate.Text=="语音转文字")dictate.Enabled=enabled;
            clearQuote.Enabled=active!=null&&!active.Sending;
            send.Enabled=enabled&&dictate.Text!="结束听写"&&ReplyText(editor.Text).Length>0;
            send.Text=fullScreen.Checked?"发送全屏回复":"发送回复";
        };
        Action updateStatus=()=>{
            var text=active==null?"":active.Status.Length>0?active.Status:target()==null?"收到白板消息后可回复。":
                "默认发送到白板发消息窗口。";
            SetNotice(line,text,active?.Tone??NoticeTone.Progress);
        };
        Action updateQuote=()=>{
            var entry=active?.Quote;
            quoteBar.Visible=entry!=null;
            quoteText.Text=entry==null?"":"引用 #"+entry.Seq+" · "+(entry.Body.Length>30?entry.Body.Substring(0,30)+"…":entry.Body);
        };
        var poll=new Timer{Interval=2500};
        Func<Task> pollWindow=async()=>{
            var group=selected();
            var room=group?.Room;
            if(!panel.Visible||room==null||polling||key!=session||localRoom)return;
            var requestedSession=session;
            polling=true;
            var result="白板发消息窗口状态未知";
            try{
                try{result=await ReadReplyWindow(room);}
                catch(Exception){}
                if(panel.IsDisposed||session!=requestedSession||key!=requestedSession||selected()!=group)return;
                windowState.Text=result;
                if(active?.Sending==true)return;
                string stamp=null;
                try{stamp=await Api("replyhistory",Utf("stamp"),room:room);}
                catch(ApiException ex) when(ex.Code==400){}
                catch(Exception){return;}
                if(panel.IsDisposed||key!=requestedSession||selected()!=group)return;
                if(stamp!=null&&stamp==group.ReplyStamp&&!group.HistoryFailed)return;
                bool changed=await RefreshConversationHistory(group,requestedSession);
                if(!group.HistoryFailed)group.ReplyStamp=stamp;
                if(changed&&!panel.IsDisposed&&panel.Visible&&key==requestedSession&&selected()==group)render();
            }finally{polling=false;}
        };
        poll.Tick+=async(s,e)=>await pollWindow();
        panel.Disposed+=(s,e)=>poll.Dispose();
        panel.VisibleChanged+=(s,e)=>{
            if(panel.Visible){poll.Start();_=pollWindow();}
            else{poll.Stop();stopDictation();}
        };
        syncComposer=()=>{
            var id=selected()?.Room.Id;
            if(session!=key||roomID!=id){
                if(session!=key){drafts.Clear();session=key;}
                stopDictation();
                roomID=id;
                active=null;
                if(id!=null&&session.Length>0&&!localRoom){
                    if(!drafts.TryGetValue(id,out active))drafts.Add(id,active=new ConversationDraft());
                }
                updating=true;
                editor.Text=active?.Text??"";
                fullScreen.Checked=active?.FullScreen??false;
                updating=false;
                windowState.Text="正在读取白板窗口状态…";
            }
            panel.Visible=active!=null;
            updateQuote();
            if(dictate.Text!="结束听写")updateStatus();
            updateButtons();
            _=pollWindow();
        };
        quoteMessage=entry=>{
            if(active==null||active.Sending||entry.Room.Id!=roomID)return;
            active.Quote=entry;active.Nonce=null;active.Status="";
            updateQuote();updateStatus();editor.Focus();
        };
        erase.Click+=async(s,e)=>{
            var group=selected();
            var draft=active;
            if(group==null||draft==null||draft.Sending)return;
            var account=key;
            long received=group.Entries.Where(row=>!row.Outgoing).Select(row=>row.Sequence).DefaultIfEmpty().Max();
            long sent=group.Entries.Where(row=>row.Outgoing).Select(row=>row.Sequence).DefaultIfEmpty().Max();
            if(MessageBox.Show(this,"清空「"+group.Room.Name+"」的对话？此账号各端会同步清空，白板和其他账号保留记录。",
                "清空对话",MessageBoxButtons.YesNo,MessageBoxIcon.Warning,MessageBoxDefaultButton.Button2)!=DialogResult.Yes||
                account!=key||group!=selected())return;
            draft.Sending=true;updateButtons();
            try{
                if(await Api("chatclear",Utf(received+":"+sent),room:group.Room)!="cleared")throw new Exception();
                if(account!=key||panel.IsDisposed)return;
                cleared();
                draft.Quote=null;draft.Nonce=null;draft.Status="";
                foreach(var current in roomsList.Items.Cast<ClassroomInbox>().Where(x=>x.Room.Id==group.Room.Id)){
                    current.Entries.RemoveAll(row=>row.Sequence<=(row.Outgoing?sent:received));
                    current.Version++;
                }
            }catch(Exception){
                draft.Status="清空失败，请检查连接或更新学校服务器。";draft.Tone=NoticeTone.Error;
            }finally{
                draft.Sending=false;
                if(!panel.IsDisposed&&account==key)render();
            }
        };
        clearQuote.Click+=(s,e)=>{
            if(active==null)return;
            active.Quote=null;active.Nonce=null;active.Status="";
            updateQuote();updateStatus();updateButtons();
        };
        editor.TextChanged+=(s,e)=>{
            if(!updating&&active!=null)active.Text=editor.Text;
            updateButtons();
        };
        fullScreen.CheckedChanged+=(s,e)=>{
            if(!updating&&active!=null)active.FullScreen=fullScreen.Checked;
            updateButtons();
        };
        dictate.TextChanged+=(s,e)=>updateButtons();
        send.Click+=async(s,e)=>{
            var classroom=selected();
            var draft=active;
            var original=target();
            var body=ReplyText(editor.Text);
            if(classroom==null||draft==null||draft.Sending||original==null||body.Length==0||dictate.Text=="结束听写")return;
            bool display=draft.FullScreen;
            if(draft.Nonce==null||draft.RetryText!=body||draft.RetryDisplay!=display){
                draft.Nonce=Guid.NewGuid().ToString("N");draft.RetrySource=original.Seq;
                draft.RetryText=body;draft.RetryDisplay=display;
            }
            var sendingSession=session;
            draft.Sending=true;draft.Tone=NoticeTone.Progress;draft.Status="正在发送…";
            updateStatus();updateButtons();
            try{
                await SendReply(sendingSession,classroom.Room,draft.RetrySource,draft.Nonce,body,display);
                draft.Text="";draft.Quote=null;draft.Nonce=null;draft.FullScreen=false;
                draft.Tone=NoticeTone.Success;
                draft.Status=display?"白板已确认全屏展示。":"回复已保存，白板联网后可在发件窗口查看。";
                if(key==sendingSession&&!IsDisposed){
                    var updated=roomsList.Items.OfType<ClassroomInbox>().FirstOrDefault(group=>group.Room.Id==classroom.Room.Id);
                    if(updated!=null){
                        await RefreshConversationHistory(updated,sendingSession);
                        if(!IsDisposed&&key==sendingSession&&selected()==updated)render();
                    }
                }
            }catch(ApiException ex) when(ex.Reason=="source-missing"){
                draft.Quote=null;draft.Nonce=null;draft.Tone=NoticeTone.Error;
                draft.Status="原消息已过期，请刷新对话后重试。";
            }catch(Exception ex){
                draft.Tone=NoticeTone.Error;draft.Status=ex.GetBaseException().Message;
            }finally{
                draft.Sending=false;
                if(!panel.IsDisposed&&key==sendingSession&&active==draft){
                    updating=true;editor.Text=draft.Text;fullScreen.Checked=draft.FullScreen;updating=false;
                    updateQuote();updateStatus();updateButtons();
                }
            }
        };
        editor.KeyDown+=(s,e)=>{
            if(e.KeyCode==Keys.Enter&&e.Control&&!e.Shift&&!e.Alt&&send.Enabled){
                e.SuppressKeyPress=true;send.PerformClick();
            }
        };
        return panel;
    }

    void AddConversationNote(FlowLayoutPanel timeline,string note){
        var label=new Label{Text=note,AutoSize=true,ForeColor=IosMuted,Margin=new Padding(8)};
        timeline.Controls.Add(label);RememberStyles(label,true);
    }

    static void OpenMessageLink(string text){
        var address=text.StartsWith("www.",StringComparison.OrdinalIgnoreCase)?"https://"+text:text;
        if(!Uri.TryCreate(address,UriKind.Absolute,out var url)||
            (url.Scheme!="http"&&url.Scheme!="https")||url.Host.Length==0)return;
        try{Process.Start(new ProcessStartInfo(url.AbsoluteUri){UseShellExecute=true});}
        catch(System.ComponentModel.Win32Exception){MessageBox.Show("无法打开浏览器。");}
    }

    LinkLabel ConversationText(string body){
        var label=new LinkLabel{AutoSize=true,Text=body,UseMnemonic=false,ForeColor=IosInk,
            LinkColor=IosBlue,ActiveLinkColor=IosBlue,Margin=new Padding(3,4,3,4)};
        label.Links.Clear();
        foreach(Match match in Regex.Matches(body,@"(?:https?://|\bwww\.)[^\s<>""'，。；！？、（）【】「」]+",RegexOptions.IgnoreCase)){
            string link=match.Value.TrimEnd('.',',',';',':','!', '?',')',']');
            int start=new System.Globalization.StringInfo(body.Substring(0,match.Index)).LengthInTextElements;
            int length=new System.Globalization.StringInfo(link).LengthInTextElements;
            label.Links.Add(start,length,link);
        }
        label.LinkClicked+=(s,e)=>OpenMessageLink((string)e.Link.LinkData);
        return label;
    }

    Control BuildConversationRow(ConversationEntry entry,Action<InboxMessage> quote,Func<bool,Task> photo){
        var row=new TableLayoutPanel{AutoSize=true,AutoSizeMode=AutoSizeMode.GrowAndShrink,ColumnCount=2,RowCount=1,
            Margin=new Padding(0,3,0,7)};
        row.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,entry.Outgoing?17:83));
        row.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,entry.Outgoing?83:17));
        var bubble=new FlowLayoutPanel{AutoSize=true,AutoSizeMode=AutoSizeMode.GrowAndShrink,Dock=DockStyle.Top,
            FlowDirection=FlowDirection.TopDown,WrapContents=false,Padding=new Padding(10,8,10,8),
            BackColor=entry.Outgoing?IosBlueSoft:IosCard,Margin=Padding.Empty};
        var direction=entry.Outgoing?"已发送":"收到";
        var stamp=new Label{AutoSize=true,Text=direction+" · "+entry.Date.LocalDateTime,ForeColor=IosMuted};
        var text=ConversationText(entry.Text);
        bubble.Controls.Add(stamp);bubble.Controls.Add(text);
        var actions=new ContextMenuStrip();
        actions.Items.Add("复制消息",null,(s,e)=>{
            if(String.IsNullOrEmpty(entry.Text))return;
            try{Clipboard.SetText(entry.Text);}
            catch(System.Runtime.InteropServices.ExternalException){MessageBox.Show("剪贴板正忙，请重试。");}
        });
        bubble.ContextMenuStrip=stamp.ContextMenuStrip=text.ContextMenuStrip=actions;
        row.Disposed+=(s,e)=>actions.Dispose();
        if(entry.Outgoing){
            bubble.Controls.Add(new Label{AutoSize=true,Text=entry.DeliveryStatus+" · 原消息 #"+entry.Source,ForeColor=IosMuted,UseMnemonic=false});
        }else{
            actions.Items.Add("引用这条消息",null,(s,e)=>quote(entry.Message));
            if(entry.Photo!=null){
                var photos=new FlowLayoutPanel{AutoSize=true,WrapContents=true,Margin=Padding.Empty};
                var view=new PressButton{Text="查看图片",AutoSize=true};
                var save=new PressButton{Text="保存原图",AutoSize=true};
                StyleNeutral(view);StyleNeutral(save);
                Func<bool,Task> openPhoto=async preview=>{
                    view.Enabled=save.Enabled=false;
                    try{await photo(preview);}
                    finally{if(!view.IsDisposed)view.Enabled=save.Enabled=true;}
                };
                view.Click+=async(s,e)=>await openPhoto(true);
                save.Click+=async(s,e)=>await openPhoto(false);
                photos.Controls.AddRange(new Control[]{view,save});
                bubble.Controls.Add(photos);
            }
        }
        row.Controls.Add(bubble,entry.Outgoing?1:0,0);
        return row;
    }

    static void ResizeConversation(FlowLayoutPanel timeline){
        int width=Math.Max(30,timeline.ClientSize.Width-SystemInformation.VerticalScrollBarWidth-4);
        int bubbleWidth=Math.Max(24,width*83/100-27);
        foreach(Control row in timeline.Controls){
            if(!(row is TableLayoutPanel))continue;
            row.MaximumSize=new Size(width,0);
            row.MinimumSize=new Size(width,0);
            var bubble=row.Controls[0];
            foreach(Control control in bubble.Controls)control.MaximumSize=new Size(bubbleWidth,0);
        }
    }

    async Task OpenConversationPhoto(TabPage inbox,ClassroomInbox classroom,ListBox list,InboxPhoto photo,bool preview,Label summary){
        var session=key;
        try{
            var bytes=await ReadInboxPhoto(photo);
            if(IsDisposed||key!=session||tabs.SelectedTab!=inbox||
                (list.SelectedItem as ClassroomInbox)?.Room.Id!=classroom.Room.Id)return;
            if(preview)ShowInboxPhoto(photo,bytes);
            else SaveInboxPhoto(this,photo,bytes);
        }catch(Exception ex){
            if(!IsDisposed&&key==session)summary.Text=(preview?"无法查看图片：":"原图未能保存：")+ex.GetBaseException().Message;
        }
    }

    async Task<List<ClassroomInbox>> ReadInbox(string session){
        string allowed=await Post("/account/rooms",new ByteArrayContent(new byte[0]));
        var groups=new List<ClassroomInbox>();
        foreach(string line in allowed.Split('\n')){
            var fields=line.Split('\t');
            if(fields.Length!=2||!Regex.IsMatch(fields[0],"^[a-z0-9][a-z0-9-]{0,30}$"))continue;
            if(key!=session||IsDisposed)break;
            var classroom=new Item{Id=fields[0],Name=FormatRoomName(fields[0],fields[1])};
            var group=new ClassroomInbox{Room=classroom};
            groups.Add(group);
            try{
                var raw=await HistoryPages(classroom,"inbox",Utf("images"));
                foreach(var row in raw.Split('\n')){
                    var record=row.Split(new[]{'\t'},4);
                    if(record.Length<3||!long.TryParse(record[0],out var seq)||!long.TryParse(record[1],out var time))continue;
                    var stamp=DateTimeOffset.FromUnixTimeSeconds(time);
                    var message=new InboxMessage{Room=classroom,Seq=seq,Body=record[2]};
                    var entry=new ConversationEntry{Sequence=seq,Date=stamp,Text=message.Body,Message=message};
                    if(record.Length==4&&record[3]=="image")
                        entry.Photo=new InboxPhoto{Room=classroom.Id,Seq=seq,Title=classroom.Name+" · "+stamp.LocalDateTime};
                    group.Entries.Add(entry);
                }
            }catch(Exception){group.InboxFailed=true;}
            if(key!=session||IsDisposed)break;
            await RefreshConversationHistory(group,session);
        }
        return groups;
    }

    // 读取期间可能发送新回复或清空对话。应用结果之前检查会话和本地版本，避免旧请求覆盖新状态。
    async Task<bool> RefreshConversationHistory(ClassroomInbox group,string session){
        try{
            string raw;
            int version=group.Version;
            int bodyIndex=5;
            try{raw=await HistoryPages(group.Room,"replyhistory",Utf("read"));}
            catch(ApiException ex) when(ex.Code==400&&key==session){
                raw=await Api("replyhistory",room:group.Room);
                bodyIndex=4;
            }
            if(key!=session||IsDisposed||version!=group.Version)return false;
            var history=new List<ConversationEntry>();
            foreach(var row in raw.Split('\n')){
                var record=row.Split(new[]{'\t'},bodyIndex+1);
                if(record.Length!=bodyIndex+1||!long.TryParse(record[0],out var seq)||!long.TryParse(record[2],out var time))continue;
                if(record[3]!="window"&&record[3]!="display")continue;
                long? readAt=bodyIndex==5&&long.TryParse(record[4],out var stamp)?(long?)stamp:null;
                history.Add(new ConversationEntry{Sequence=seq,Date=DateTimeOffset.FromUnixTimeSeconds(time),
                    Text=record[bodyIndex],Source=record[1],Destination=record[3]=="display"?"全屏展示":"白板发消息窗口",ReadAt=readAt});
            }
            bool changed=group.HistoryFailed||
                !group.Entries.Where(entry=>entry.Outgoing).Select(entry=>Tuple.Create(entry.Sequence,entry.ReadAt))
                    .SequenceEqual(history.Select(entry=>Tuple.Create(entry.Sequence,entry.ReadAt)));
            group.Entries.RemoveAll(entry=>entry.Outgoing);
            group.Entries.AddRange(history);
            group.HistoryFailed=false;
            return changed;
        }catch(Exception){
            bool changed=!group.HistoryFailed;
            group.HistoryFailed=true;
            return changed;
        }
    }
}
