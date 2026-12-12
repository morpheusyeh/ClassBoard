using System;
using System.Collections.Generic;
using System.Drawing;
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
        public override string ToString(){return Room.Name;}
    }

    sealed class ConversationEntry {
        public long Sequence;
        public DateTimeOffset Date;
        public string Text,Source,Destination;
        public InboxMessage Message;
        public InboxPhoto Photo;
        public bool Outgoing=>Message==null;
    }

    void AddInboxPage(){
        var inbox=new TabPage("白板消息"){BackColor=IosBg,Padding=new Padding(16,12,16,12)};
        var toolbar=new FlowLayoutPanel{Dock=DockStyle.Top,AutoSize=true,BackColor=IosCard,Padding=new Padding(12,8,12,8)};
        toolbar.Paint+=PaintSurface;
        var refresh=new PressButton{Text="刷新消息",AutoSize=true};StylePrimary(refresh);
        var summary=new Label{Text="白板消息",AutoSize=true,ForeColor=IosMuted,Margin=new Padding(8,10,8,6)};
        toolbar.Controls.Add(refresh);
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
        conversation.Controls.Add(timeline);
        conversation.Controls.Add(heading);
        var classroomList=new Panel{Dock=DockStyle.Fill,BackColor=IosBg};
        classroomList.Controls.Add(list);
        classroomList.Controls.Add(new Label{Text="班级对话",Dock=DockStyle.Top,Height=37,TextAlign=ContentAlignment.MiddleLeft,ForeColor=IosInk});
        columns.Controls.Add(classroomList,0,0);
        columns.Controls.Add(conversation,1,0);
        inbox.Controls.Add(columns);
        inbox.Controls.Add(toolbar);
        tabs.TabPages.Add(inbox);

        Func<Task> load=null;
        bool refilling=false,loading=false;
        Action render=()=>{
            timeline.SuspendLayout();
            try{
                foreach(Control item in timeline.Controls.Cast<Control>().ToArray())item.Dispose();
                var classroom=list.SelectedItem as ClassroomInbox;
                heading.Text=classroom?.Room.Name??"选择班级打开历史对话";
                if(classroom==null)return;
                if(classroom.InboxFailed)AddConversationNote(timeline,"未能读取该班消息。");
                if(classroom.HistoryFailed)AddConversationNote(timeline,"未能读取该班回复记录。");
                if(classroom.Entries.Count==0&&!classroom.InboxFailed&&!classroom.HistoryFailed)AddConversationNote(timeline,"暂无对话。");
                foreach(var entry in classroom.Entries.OrderBy(item=>item.Date).ThenBy(item=>item.Outgoing).ThenBy(item=>item.Sequence)){
                    var row=BuildConversationRow(entry,
                        () => ReplyPanel("回复 · "+classroom.Room.Name,new[]{entry.Message},load,composeImmediately:true),
                        preview=>OpenConversationPhoto(inbox,classroom,list,entry.Photo,preview,summary));
                    timeline.Controls.Add(row);
                    RememberStyles(row,true);
                }
                ResizeConversation(timeline);
            }finally{
                timeline.ResumeLayout(true);
                if(timeline.Controls.Count>0)timeline.ScrollControlIntoView(timeline.Controls[timeline.Controls.Count-1]);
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
                var groups=await ReadInbox(session);
                if(IsDisposed||key!=session)return;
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

    void AddConversationNote(FlowLayoutPanel timeline,string note){
        var label=new Label{Text=note,AutoSize=true,ForeColor=IosMuted,Margin=new Padding(8)};
        timeline.Controls.Add(label);RememberStyles(label,true);
    }

    Control BuildConversationRow(ConversationEntry entry,Action reply,Func<bool,Task> photo){
        var row=new TableLayoutPanel{AutoSize=true,AutoSizeMode=AutoSizeMode.GrowAndShrink,ColumnCount=2,RowCount=1,
            Margin=new Padding(0,3,0,7)};
        row.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,entry.Outgoing?17:83));
        row.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,entry.Outgoing?83:17));
        var bubble=new FlowLayoutPanel{AutoSize=true,AutoSizeMode=AutoSizeMode.GrowAndShrink,Dock=DockStyle.Top,
            FlowDirection=FlowDirection.TopDown,WrapContents=false,Padding=new Padding(10,8,10,8),
            BackColor=entry.Outgoing?IosBlueSoft:IosCard,Margin=Padding.Empty};
        var direction=entry.Outgoing?"已发送":"收到";
        var stamp=new Label{AutoSize=true,Text=direction+" · "+entry.Date.LocalDateTime,ForeColor=IosMuted};
        var text=new Label{AutoSize=true,Text=entry.Text,UseMnemonic=false,ForeColor=IosInk,Margin=new Padding(3,4,3,4)};
        bubble.Controls.Add(stamp);bubble.Controls.Add(text);
        if(entry.Outgoing){
            bubble.Controls.Add(new Label{AutoSize=true,Text=entry.Destination+" · 原消息 #"+entry.Source,ForeColor=IosMuted,UseMnemonic=false});
        }else{
            var actions=new FlowLayoutPanel{AutoSize=true,WrapContents=true,Margin=Padding.Empty};
            var respond=new PressButton{Text="回复",AutoSize=true};StyleTint(respond);
            respond.Click+=(s,e)=>reply();
            actions.Controls.Add(respond);
            if(entry.Photo!=null){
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
                actions.Controls.AddRange(new Control[]{view,save});
            }
            bubble.Controls.Add(actions);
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
                var raw=await Api("inbox",Utf("images"),room:classroom);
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
            try{
                var raw=await Api("replyhistory",room:classroom);
                foreach(var row in raw.Split('\n')){
                    var record=row.Split(new[]{'\t'},5);
                    if(record.Length!=5||!long.TryParse(record[0],out var seq)||!long.TryParse(record[2],out var time))continue;
                    if(record[3]!="window"&&record[3]!="display")continue;
                    group.Entries.Add(new ConversationEntry{Sequence=seq,Date=DateTimeOffset.FromUnixTimeSeconds(time),
                        Text=record[4],Source=record[1],Destination=record[3]=="display"?"全屏展示":"白板发消息窗口"});
                }
            }catch(Exception){group.HistoryFailed=true;}
        }
        return groups;
    }
}
