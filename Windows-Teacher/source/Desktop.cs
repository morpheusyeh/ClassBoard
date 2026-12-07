using System;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Security.Cryptography;
using System.IO.Compression;
using System.Diagnostics;
using System.Threading.Tasks;
using System.Windows.Forms;
using System.Text.RegularExpressions;

sealed partial class Teacher {
    void AddBoardHomePage(){
        var tab=new TabPage("看白板画面"){BackColor=IosBg,Padding=new Padding(16,12,16,12)};
        tabs.TabPages.Add(tab);
        var image=new PictureBox{Dock=DockStyle.Fill,SizeMode=PictureBoxSizeMode.Zoom,BackColor=Color.Black};
        var bar=new FlowLayoutPanel{Dock=DockStyle.Top,AutoSize=true,WrapContents=true,BackColor=IosCard,Padding=new Padding(12,8,12,8),Margin=Padding.Empty};
        bar.Paint+=(s,e)=>{using(var pen=new Pen(IosLine))e.Graphics.DrawRectangle(pen,0,0,bar.Width-1,bar.Height-1);};
        var live=new Button{Text="开始查看实时画面",AutoSize=true};StylePrimary(live);bar.Controls.Add(live);
        var pop=ActionButton(bar,"独立大窗 / 全屏",LessonView);StyleTint(pop);
        ActionButton(bar,"适应画面",()=>Scene("="));
        var hideBtn=ActionButton(bar,"退出白板展示",async()=>{await Api("hide");status.Text="白板已确认退出展示。";});StyleDanger(hideBtn);
        var hint=new Label{Dock=DockStyle.Bottom,Height=30,ForeColor=IosMuted,BackColor=IosBg,TextAlign=ContentAlignment.MiddleLeft,Text="点击「开始查看实时画面」预览白板主屏幕；按住画面拖动可移动白板图片，缩放窗口可自适应放大。"};
        var stageHost=new Panel{Dock=DockStyle.Fill,Padding=new Padding(0,10,0,4),BackColor=IosBg};
        stageHost.Controls.Add(image);
        tab.Controls.Add(stageHost);tab.Controls.Add(bar);tab.Controls.Add(hint);
        var timer=new Timer{Interval=650};bool fetching=false;int generation=0;bool active=false;
        Action close=()=>{generation++;active=false;timer.Stop();var old=image.Image;image.Image=null;if(old!=null)old.Dispose();live.Text="开始查看实时画面";StylePrimary(live);};
        Action open=()=>{
            if(rooms.SelectedItem==null||key.Length==0){status.Text="请先登录并选择教室。";return;}
            active=true;live.Text="停止实时预览";StyleDanger(live);hint.Text="正在连接白板画面…";timer.Start();
        };
        live.Click+=(s,e)=>{if(active)close();else open();};
        rooms.SelectedIndexChanged+=(s,e)=>close();
        tabs.SelectedIndexChanged+=(s,e)=>{if(active&&tabs.SelectedTab!=null&&tabs.SelectedTab.Text!="看白板画面")close();};
        timer.Tick+=async(s,e)=>{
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
                    bitmap=await ReadDesktop(Selected(rooms));
                }
                if(seq!=generation||!active){bitmap.Dispose();return;}
                var old=image.Image;image.Image=bitmap;if(old!=null)old.Dispose();
                hint.Text=localRoom?"课堂展示实时画面（局域网模式）":"Windows 主屏幕实时画面 · 按住画面拖动可移动白板图片";
            }catch(Exception ex){
                if(seq==generation){close();hint.Text=ex.GetBaseException().Message;status.Text=ex.GetBaseException().Message;}
            }finally{fetching=false;}
        };
        BindDrag(image);
        FormClosed+=(s,e)=>{close();timer.Dispose();};
    }
    void AddDesktop(Control page,bool drag){
        var card=Card(page,"白板实时画面");
        var topRow=Row();card.Controls.Add(topRow);
        var live=new Button{Text="展开实时预览",AutoSize=true};StyleTint(live);topRow.Controls.Add(live);
        var pop=ActionButton(topRow,"独立大窗 / 全屏",LessonView);
        var image=new PictureBox{Width=820,Height=460,SizeMode=PictureBoxSizeMode.Zoom,BackColor=Color.Black,Visible=false,Margin=new Padding(0,8,0,0)};
        card.Controls.Add(image);
        var timer=new Timer{Interval=700};bool fetching=false;int generation=0;
        Action close=()=>{generation++;timer.Stop();image.Visible=false;var old=image.Image;image.Image=null;if(old!=null)old.Dispose();live.Text="展开实时预览";};
        live.Click+=(s,e)=>{if(image.Visible){close();return;}if(localRoom){status.Text="请用学校服务器账号查看主屏幕。";return;}image.Visible=true;live.Text="收起实时预览";timer.Start();};
        image.VisibleChanged+=(s,e)=>{if(!image.Visible&&timer.Enabled)close();};rooms.SelectedIndexChanged+=(s,e)=>close();
        timer.Tick+=async(s,e)=>{if(fetching||!image.Visible||rooms.SelectedItem==null)return;fetching=true;int seq=generation;
            try{var bitmap=await ReadDesktop(Selected(rooms));if(seq!=generation||!image.Visible){bitmap.Dispose();return;}var old=image.Image;image.Image=bitmap;if(old!=null)old.Dispose();}
            catch(Exception ex){if(seq==generation){close();status.Text=ex.GetBaseException().Message;}}finally{fetching=false;}
        };
        if(drag)BindDrag(image);
        FormClosed+=(s,e)=>{close();timer.Dispose();};
    }
    async Task<Bitmap> ReadDesktop(Item room){
        string r=await Api("plan",Utf("hdframe"),room:room);
        if(r=="F2|stopped")throw new IOException("白板端已结束预览。");
        if(!r.StartsWith("F2|/9j/")||r.Length>2097155)throw new IOException("请更新白板端和服务端后查看高清主屏幕。");
        using(var m=new MemoryStream(Convert.FromBase64String(r.Substring(3))))using(var i=Image.FromStream(m))return new Bitmap(i);
    }
    void BindDrag(PictureBox box){
        Point last=Point.Empty;int dx=0,dy=0;bool moving=false,posting=false;Item room=null;double w=1,h=1;
        box.MouseDown+=(s,e)=>{if(e.Button!=MouseButtons.Left||box.Image==null)return;room=rooms.SelectedItem as Item;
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
        if(streaming||mic!=null)throw new IOException("请先结束录音或通话。");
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
