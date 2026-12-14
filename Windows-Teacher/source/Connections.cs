// 前台轮询按账号维护各班的提示进度。切换登录后，旧请求不能推进新账号的游标。
using System;
using System.IO;
using System.Collections.Generic;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Threading.Tasks;
using System.Windows.Forms;
using System.Text.RegularExpressions;

sealed partial class Teacher {
    bool localRoom;
    readonly TextBox pin=new TextBox{Width=160,MaxLength=8,UseSystemPasswordChar=true};
    readonly Label online=new Label{AutoSize=true,Padding=new Padding(0,6,0,0)};
    readonly System.Windows.Forms.Timer poll=new System.Windows.Forms.Timer{Interval=5000};
    bool polling;
    static Uri LocalAddress(string address){
        Uri u;IPAddress ip;if(!Uri.TryCreate(address,UriKind.Absolute,out u)||u.Scheme!="http"||u.Port!=18765||u.UserInfo!=""||u.Query!=""||u.AbsolutePath!="/"||!IPAddress.TryParse(u.Host,out ip))throw new Exception("请使用白板显示的局域网 http://IP:18765 地址。");
        var b=ip.GetAddressBytes();
        if(b.Length!=4||!(b[0]==10||b[0]==192&&b[1]==168||b[0]==172&&b[1]>=16&&b[1]<=31||b[0]==100&&b[1]>=64&&b[1]<128||b[0]==169&&b[1]==254))throw new Exception("此地址不属于支持的本地网络。");
        return u;
    }
    void UseAddress(string raw){
        Uri u;if(!Uri.TryCreate(raw,UriKind.Absolute,out u)||!string.IsNullOrEmpty(u.UserInfo))throw new Exception("无效的教室二维码。");
        if(key!="")throw new Exception("切换连接前请先退出当前账号。");
        requestedRoom="";
        if(u.Scheme=="http"){LocalAddress(raw);pin.Text=u.Fragment.TrimStart('#');}
        else if(u.Scheme=="https"){var m=Regex.Match(u.AbsolutePath,"^/b/([a-z0-9-]{1,31})/?$");if(m.Success)requestedRoom=m.Groups[1].Value;else if(u.AbsolutePath!="/")throw new Exception("无效的教室二维码。");}
        else throw new Exception("二维码未包含白板地址。");
        host.Text=u.GetLeftPart(UriPartial.Authority);status.Text="已识别教室地址，请连接。";
    }
    async Task Pair(){
        if(key!="")throw new Exception("请先退出当前连接。");var uri=LocalAddress(host.Text.Trim());
        if(!Regex.IsMatch(pin.Text,"^[0-9]{8}$"))throw new Exception("请输入白板上的 8 位配对码。");
        origin=new Uri(uri.GetLeftPart(UriPartial.Authority));key="";var token=await Post("/api/pair",new ByteArrayContent(Utf(pin.Text)));
        if(!Regex.IsMatch(token,"^[a-f0-9]{32}$"))throw new Exception("配对失败。");
        localRoom=true;key=token;loginOwner="local";rooms.Items.Clear();rooms.Items.Add(new Item{Id="local",Name=origin.Host});rooms.SelectedIndex=0;ApplyAliases();pin.Clear();ShowLogin(false);
    }
    void InitConnections(Control account){
        Add(account,"局域网白板配对码",pin);var pairBtn=ActionButton(account,"使用配对码直连",Pair);StyleTint(pairBtn);
        online.ForeColor=IosMuted;online.Margin=new Padding(8,6,4,0);
        top.Controls.Add(online);poll.Tick+=async(s,e)=>{if(polling||busy||streaming||rtcActive||rooms.SelectedItem==null||key.Length==0)return;
            var r=Selected(rooms);polling=true;try{string raw=await Api("status",room:r);if(rooms.SelectedItem!=r)return;online.Text=State(raw);
                if(raw.StartsWith("offline|"))feedbackLine.Text="白板离线，暂时无法读取回应";
                else await ReadFeedback(r);}
            catch{if(rooms.SelectedItem==r){online.Text="连接待确认";feedbackLine.Text="暂时无法读取回应";}}finally{polling=false;}
        };
        poll.Tick+=async(s,e)=>await PollInbox();
        FormClosed+=(s,e)=>poll.Dispose();
        poll.Start();
        tabs.SelectedIndexChanged+=(s,e)=>{if((streaming||rtcActive)&&tabs.SelectedTab!=null&&tabs.SelectedTab.Text!="实时通话")CancelStream();};
    }
    bool checkingInbox;
    readonly Dictionary<string,long> inboxCursors=new Dictionary<string,long>();
    string inboxSession="";
    DateTime retryHeadsAt;
    async Task<Dictionary<string,long>> InboxHeads(){
        if(DateTime.UtcNow<retryHeadsAt)return null;
        try{
            var raw=await Post("/account/inbox-heads",new ByteArrayContent(EmptyRequest));
            var heads=new Dictionary<string,long>();
            foreach(var row in raw.Split('\n')){
                if(row.Length==0)continue;
                var fields=row.Split('\t');
                if(fields.Length!=2||!long.TryParse(fields[1],out var id)||id<0)return null;
                heads[fields[0]]=id;
            }
            return heads;
        }catch(ApiException ex) when(ex.Code==404){
            retryHeadsAt=DateTime.UtcNow.AddMinutes(5);
            return null;
        }
    }
    void SaveInboxCursor(string room,long latest){
        Atomic(Entry(room,".inbox-latest"),Utf(latest.ToString()));
        inboxCursors[room]=latest;
    }
    // 下一页使用当前最小序号作为排他上界。旧服务忽略游标时，遇到重复首页立即停止。
    async Task<string> HistoryPages(Item room,string action,byte[] body,long after=0){
        var result=new System.Text.StringBuilder();
        long before=long.MaxValue;
        var session=key;
        while(true){
            string raw=await Api(action,body,before==long.MaxValue?null:before.ToString(),room);
            if(key!=session)throw new OperationCanceledException();
            var rows=raw.Split(new[]{'\n'},StringSplitOptions.RemoveEmptyEntries);
            if(rows.Length==0||long.Parse(rows[0].Split('\t')[0])>=before)break;
            result.Append(raw);
            before=long.Parse(rows[rows.Length-1].Split('\t')[0]);
            if(rows.Length<(action=="inbox"?30:50)||before<=after+1)break;
        }
        return result.ToString();
    }
    // 首次读取建立基线，历史消息仍可在对话里查看。汇总接口失败时保留进度供下轮补取。
    async Task PollInbox(){
        if(checkingInbox||ActiveForm!=this||localRoom||key.Length==0||rooms.SelectedItem==null)return;
        checkingInbox=true;
        var session=key;
        try{
            if(inboxSession!=session){
                inboxCursors.Clear();inboxSession=session;retryHeadsAt=DateTime.MinValue;
            }
            Dictionary<string,long> heads;
            try{heads=await InboxHeads();}
            catch(Exception){return;} // Leave cursors intact on a failed poll.
            if(IsDisposed||ActiveForm!=this||key!=session)return;
            if(heads!=null){
                /* 汇总结果出现未收录且未手动隐藏的新授权教室时，增量追加到列表而不打断当前预览。 */
                var existingIds=new HashSet<string>(rooms.Items.Cast<Item>().Select(i=>i.Id),StringComparer.Ordinal);
                if(heads.Keys.Any(id=>!existingIds.Contains(id)&&!File.Exists(Entry(id,".hidden")))){
                    try{await SyncNewRooms();}catch(Exception){}
                    if(IsDisposed||ActiveForm!=this||key!=session)return;
                }
            }
            // 每批最多三个网络请求。弹窗仍在 UI 线程逐一显示，避免嵌套模态窗口。
            var targets=rooms.Items.Cast<Item>().ToArray();
            for(int offset=0;offset<targets.Length;offset+=3){
                if(IsDisposed||ActiveForm!=this||key!=session)return;
                var batch=targets.Skip(offset).Take(3).Select(r=>ReadRoomUpdates(r,session,heads));
                foreach(var present in await Task.WhenAll(batch)){
                    if(IsDisposed||ActiveForm!=this||key!=session)return;
                    try{if(present!=null)present();}
                    catch(Exception ex){System.Diagnostics.Trace.WriteLine("Inbox display: "+ex.GetType().Name);}
                }
            }
        }finally{checkingInbox=false;}
    }
    // 请求失败时不推进游标，下一轮补收。显示前再次确认教室仍在列表中。
    async Task<Action> ReadRoomUpdates(Item room,string session,Dictionary<string,long> heads){
        try{
            if(!inboxCursors.TryGetValue(room.Id,out var previous)){
                string path=Entry(room.Id,".inbox-latest");
                if(!File.Exists(path)||!long.TryParse(File.ReadAllText(path),out previous))previous=-1;
                inboxCursors[room.Id]=previous;
            }
            if(heads!=null){
                if(!heads.TryGetValue(room.Id,out var head)||head==previous)return null;
                if(previous<0||head<previous){SaveInboxCursor(room.Id,head);return null;}
            }
            string raw=await HistoryPages(room,"inbox",null,previous);
            if(IsDisposed||ActiveForm!=this||key!=session||!rooms.Items.Contains(room))return null;
            long latest=0;
            var messages=new System.Collections.Generic.List<InboxMessage>();
            foreach(var row in raw.Split('\n').Reverse()){
                var fields=row.Split(new[]{'\t'},3);
                long seq;
                if(fields.Length!=3||!long.TryParse(fields[0],out seq))continue;
                latest=Math.Max(latest,seq);
                if(previous>=0&&seq>previous)messages.Add(new InboxMessage{Room=room,Seq=seq,Body=fields[2]});
            }
            return ()=>{
                if(!rooms.Items.Contains(room))return;
                if(messages.Count>0)ReplyPanel(room.Name+" · 新白板消息",messages);
                if(previous!=latest&&key==session&&rooms.Items.Contains(room))SaveInboxCursor(room.Id,latest);
            };
        }catch(Exception ex){
            System.Diagnostics.Trace.WriteLine("Inbox poll: "+ex.GetType().Name);
            return null;
        }
    }
    async Task ReadFeedback(Item room){
        try{
            string reply=await Api("plan",Utf("feedback"),room:room);
            if(rooms.SelectedItem==room)feedbackLine.Text=reply.StartsWith("B1|")?reply.Substring(3):"当前白板未返回课堂反馈";
        }catch{
            if(rooms.SelectedItem==room)feedbackLine.Text="暂时无法读取回应，请检查连接和白板版本";
        }
    }
    async Task HideRoom(bool restore){
        EnsureRoom();if(localRoom)throw new Exception("局域网教室可通过退出连接移除。");
        if(!restore){var r=Selected(rooms);if(rooms.Items.Count==1)throw new Exception("仅剩一个教室，可退出连接。");
            if(MessageBox.Show(this,"从本机列表移除 "+r.Name+"？可用“恢复已移除教室”加回。","管理教室",MessageBoxButtons.YesNo)!=DialogResult.Yes)return;Atomic(Entry(r.Id,".hidden"),new byte[0]);}
        else foreach(var f in Directory.GetFiles(ShelfDirectory(),"*.hidden"))File.Delete(f);
        await ReadRooms();
    }
}
