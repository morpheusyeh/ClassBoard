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
    void AddDesktop(Control page,bool drag){
        var live=new Button{Text="显示白板实时画面",AutoSize=true};page.Controls.Add(live);
        var image=new PictureBox{Width=560,Height=315,SizeMode=PictureBoxSizeMode.Zoom,BackColor=Color.Black,Visible=false};page.Controls.Add(image);
        var timer=new Timer{Interval=700};bool fetching=false;int generation=0;
        Action close=()=>{generation++;timer.Stop();image.Visible=false;var old=image.Image;image.Image=null;if(old!=null)old.Dispose();live.Text="显示白板实时画面";};
        live.Click+=(s,e)=>{if(image.Visible){close();return;}if(localRoom){status.Text="请用学校服务器账号查看主屏幕。";return;}image.Visible=true;live.Text="收起实时画面";timer.Start();};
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
