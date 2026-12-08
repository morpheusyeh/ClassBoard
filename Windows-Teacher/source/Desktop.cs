using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Security.Cryptography;
using System.IO.Compression;
using System.Diagnostics;
using System.Text;
using System.Threading.Tasks;
using System.Windows.Forms;
using System.Text.RegularExpressions;

sealed partial class Teacher {
    static byte[] RemoteMousePacket(byte op,ushort x,ushort y){
        return new byte[]{77,op,(byte)(x&255),(byte)(x>>8),(byte)(y&255),(byte)(y>>8)};
    }
    static byte[] RemoteDragPacket(ushort x1,ushort y1,ushort x2,ushort y2){
        return new byte[]{77,71,(byte)(x1&255),(byte)(x1>>8),(byte)(y1&255),(byte)(y1>>8),(byte)(x2&255),(byte)(x2>>8),(byte)(y2&255),(byte)(y2>>8)};
    }
    static byte[] RemoteWheelPacket(ushort x,ushort y,short delta){
        short d=(short)Math.Max(-1200,Math.Min(1200,(int)delta));
        return new byte[]{77,87,(byte)(x&255),(byte)(x>>8),(byte)(y&255),(byte)(y>>8),(byte)(d&255),(byte)((d>>8)&255)};
    }
    static byte[] RemoteKeyPacket(byte vk,byte mods){
        return new byte[]{77,75,vk,(byte)(mods&7)};
    }
    static byte[] RemoteTextPacket(string text){
        if(string.IsNullOrEmpty(text))return null;
        string clean=text.Replace("\r\n","\n").Replace("\r","\n");
        var sb=new StringBuilder(clean.Length);
        int used=0;
        for(int i=0;i<clean.Length;i++){
            char ch=clean[i];
            if(ch<32&&ch!='\n')continue;
            string piece=char.IsHighSurrogate(ch)&&i+1<clean.Length&&char.IsLowSurrogate(clean[i+1])?clean.Substring(i++,2):ch.ToString();
            int len=Encoding.UTF8.GetByteCount(piece);
            if(used+len>400)break;
            sb.Append(piece);used+=len;
        }
        if(used==0)return null;
        var utf=Encoding.UTF8.GetBytes(sb.ToString());
        var pkt=new byte[2+utf.Length];pkt[0]=77;pkt[1]=84;Buffer.BlockCopy(utf,0,pkt,2,utf.Length);return pkt;
    }
    static bool TryMapWinKey(Keys k,out byte vk){
        vk=0;
        int code=(int)(k&Keys.KeyCode);
        if((code>=0x20&&code<=0x28)||code==0x08||code==0x09||code==0x0d||code==0x2e||code==0x74||code==0x7a){vk=(byte)code;return true;}
        return false;
    }
    static bool MapPictureBoxPoint(PictureBox box,Point pt,out ushort ax,out ushort ay){
        ax=0;ay=0;
        if(box.Image==null||box.ClientSize.Width<1||box.ClientSize.Height<1)return false;
        int iw=box.Image.Width,ih=box.Image.Height;
        if(iw<1||ih<1)return false;
        double cw=box.ClientSize.Width,ch=box.ClientSize.Height;
        double scale=Math.Min(cw/iw,ch/ih);
        double dw=iw*scale,dh=ih*scale,ox=(cw-dw)/2.0,oy=(ch-dh)/2.0;
        double nx=(pt.X-ox)/dw,ny=(pt.Y-oy)/dh;
        if(nx<0||nx>1||ny<0||ny>1)return false;
        ax=(ushort)Math.Max(0,Math.Min(65535,(int)Math.Round(nx*65535.0)));
        ay=(ushort)Math.Max(0,Math.Min(65535,(int)Math.Round(ny*65535.0)));
        return true;
    }
    async void SendRemoteInput(Item room,byte[] payload,Action onSent,Action<string> onError){
        if(payload==null||room==null||localRoom)return;
        try{
            await Api("scene",payload,room:room);
            if(onSent!=null)onSent();
        }catch(Exception ex){
            if(onError!=null)onError(ex.GetBaseException().Message);
        }
    }
    void BindRemoteControl(PictureBox box,Func<Item> getRoom,Func<bool> isEnabled,Func<byte> getClickMode,Action onSent,Action<string> onError){
        bool down=false,dragged=false;Point startPt=Point.Empty;ushort sx=0,sy=0;
        box.MouseDown+=(s,e)=>{
            if(!isEnabled()||box.Image==null)return;
            ushort ax,ay;if(!MapPictureBoxPoint(box,e.Location,out ax,out ay))return;
            if(e.Button==MouseButtons.Right){
                SendRemoteInput(getRoom(),RemoteMousePacket(82,ax,ay),onSent,onError);
                return;
            }
            if(e.Button!=MouseButtons.Left)return;
            down=true;dragged=false;startPt=e.Location;sx=ax;sy=ay;box.Capture=true;
        };
        box.MouseMove+=(s,e)=>{
            if(!down)return;
            if(Math.Abs(e.X-startPt.X)>8||Math.Abs(e.Y-startPt.Y)>8)dragged=true;
        };
        box.MouseUp+=(s,e)=>{
            if(!down||e.Button!=MouseButtons.Left)return;
            down=false;box.Capture=false;
            if(!isEnabled())return;
            ushort ex,ey;if(!MapPictureBoxPoint(box,e.Location,out ex,out ey)){ex=sx;ey=sy;}
            byte mode=getClickMode!=null?getClickMode():(byte)76;
            if(mode==71||(mode==76&&dragged)){
                SendRemoteInput(getRoom(),RemoteDragPacket(sx,sy,ex,ey),onSent,onError);
                return;
            }
            SendRemoteInput(getRoom(),RemoteMousePacket(mode,ex,ey),onSent,onError);
        };
        box.MouseWheel+=(s,e)=>{
            if(!isEnabled()||box.Image==null||e.Delta==0)return;
            ushort ax,ay;if(!MapPictureBoxPoint(box,e.Location,out ax,out ay)){ax=32768;ay=32768;}
            SendRemoteInput(getRoom(),RemoteWheelPacket(ax,ay,(short)Math.Max(-1200,Math.Min(1200,e.Delta))),onSent,onError);
        };
    }
    FlowLayoutPanel BuildRemoteDeck(Func<Item> getRoom,Action onSent,Action<string> onError,out TextBox typeBox,out Func<byte> getClickMode,bool dark){
        var deck=new FlowLayoutPanel{AutoSize=true,WrapContents=true,BackColor=dark?Color.FromArgb(36,36,40):IosCard,Padding=new Padding(10,6,10,6),Margin=Padding.Empty};
        if(!dark)deck.Paint+=(s,e)=>{using(var pen=new Pen(IosLine))e.Graphics.DrawRectangle(pen,0,0,deck.Width-1,deck.Height-1);};
        byte currentMode=76;
        var modeButtons=new List<KeyValuePair<Button,byte>>();
        Action refreshModes=()=>{
            foreach(var kv in modeButtons){
                if(kv.Value==currentMode)StylePrimary(kv.Key);
                else if(dark)StyleBase(kv.Key,Color.FromArgb(58,58,64),Color.White,Color.FromArgb(74,74,82));
                else StyleNeutral(kv.Key);
            }
        };
        Action<string,byte> addMode=(text,m)=>{
            var b=new Button{Text=text,AutoSize=true};
            b.Click+=(s,e)=>{currentMode=m;refreshModes();};
            deck.Controls.Add(b);modeButtons.Add(new KeyValuePair<Button,byte>(b,m));
        };
        addMode("左键",76);addMode("双击",68);addMode("右键",82);addMode("拖拽",71);
        refreshModes();
        Action<string,Action> addQuick=(text,fn)=>{
            var b=new Button{Text=text,AutoSize=true};
            if(dark)StyleBase(b,Color.FromArgb(58,58,64),Color.White,Color.FromArgb(74,74,82));
            else StyleNeutral(b);
            b.Click+=(s,e)=>fn();deck.Controls.Add(b);
        };
        addQuick("← 上页",()=>SendRemoteInput(getRoom(),RemoteKeyPacket(37,0),onSent,onError));
        addQuick("→ 下页",()=>SendRemoteInput(getRoom(),RemoteKeyPacket(39,0),onSent,onError));
        addQuick("空格",()=>SendRemoteInput(getRoom(),RemoteKeyPacket(32,0),onSent,onError));
        addQuick("回车",()=>SendRemoteInput(getRoom(),RemoteKeyPacket(13,0),onSent,onError));
        addQuick("Esc",()=>SendRemoteInput(getRoom(),RemoteKeyPacket(27,0),onSent,onError));
        addQuick("F5",()=>SendRemoteInput(getRoom(),RemoteKeyPacket(116,0),onSent,onError));
        addQuick("↑ 滚",()=>SendRemoteInput(getRoom(),RemoteWheelPacket(32768,32768,240),onSent,onError));
        addQuick("↓ 滚",()=>SendRemoteInput(getRoom(),RemoteWheelPacket(32768,32768,-240),onSent,onError));
        var box=new TextBox{Width=176,Margin=new Padding(6,6,6,3),MaxLength=200};
        if(dark){box.BackColor=Color.FromArgb(50,50,56);box.ForeColor=Color.White;box.BorderStyle=BorderStyle.FixedSingle;}
        Action sendText=()=>{
            var pkt=RemoteTextPacket(box.Text);
            if(pkt==null)return;
            box.Clear();SendRemoteInput(getRoom(),pkt,onSent,onError);
        };
        box.KeyDown+=(s,e)=>{if(e.KeyCode==Keys.Enter){e.SuppressKeyPress=true;sendText();}};
        var sendBtn=new Button{Text="发送文字",AutoSize=true};StyleTint(sendBtn);
        sendBtn.Click+=(s,e)=>sendText();
        deck.Controls.Add(box);deck.Controls.Add(sendBtn);
        typeBox=box;getClickMode=()=>currentMode;
        return deck;
    }
    void AddBoardHomePage(){
        var tab=new TabPage("白板画面"){BackColor=IosBg,Padding=new Padding(16,12,16,12)};
        tabs.TabPages.Add(tab);
        var image=new PictureBox{Dock=DockStyle.Fill,SizeMode=PictureBoxSizeMode.Zoom,BackColor=Color.Black};
        var bar=new FlowLayoutPanel{Dock=DockStyle.Top,AutoSize=true,WrapContents=true,BackColor=IosCard,Padding=new Padding(12,8,12,8),Margin=Padding.Empty};
        bar.Paint+=(s,e)=>{using(var pen=new Pen(IosLine))e.Graphics.DrawRectangle(pen,0,0,bar.Width-1,bar.Height-1);};
        var live=new Button{Text="开始查看实时画面",AutoSize=true};StylePrimary(live);bar.Controls.Add(live);
        var ctrlBtn=new Button{Text="桌面操控：关",AutoSize=true};StyleNeutral(ctrlBtn);bar.Controls.Add(ctrlBtn);
        var sysBtn=new Button{Text="电脑声音：关",AutoSize=true};StyleNeutral(sysBtn);bar.Controls.Add(sysBtn);
        var micBtn=new Button{Text="麦克风：关",AutoSize=true};StyleNeutral(micBtn);bar.Controls.Add(micBtn);
        var pop=ActionButton(bar,"独立大窗 / 全屏",()=>{stopHomeAud(true);return LessonView();});StyleTint(pop);
        ActionButton(bar,"适应画面",()=>Scene("="));
        var hideBtn=ActionButton(bar,"退出白板展示",async()=>{await Api("hide");status.Text="白板已确认退出展示。";});StyleDanger(hideBtn);
        var hint=new Label{Dock=DockStyle.Bottom,Height=30,ForeColor=IosMuted,BackColor=IosBg,TextAlign=ContentAlignment.MiddleLeft,Text="点击「开始查看实时画面」预览白板主屏幕；开启「桌面操控」可直接点击与操作白板；「电脑声音 / 麦克风」可收听白板现场声音。"};
        stopHomeAud=BindAudioMonitor(sysBtn,micBtn,()=>rooms.SelectedItem as Item,()=>!IsDisposed&&!sysBtn.IsDisposed,err=>{hint.Text=err;status.Text=err;});
        var stageHost=new Panel{Dock=DockStyle.Fill,Padding=new Padding(0,10,0,4),BackColor=IosBg};
        stageHost.Controls.Add(image);
        var timer=new Timer{Interval=650};bool fetching=false;int generation=0;bool active=false,remoteCtrl=false;
        var frameHash=new[]{"00000000"};
        FlowLayoutPanel deck=null;TextBox typeBox=null;Func<byte> getMode=null;
        Action<bool> setCtrl=on=>{
            remoteCtrl=on&&!localRoom&&active;
            ctrlBtn.Text=remoteCtrl?"桌面操控：开":"桌面操控：关";
            if(remoteCtrl)StyleGreen(ctrlBtn);else StyleNeutral(ctrlBtn);
            if(deck!=null)deck.Visible=remoteCtrl;
            image.Cursor=remoteCtrl?Cursors.Cross:Cursors.Default;
            timer.Interval=remoteCtrl?280:650;
        };
        Func<Task> fetchFrame=async()=>{
            if(fetching||!active||rooms.SelectedItem==null)return;
            fetching=true;int seq=generation;
            try{
                Bitmap bitmap;
                if(localRoom){
                    var lesson=await Api("plan",Utf("display"),room:Selected(rooms));
                    if(seq!=generation||!active)return;
                    if(lesson=="F1|idle"){var old0=image.Image;image.Image=null;if(old0!=null)old0.Dispose();hint.Text="当前白板待机，无全屏展示内容";return;}
                    if(!lesson.StartsWith("F1|/9j/"))throw new IOException("未收到课堂展示图像。");
                    using(var m=new MemoryStream(Convert.FromBase64String(lesson.Substring(3))))using(var i=Image.FromStream(m))bitmap=new Bitmap(i);
                }else{
                    bitmap=await ReadDesktop(Selected(rooms),frameHash);
                }
                if(seq!=generation||!active){if(bitmap!=null)bitmap.Dispose();return;}
                if(bitmap!=null){var old=image.Image;image.Image=bitmap;if(old!=null)old.Dispose();}
                hint.Text=localRoom?"课堂展示实时画面（局域网模式）":remoteCtrl?"远程桌面操控中 · 点击画面操作白板（左键/双击/右键/拖拽/滚轮）":"Windows 主屏幕实时画面 · 按住画面拖动可移动白板图片；点击「桌面操控」可操作桌面";
            }catch(Exception ex){
                if(seq==generation){
                    generation++;active=false;frameHash[0]="00000000";setCtrl(false);timer.Stop();
                    var old=image.Image;image.Image=null;if(old!=null)old.Dispose();
                    live.Text="开始查看实时画面";StylePrimary(live);
                    hint.Text=ex.GetBaseException().Message;status.Text=ex.GetBaseException().Message;
                }
            }finally{fetching=false;}
        };
        Action<string> onCtrlErr=err=>{
            hint.Text=err;status.Text=err;
            if(err.Contains("已停止远程桌面操控"))setCtrl(false);
        };
        deck=BuildRemoteDeck(()=>rooms.SelectedItem as Item,()=>{var _=fetchFrame();},onCtrlErr,out typeBox,out getMode,false);
        deck.Dock=DockStyle.Top;deck.Visible=false;
        tab.Controls.Add(stageHost);tab.Controls.Add(deck);tab.Controls.Add(bar);tab.Controls.Add(hint);
        Action close=()=>{generation++;active=false;frameHash[0]="00000000";setCtrl(false);timer.Stop();var old=image.Image;image.Image=null;if(old!=null)old.Dispose();live.Text="开始查看实时画面";StylePrimary(live);};
        Action open=()=>{
            if(rooms.SelectedItem==null||key.Length==0){status.Text="请先登录并选择教室。";return;}
            frameHash[0]="00000000";active=true;live.Text="停止实时预览";StyleDanger(live);hint.Text="正在连接白板画面…";timer.Start();var _=fetchFrame();
        };
        live.Click+=(s,e)=>{if(active)close();else open();};
        ctrlBtn.Click+=(s,e)=>{
            if(localRoom){status.Text="远程桌面操控需要通过学校 HTTPS 服务器登录。";return;}
            if(!active)open();
            if(active)setCtrl(!remoteCtrl);
        };
        rooms.SelectedIndexChanged+=(s,e)=>{close();stopHomeAud(true);};
        tabs.SelectedIndexChanged+=(s,e)=>{if(tabs.SelectedTab!=tab){if(active)close();stopHomeAud(true);}};
        timer.Tick+=(s,e)=>{var _=fetchFrame();};
        BindDrag(image,()=>remoteCtrl);
        BindRemoteControl(image,()=>rooms.SelectedItem as Item,()=>remoteCtrl,getMode,()=>{var _=fetchFrame();},onCtrlErr);
        FormClosed+=(s,e)=>{close();stopHomeAud(true);timer.Dispose();};
    }
    Action<bool> stopHomeAud=_=>{};
    void AddDesktop(Control page,bool drag){
        var card=Card(page,"白板实时画面");
        var topRow=Row();card.Controls.Add(topRow);
        var live=new Button{Text="展开实时预览",AutoSize=true};StyleTint(live);topRow.Controls.Add(live);
        var pop=ActionButton(topRow,"独立大窗 / 全屏",LessonView);
        var image=new PictureBox{Width=820,Height=460,SizeMode=PictureBoxSizeMode.Zoom,BackColor=Color.Black,Visible=false,Margin=new Padding(0,8,0,0)};
        card.Controls.Add(image);
        var timer=new Timer{Interval=700};bool fetching=false;int generation=0;var frameHash=new[]{"00000000"};
        Action close=()=>{generation++;frameHash[0]="00000000";timer.Stop();image.Visible=false;var old=image.Image;image.Image=null;if(old!=null)old.Dispose();live.Text="展开实时预览";};
        live.Click+=(s,e)=>{if(image.Visible){close();return;}if(localRoom){status.Text="请用学校服务器账号查看主屏幕。";return;}frameHash[0]="00000000";image.Visible=true;live.Text="收起实时预览";timer.Start();};
        image.VisibleChanged+=(s,e)=>{if(!image.Visible&&timer.Enabled)close();};rooms.SelectedIndexChanged+=(s,e)=>close();
        timer.Tick+=async(s,e)=>{if(fetching||!image.Visible||rooms.SelectedItem==null)return;fetching=true;int seq=generation;
            try{var bitmap=await ReadDesktop(Selected(rooms),frameHash);if(seq!=generation||!image.Visible){if(bitmap!=null)bitmap.Dispose();return;}if(bitmap!=null){var old=image.Image;image.Image=bitmap;if(old!=null)old.Dispose();}}
            catch(Exception ex){if(seq==generation){close();status.Text=ex.GetBaseException().Message;}}finally{fetching=false;}
        };
        if(drag)BindDrag(image);
        FormClosed+=(s,e)=>{close();timer.Dispose();};
    }
    async Task<Bitmap> ReadDesktop(Item room,string[] lastHash=null){
        if(hd2Ok){
            string h=(lastHash!=null&&lastHash.Length>0&&!string.IsNullOrEmpty(lastHash[0]))?lastHash[0]:"00000000";
            try{
                byte[] raw=await ApiBytes("plan",Utf("hdframe2|"+h),room:room);
                if(raw.Length>=7&&raw[0]==(byte)'F'&&raw[1]==(byte)'3'&&raw[2]==(byte)'|'){
                    if(raw.Length==7&&raw[3]==(byte)'s'&&raw[4]==(byte)'a'&&raw[5]==(byte)'m'&&raw[6]==(byte)'e')return null;
                    if(raw.Length==10&&raw[3]==(byte)'s'&&raw[4]==(byte)'t'&&raw[5]==(byte)'o'&&raw[6]==(byte)'p')throw new IOException("白板端已结束预览。");
                    if(raw.Length>12&&raw[11]==(byte)'|'){
                        if(lastHash!=null&&lastHash.Length>0)lastHash[0]=Encoding.ASCII.GetString(raw,3,8);
                        using(var m=new MemoryStream(raw,12,raw.Length-12))using(var i=Image.FromStream(m))return new Bitmap(i);
                    }
                }
                hd2Ok=false;
            }catch(ApiException ex){
                if(ex.Code==400||ex.Code==404)hd2Ok=false;else throw;
            }
        }
        string r=await Api("plan",Utf("hdframe"),room:room);
        if(r=="F2|stopped")throw new IOException("白板端已结束预览。");
        if(!r.StartsWith("F2|/9j/")||r.Length>2097155)throw new IOException("请更新白板端和服务端后查看高清主屏幕。");
        using(var m=new MemoryStream(Convert.FromBase64String(r.Substring(3))))using(var i=Image.FromStream(m))return new Bitmap(i);
    }
    void BindDrag(PictureBox box,Func<bool> skip=null){
        Point last=Point.Empty;int dx=0,dy=0;bool moving=false,posting=false;Item room=null;double w=1,h=1;
        box.MouseDown+=(s,e)=>{if((skip!=null&&skip())||e.Button!=MouseButtons.Left||box.Image==null)return;room=rooms.SelectedItem as Item;
            double scale=Math.Min((double)box.Width/box.Image.Width,(double)box.Height/box.Image.Height);
            w=box.Image.Width*scale;h=box.Image.Height*scale;last=e.Location;dx=dy=0;moving=true;box.Capture=true;};
        var tick=new Timer{Interval=110};tick.Tick+=async(s,e)=>{if(posting||(dx==0&&dy==0))return;
            if(!box.Visible||room==null||rooms.SelectedItem!=room){dx=dy=0;return;}
            short x=(short)Math.Max(-10000,Math.Min(10000,dx*10000.0/w)),y=(short)Math.Max(-10000,Math.Min(10000,dy*10000.0/h));dx=dy=0;posting=true;
            try{await Send("scene",new byte[]{80,(byte)x,(byte)(x>>8),(byte)y,(byte)(y>>8)},room);}catch(Exception ex){status.Text=ex.Message;}finally{posting=false;}
        };
        box.MouseMove+=(s,e)=>{if(moving){dx+=e.X-last.X;dy+=e.Y-last.Y;last=e.Location;tick.Start();}};
        box.MouseUp+=(s,e)=>{moving=false;box.Capture=false;};
        box.MouseCaptureChanged+=(s,e)=>{if(!box.Capture)moving=false;};box.Disposed+=(s,e)=>tick.Dispose();
    }
    async Task UpdateTeacher(){
        if(localRoom||origin==null||origin.Scheme!="https"||key.Length==0)throw new IOException("请先登录学校服务器。");
        if(streaming||rtcActive||mic!=null)throw new IOException("请先结束录音或通话。");
        string target=Environment.GetEnvironmentVariable("CLASSBOARD_TEACHER_LAUNCHER");
        if(String.IsNullOrEmpty(target)||!File.Exists(target))throw new IOException("请从发行包中的教师端程序启动后更新。");
        string meta=await Post("/account/teacher-release",new ByteArrayContent(new byte[0]));
        var fields=meta.Split('|');int size;
        if(fields.Length!=2||!Regex.IsMatch(fields[0],"^[a-f0-9]{64}$")||!int.TryParse(fields[1],out size)||size<22||size>134217728)throw new IOException("服务器返回的教师端版本无效。");
        string id=Guid.NewGuid().ToString("N"),zipPath=target+"."+id+".zip",fresh=target+"."+id+".new",old=target+"."+id+".old";
        bool restored=false;
        try{
            using(var f=new FileStream(zipPath,FileMode.CreateNew,FileAccess.ReadWrite,FileShare.None)){
                for(int at=0;at<size;){
                    using(var req=new HttpRequestMessage(HttpMethod.Post,new Uri(origin,"/account/teacher-download"))){
                        req.Content=new ByteArrayContent(Utf(fields[0]));req.Headers.Add("X-Board-Key",key);req.Headers.Add("X-Board-Client","1");req.Headers.Add("X-Board-Revision",at.ToString());
                        using(var res=await http.SendAsync(req,HttpCompletionOption.ResponseHeadersRead)){
                            res.EnsureSuccessStatusCode();int want=Math.Min(1048576,size-at);
                            if(res.Content.Headers.ContentLength!=want)throw new IOException("下载内容长度不符，请重新检查更新。");
                            var b=await res.Content.ReadAsByteArrayAsync();if(b.Length!=want)throw new EndOfStreamException();
                            f.Write(b,0,b.Length);at+=b.Length;status.Text="正在下载教师端更新 "+(100L*at/size)+"%";
                        }
                    }
                }
                f.Position=0;using(var sha=SHA256.Create())if(BitConverter.ToString(sha.ComputeHash(f)).Replace("-","").ToLowerInvariant()!=fields[0])throw new IOException("下载内容未通过校验。");
                f.Position=0;using(var archive=new ZipArchive(f,ZipArchiveMode.Read,true)){
                    var entries=archive.Entries.Where(x=>x.FullName=="ClassBoardTeacher.exe").ToList();
                    if(entries.Count!=1||entries[0].Length<128||entries[0].Length>67108864)throw new IOException("未找到有效的教师端程序。");
                    using(var input=entries[0].Open())using(var output=new FileStream(fresh,FileMode.CreateNew)){
                        byte[] b=new byte[65536];int n;while((n=input.Read(b,0,b.Length))>0){if(output.Length+n>entries[0].Length)throw new IOException("文件大小无效。");output.Write(b,0,n);}
                        if(output.Length!=entries[0].Length)throw new EndOfStreamException();
                    }
                }
            }
            using(var sha=SHA256.Create())using(var a=File.OpenRead(fresh))using(var b=File.OpenRead(target)){
                if(sha.ComputeHash(a).SequenceEqual(sha.ComputeHash(b))){status.Text="已是当前教师端版本。";return;}
            }
            File.Replace(fresh,target,old);
            try{Process.Start(new ProcessStartInfo(target){UseShellExecute=false,WorkingDirectory=Path.GetDirectoryName(target)});}
            catch{File.Replace(old,target,null);restored=true;throw;}
            restored=true;Close();
        }finally{foreach(string f in new[]{zipPath,fresh,restored?old:""})if(File.Exists(f))try{File.Delete(f);}catch(IOException){}}
    }
}
