using System;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Imaging;
using System.Windows.Forms;
using System.Reflection;
using System.Media;
using NAudio.Wave;

static class Program {
    [STAThread] static void Main() {
        AppDomain.CurrentDomain.AssemblyResolve += (s,e) => {
            string name=new AssemblyName(e.Name).Name;
            if(!new[]{"NAudio","AForge","AForge.Video","AForge.Video.DirectShow","zxing"}.Contains(name))return null;
            using(var src=Assembly.GetExecutingAssembly().GetManifestResourceStream(name+".dll"))
            using(var dst=new MemoryStream()){src.CopyTo(dst);return Assembly.Load(dst.ToArray());}
        };
        Launch();
    }
    [System.Runtime.CompilerServices.MethodImpl(System.Runtime.CompilerServices.MethodImplOptions.NoInlining)]
    static void Launch() {
        ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
        Application.EnableVisualStyles(); Application.SetCompatibleTextRenderingDefault(false);
        Application.Run(new Teacher());
    }
}

sealed partial class Teacher : Form {
    readonly HttpClient http = new HttpClient(new HttpClientHandler { AllowAutoRedirect=false, UseCookies=false }) { Timeout=TimeSpan.FromSeconds(35) };
    readonly TextBox host=new TextBox(), user=new TextBox(), password=new TextBox {UseSystemPasswordChar=true};
    readonly FlowLayoutPanel login=Column(), top=Row();
    readonly TabControl tabs=new TabControl {Dock=DockStyle.Fill};
    readonly Label status=new Label {Dock=DockStyle.Bottom,Height=55,Padding=new Padding(12,8,8,4)};
    readonly Label feedbackLine=new Label {AutoSize=true, MaximumSize=new Size(620,0), Padding=new Padding(10), BackColor=Color.FromArgb(235,244,242),Text="等待教室反馈"};
    readonly ComboBox rooms=Choice(), face=Choice(), speed=Choice(), voices=Choice();
    readonly TextBox message=new TextBox {Multiline=true, AcceptsReturn=true, WordWrap=true, Width=610, Height=110, MaxLength=600, ScrollBars=ScrollBars.Vertical};
    readonly NumericUpDown count=Number(0,10,0),size=Number(0,192,0),volume=Number(0,100,100),repeat=Number(1,10,1);
    readonly PictureBox preview=new PictureBox {Width=580,Height=175,SizeMode=PictureBoxSizeMode.Zoom};
    readonly ListBox history=new ListBox {Width=640,Height=130,HorizontalScrollbar=true};
    readonly DateTimePicker due=new DateTimePicker {Format=DateTimePickerFormat.Custom,CustomFormat="yyyy-MM-dd HH:mm",Width=190,Value=DateTime.Now.AddMinutes(3)};
    readonly ListBox tasks=new ListBox {Width=640,Height=110};
    readonly ComboBox taskKind=Choice();
    readonly CheckBox closeImage=new CheckBox {Text="讲解结束时退出图片",AutoSize=true};
    readonly Button color=new Button{Text="选择文字颜色",AutoSize=true};
    readonly Button record=new Button {Text="开始录音",AutoSize=true}, end=new Button {Text="结束录音",AutoSize=true,Enabled=false};
    readonly System.Windows.Forms.Timer recordLimit=new System.Windows.Forms.Timer{Interval=119000};
    readonly Label fileLabel=new Label{AutoSize=true,Text="尚未选择音频"};
    readonly string saved=Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),"ClassBoardTeacherServer.txt");
    readonly string[] fontNames={"微软雅黑","宋体","楷体","黑体","Arial"},speedNames={"很慢","较慢","标准","较快","很快"};
    Uri origin; string key="", version=""; bool busy;
    Color ink=Color.White; byte[] photo,audio; WaveInEvent mic; MemoryStream captured;
    SoundPlayer player; MemoryStream playback;
    sealed class Item { public string Id,Name; public long Due; public override string ToString(){return Name;} }
    public Teacher() {
        Text="课堂白板 · Windows 教师工作台 3.3.0"; Font=new Font("Microsoft YaHei UI",10); MinimumSize=new Size(760,530); Size=new Size(1080,760); StartPosition=FormStartPosition.CenterScreen;
        login.Dock=DockStyle.Fill; login.Padding=new Padding(25); host.Width=330;user.Width=password.Width=240;
        try { if(File.Exists(saved))host.Text=File.ReadAllText(saved); }catch(IOException){}
        Add(login,"学校 HTTPS 地址（含端口）",host);Add(login,"教师账号",user);Add(login,"密码",password);
        ActionButton(login,"登录并读取教室",Login);
        top.BackColor=Color.FromArgb(237,245,244);top.Height=52;top.Dock=DockStyle.Top;rooms.Width=230;Add(top,"当前教室",rooms);
        ActionButton(top,"白板状态",async()=>{status.Text=State(await Api("status"));});
        ActionButton(top,"退出账号",()=>{ForgetSession();localRoom=false;online.Text="";checkedIds.Clear();StopPreview();key="";rooms.Items.Clear();message.Clear();audio=photo=null;ResetImage();fileLabel.Text="尚未选择音频"; targets.Items.Clear();groups.Items.Clear();templates.Items.Clear();ShowLogin(true);return Task.CompletedTask;});
        rooms.SelectedIndexChanged+=(s,e)=>{online.Text="";feedbackLine.Text="等待教室反馈";version="";tasks.Items.Clear();voices.Items.Clear();history.Items.Clear();status.Text="";};
        var account=Page("账号与连接");account.Controls.Add(login);login.Dock=DockStyle.None;login.AutoSize=true;
        var text=Page("文字通知");Add(text,"通知内容",message);
        var length=new Label{AutoSize=true,ForeColor=Color.DimGray};text.Controls.Add(length);
        Action updateLength=()=>length.Text=message.Text.Length+" / 600    ·    "+(message.Text.Count(ch=>ch=='\n')+1)+" / 16 行";
        message.TextChanged+=(sender,e)=>updateLength();updateLength();
        var duration=Choice();duration.Items.AddRange(new object[]{"手动结束","10 秒","30 秒","1 分钟","3 分钟"});duration.SelectedIndex=0;
        var ask=new CheckBox{Text="请学生在白板上回应",AutoSize=true};
        var speak=new CheckBox{Text="同时朗读",AutoSize=true};var quick=Row();text.Controls.Add(quick);
        Add(quick,"展示时长",duration);quick.Controls.Add(speak);quick.Controls.Add(ask);
        var choices=Row();var first=new TextBox{Text="已收到",MaxLength=16};var second=new TextBox{Text="需要讲解",MaxLength=16};
        Add(choices,"选项一",first);Add(choices,"选项二",second);text.Controls.Add(choices);choices.Visible=false;ask.CheckedChanged+=(sender,e)=>choices.Visible=ask.Checked;
        var send=ActionButton(text,"发送到当前班级",()=>{string a=first.Text.Trim(),b=second.Text.Trim();
            if(ask.Checked&&(a.Length==0||b.Length==0||a==b||a.Any(char.IsControl)||b.Any(char.IsControl)))throw new Exception("请填写两个不同的单行选项，每项最多 16 字。");
            return Scene("Q"+duration.SelectedIndex+(ask.Checked?"2":"0")+(speak.Checked?"1":"0")+(ask.Checked?a+"\n"+b+"\n":"")+TextValue());});
        send.BackColor=Color.FromArgb(18,102,91);send.ForeColor=Color.White;
        message.KeyDown+=(sender,e)=>{if(e.Control&&e.KeyCode==Keys.Enter){e.SuppressKeyPress=true;send.PerformClick();}};
        send.Text="发送到当前班级   Ctrl+Enter";
        var advanced=new Button{Text="更多播报方式",AutoSize=true};text.Controls.Add(advanced);
        var actions=Row();actions.Visible=false;text.Controls.Add(actions);Add(actions,"朗读次数",count);
        advanced.Click+=(s,e)=>actions.Visible=!actions.Visible;
        ActionButton(actions,"显示并朗读",()=>Send(count.Value==0?"read":"readn",Utf((count.Value==0?"":(count.Value-1).ToString())+TextValue())));
        ActionButton(actions,"仅显示",()=>Send("text",Utf(TextValue())));
        ActionButton(actions,"插播并恢复",()=>Send("scene",Utf("I"+TextValue())));
        ActionButton(text,"保留画面并朗读",()=>Scene("T0"+TextValue()));
        Add(text,"学生回应",feedbackLine);
        var views=Row();text.Controls.Add(views);
        ActionButton(views,"刷新回应",async()=>{EnsureRoom();await ReadFeedback(Selected(rooms));});
        ActionButton(views,"看白板 · 横屏",LessonView);AddDesktop(text,false);
        var pic=Page("图片");ActionButton(pic,"用教师电脑摄像头拍照",()=>Camera(false));pic.Controls.Add(preview);var imageRow=Row();pic.Controls.Add(imageRow);
        ActionButton(imageRow,"选择图片",ChoosePhoto);ActionButton(imageRow,"发送图片",()=>Send("photo",Require(photo,"请先选图")));
        ActionButton(imageRow,"放大",()=>Scene("+"));ActionButton(imageRow,"缩小",()=>Scene("-"));ActionButton(imageRow,"适应",()=>Scene("="));ActionButton(pic,"退出图片，保留声音",()=>Scene("D"));
        AddDesktop(pic,true);LessonPictures(pic);ActionButton(pic,"查看白板课堂展示",LessonView);
        var voice=Page("语音");voice.Controls.Add(fileLabel); var tools=Row();voice.Controls.Add(tools);tools.Controls.Add(record);tools.Controls.Add(end);
        record.Click+=(s,e)=>{try{StartRecord();}catch(Exception ex){status.Text=ex.Message;CleanupMic();}};
        end.Click+=(s,e)=>StopRecord();recordLimit.Tick+=(s,e)=>StopRecord();
        ActionButton(tools,"选择音频文件",ChooseAudio);
        ActionButton(voice,"本机试听 / 停止",()=>{if(player!=null)StopPreview();else{playback=new MemoryStream(Require(audio,"请先录音或选文件"));player=new SoundPlayer(playback);player.Play();}return Task.CompletedTask;});
        ActionButton(voice,"保存 WAV",SaveAudio);voice.Controls.Add(closeImage);
        ActionButton(voice,"发送语音",()=>Send("audio",Require(audio,"请先录音或选文件")));
        ActionButton(voice,"配图播放",()=>Send("scene",Utf(closeImage.Checked?"V1":"V0").Concat(Require(audio,"请先录音或选文件")).ToArray()));
        ActionButton(voice,"只停止声音",()=>Scene("S"));
        AddDesktop(voice,false);var plan=Page("定时任务");taskKind.Items.AddRange(new object[]{"朗读文字","展示文字","所选图片","所选语音"});taskKind.SelectedIndex=0;
        Add(plan,"任务内容（取自文字、图片或语音页）",taskKind);Add(plan,"开始时间",due);ActionButton(plan,"保存任务",AddTask);plan.Controls.Add(tasks);
        var queue=Row();plan.Controls.Add(queue);ActionButton(queue,"刷新队列",RefreshPlan);
        ActionButton(queue,"上移",()=>ChangeTask("up"));ActionButton(queue,"下移",()=>ChangeTask("down"));ActionButton(queue,"取消所选任务",()=>ChangeTask("drop"));
        var settings=Page("播放设置");ActionButton(settings,"检查教师端更新",UpdateTeacher); ActionButton(settings,"读取当前教室设置",RefreshPlan);
        face.Items.AddRange(fontNames);speed.Items.AddRange(speedNames);face.SelectedIndex=0;speed.SelectedIndex=2;
        var row=Row();settings.Controls.Add(row);Add(row,"字号（0 自动）",size);Add(row,"音量 %",volume);Add(row,"次数",repeat);
        Add(settings,"字体",face);Add(settings,"语速",speed);settings.Controls.Add(color);
        color.Click+=(s,e)=>{using(var d=new ColorDialog{Color=ink})if(d.ShowDialog(this)==DialogResult.OK){ink=d.Color;color.BackColor=ink;}};
        ActionButton(settings,"保存设置",SavePrefs);Add(settings,"白板音色",voices);var vs=Row();settings.Controls.Add(vs);
        ActionButton(vs,"读取音色",()=>VoiceList("voices"));ActionButton(vs,"应用音色",()=>VoiceList("voice|"+Selected(voices).Id));
        var logs=Page("播放回执");ActionButton(logs,"读取最近播放记录",Receipts);logs.Controls.Add(history);
        AddWorkspacePages(plan,login);InitConnections(login);
        var bottom=Row();bottom.Dock=DockStyle.Bottom;bottom.Height=43;ActionButton(bottom,"停止播放并退出展示",async()=>{await Api("hide");status.Text="白板已确认退出展示。";});
        var layout=new TableLayoutPanel{Dock=DockStyle.Fill,ColumnCount=2,RowCount=4};
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute,145));layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,100));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));layout.RowStyles.Add(new RowStyle(SizeType.Percent,100));layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.Controls.Add(top,0,0);layout.SetColumnSpan(top,2);layout.Controls.Add(nav,0,1);layout.Controls.Add(tabs,1,1);
        tabs.Appearance=TabAppearance.FlatButtons;tabs.SizeMode=TabSizeMode.Fixed;tabs.ItemSize=new Size(1,1);
        layout.Controls.Add(bottom,1,2);layout.Controls.Add(status,0,3);layout.SetColumnSpan(status,2);Controls.Add(layout);stopPanel=bottom;
        foreach(TabPage page in tabs.TabPages)nav.Items.Add(page.Text);
        nav.SelectedIndexChanged+=(s,e)=>{if(nav.SelectedIndex>=0)tabs.SelectedIndex=nav.SelectedIndex;};
        tabs.SelectedIndexChanged+=(s,e)=>{nav.SelectedIndex=tabs.SelectedIndex;};
        Resize+=(s,e)=>{if(WindowState==FormWindowState.Minimized)CancelStream();};
        FormClosing+=(s,e)=>{if(streaming){e.Cancel=true;closeAfterCall=true;CancelStream();}};
        Shown+=async(s,e)=>{await ResumeLogin();};
        ShowLogin(true);
    }
    static FlowLayoutPanel Column(){return new FlowLayoutPanel{FlowDirection=FlowDirection.TopDown,WrapContents=false,AutoScroll=true,Padding=new Padding(10)};}
    static FlowLayoutPanel Row(){return new FlowLayoutPanel{AutoSize=true,WrapContents=false,Padding=new Padding(3)};}
    static NumericUpDown Number(int low,int high,int value){return new NumericUpDown{Minimum=low,Maximum=high,Value=value,Width=65};}
    static ComboBox Choice(){return new ComboBox{DropDownStyle=ComboBoxStyle.DropDownList,Width=160};}
    static void Add(Control p,string label,Control c){p.Controls.Add(new Label{Text=label,AutoSize=true,Margin=new Padding(3,8,3,3)});p.Controls.Add(c);}
    FlowLayoutPanel Page(string label){var t=new TabPage(label);tabs.TabPages.Add(t);var p=Column();p.Dock=DockStyle.Fill;p.BackColor=Color.White;p.Padding=new Padding(16,12,10,12);
        p.Controls.Add(new Label{AutoSize=true,Text=label,Font=new Font(Font.FontFamily,15,FontStyle.Bold),ForeColor=Color.FromArgb(22,73,68),Margin=new Padding(2,0,0,8)});
        t.Controls.Add(p);return p;}
    void ShowLogin(bool v){
        top.Visible=stopPanel.Visible=!v;nav.SelectedIndex=v?0:1;
        status.Text=v?"可从左侧查看全部功能；发送前请先登录。":"请选择教室。";
        if(!v){RefreshTargets();LoadShelves();}
    }
    Button ActionButton(Control parent,string name,Func<Task> action){
        var b=new Button{Text=name,AutoSize=true,Padding=new Padding(8,4,8,4),FlatStyle=FlatStyle.Flat,BackColor=Color.White,ForeColor=Color.FromArgb(29,59,64),UseVisualStyleBackColor=false};b.FlatAppearance.BorderColor=Color.FromArgb(188,205,202);parent.Controls.Add(b);
        b.Click+=async(s,e)=>{if(busy||mic!=null||streaming){status.Text="请先结束录音或等待当前操作完成。";return;}
            busy=true;rooms.Enabled=false;status.Text="处理中…";
            try {await action();if(status.Text=="处理中…")status.Text="操作完成。";}catch(Exception ex){status.Text=ex.GetBaseException().Message;}
            finally {rooms.Enabled=true;busy=false;}
        };return b;
    }
    static byte[] Utf(string s){return Encoding.UTF8.GetBytes(s);}
    static byte[] Require(byte[] data,string msg){if(data==null)throw new Exception(msg);return data;}
    static Item Selected(ComboBox c){return c.SelectedItem as Item ?? throw new Exception("请先读取并选择项目。");}
    string TextValue(){string s=message.Text.Trim();if(s.Length==0||s.Length>600||s.Split('\n').Length>16)throw new Exception("请输入 1 至 600 个字符，最多 16 行。");return s;}
    async Task<string> Post(string path,HttpContent data,string rev=null){
        using(var req=new HttpRequestMessage(HttpMethod.Post,new Uri(origin,path))){req.Content=data;req.Headers.Add("X-Board-Client","1");
            if(key.Length>0)req.Headers.Add("X-Board-Key",key);if(rev!=null)req.Headers.Add("X-Board-Revision",rev);
            using(var r=await http.SendAsync(req)){var body=await r.Content.ReadAsStringAsync();if(r.StatusCode!=HttpStatusCode.OK)
                throw new Exception(body=="offline"?"白板离线":body=="quiet"?"教室处于免打扰时段":body=="unconfirmed"?"未收到白板确认，请查询状态":body=="plan-changed"?"任务或设置已变化，请刷新":r.StatusCode==HttpStatusCode.Forbidden?"登录失败、登录已过期或教室未授权":"白板操作失败（"+(int)r.StatusCode+"）。");return body;}
        }
    }
    async Task Login(){
        string address=host.Text.Trim();if(!address.Contains("://"))address="https://"+address;
        Uri u;if(!Uri.TryCreate(address,UriKind.Absolute,out u)||u.Scheme!="https"||u.UserInfo!=""||u.Query!=""||u.Fragment!=""||u.AbsolutePath!="/")throw new Exception("请填写 HTTPS 服务器地址和端口。");
        if(key.Length!=0)throw new Exception("更换账号前请先退出。");origin=u;localRoom=false;loginOwner=user.Text.Trim();key="";string token=await Post("/account/login",new FormUrlEncodedContent(new Dictionary<string,string>{{"user",user.Text.Trim()},{"password",password.Text}}));
        if(!Regex.IsMatch(token,"^[a-f0-9]{32}$"))throw new Exception("登录响应无效。");
        key=token;password.Clear();
        try{await ReadRooms();StoreSession();ShowLogin(false);}catch{key="";throw;}
    }
    async Task ReadRooms(){
        if(key.Length==0)throw new Exception("请先登录学校服务器。");if(localRoom){status.Text=State(await Api("status"));return;}
        string list=await Post("/account/rooms",new ByteArrayContent(new byte[0]));
        var before=rooms.SelectedItem as Item;
        var entries=list.Split('\n').Select(row=>row.TrimEnd('\r').Split('\t')).Where(f=>f.Length==2&&Regex.IsMatch(f[0],"^[a-z0-9][a-z0-9-]{0,30}$")).ToList();
        var visible=entries.Where(f=>!File.Exists(Entry(f[0],".hidden"))||f[0]==requestedRoom).ToList();
        if(visible.Count==0)visible=entries;rooms.Items.Clear();foreach(var f in visible)rooms.Items.Add(new Item{Id=f[0],Name=f[1]});
        ApplyAliases();RefreshTargets();
        if(rooms.Items.Count==0)throw new Exception("此账号尚无授权教室。");
        rooms.SelectedItem=rooms.Items.Cast<Item>().FirstOrDefault(x=>x.Id==requestedRoom)??rooms.Items.Cast<Item>().FirstOrDefault(x=>before!=null&&x.Id==before.Id)??rooms.Items[0];requestedRoom="";
        try{File.WriteAllText(saved,origin.AbsoluteUri);}catch(IOException){}
    }
    Task<string> Api(string action,byte[] body=null,string rev=null,Item room=null){EnsureRoom();if(localRoom)return Post("/api/"+action,new ByteArrayContent(body??new byte[0]),rev);return Post("/b/"+(room??Selected(rooms)).Id+"/api/"+action,new ByteArrayContent(body??new byte[0]),rev);}
    async Task Send(string action,byte[] body,Item room=null){EnsureRoom();
        if(!localRoom && ttl.SelectedIndex>0 && new[]{"read","readn","text","photo","audio"}.Contains(action)){
            await Post("/b/"+(room??Selected(rooms)).Id+"/later/"+action,new ByteArrayContent(body),expirySeconds[ttl.SelectedIndex].ToString());status.Text="已加入有效期队列。";return;
        }
        var fields=(await Api("status",room:room)).Split('|');if(fields.Length!=2||fields[0]=="offline")throw new Exception("白板离线或状态无效。");await Api(action,body,fields[1],room);status.Text="白板已确认接收。";}
    Task Scene(string code){return Send("scene",Utf(code));}
    static string State(string raw){var k=raw.Split('|')[0];return k=="offline"?"白板离线":k=="idle"?"白板在线，当前待机":k=="read"?"白板正在朗读":k=="photo"?"正在展示图片":k=="audio"?"正在播放录音":"白板状态："+k;}
    void ResetImage(){var old=preview.Image;preview.Image=null;if(old!=null)old.Dispose();}
    void LessonPictures(Control page){
        var images=new List<byte[]>();var list=new CheckedListBox{Width=350,Height=100,CheckOnClick=true};page.Controls.Add(list);
        ActionButton(page,"把当前图片加入展示组",()=>{
            if(images.Count==9)throw new Exception("每组最多 9 张。");
            images.Add(Require(photo,"请先选图"));list.Items.Add("图片 "+images.Count,true);return Task.CompletedTask;
        });
        ActionButton(page,"逐张发送，白板可点编号选图",async()=>{var set=list.CheckedIndices.Cast<int>().Select(i=>images[i]).ToArray();if(set.Length==0)throw new IOException("请先勾选图片。");foreach(var img in set)await Send("photo",img);});
        ActionButton(page,"拼图展示",async()=>{
            var selected=list.CheckedIndices.Cast<int>().Select(i=>images[i]).ToArray();
            if(selected.Length==0){await Send("hide",new byte[0]);return;}
            int cols=(int)Math.Ceiling(Math.Sqrt(selected.Length)),rows=(selected.Length+cols-1)/cols;
            float w=1920f/cols,h=1080f/rows;
            using(var bmp=new Bitmap(1920,1080))using(var g=Graphics.FromImage(bmp))using(var output=new MemoryStream()){
                g.Clear(Color.Black);g.InterpolationMode=System.Drawing.Drawing2D.InterpolationMode.HighQualityBicubic;
                for(int i=0;i<selected.Length;i++)using(var bytes=new MemoryStream(selected[i]))using(var img=Image.FromStream(bytes)){
                    float scale=Math.Min((w-8)/img.Width,(h-8)/img.Height),dw=img.Width*scale,dh=img.Height*scale;
                    g.DrawImage(img,(i%cols)*w+(w-dw)/2,(i/cols)*h+(h-dh)/2,dw,dh);
                }
                bmp.Save(output,ImageFormat.Jpeg);await Send("photo",output.ToArray());
            }
        });
        ActionButton(page,"清空本机图片组",()=>{images.Clear();list.Items.Clear();return Task.CompletedTask;});
    }
    Task LessonView(){
        EnsureRoom();var room=Selected(rooms);
        using(var form=new Form{Text=room.Name+" · 白板主屏幕",ClientSize=new Size(1080,608),StartPosition=FormStartPosition.CenterParent})
        using(var frame=new PictureBox{Dock=DockStyle.Fill,SizeMode=PictureBoxSizeMode.Zoom})
        using(var label=new Label{Dock=DockStyle.Bottom,Height=32,Text="正在读取…"}){
            bool open=true;form.FormClosed+=(s,e)=>open=false;form.Controls.Add(frame);form.Controls.Add(label);
            BindDrag(frame);form.Shown+=async(s,e)=>{
                while(open){
                    int delay=650;
                    try{
                        Bitmap bmp;
                        if(localRoom){
                            var lesson=await Api("plan",Utf("display"),room:room);
                            if(!open)return;
                            if(lesson=="F1|idle"){var last=frame.Image;frame.Image=null;if(last!=null)last.Dispose();label.Text="当前没有课堂展示";await Task.Delay(800);continue;}
                            if(!lesson.StartsWith("F1|/9j/"))throw new IOException("未收到课堂展示图像。");
                            using(var mem=new MemoryStream(Convert.FromBase64String(lesson.Substring(3))))using(var src=Image.FromStream(mem))bmp=new Bitmap(src);
                        }else bmp=await ReadDesktop(room);
                        if(!open){bmp.Dispose();return;}
                        var old=frame.Image;frame.Image=bmp;if(old!=null)old.Dispose();label.Text=localRoom?"当前课堂展示":"Windows 主屏幕";
                    }catch(Exception ex){if(ex.Message=="白板端已结束预览。"){if(open)form.Close();return;}if(open){var old=frame.Image;frame.Image=null;if(old!=null)old.Dispose();label.Text=ex.GetBaseException().Message+" · 3 秒后重试";delay=3000;}}
                    if(open)await Task.Delay(delay);
                }
            };
            form.ShowDialog(this);if(frame.Image!=null)frame.Image.Dispose();
        }
        return Task.CompletedTask;
    }
    Task ChoosePhoto(){using(var dlg=new OpenFileDialog{Filter="图片|*.jpg;*.jpeg;*.png;*.bmp;*.gif"})if(dlg.ShowDialog(this)==DialogResult.OK){
        using(var img=Image.FromFile(dlg.FileName)){double ratio=Math.Min(1,3840.0/Math.Max(img.Width,img.Height));using(var bmp=new Bitmap(Math.Max(1,(int)(img.Width*ratio)),Math.Max(1,(int)(img.Height*ratio))))
        using(var g=Graphics.FromImage(bmp))using(var output=new MemoryStream()){g.Clear(Color.White);g.DrawImage(img,0,0,bmp.Width,bmp.Height);var codec=ImageCodecInfo.GetImageEncoders().First(k=>k.FormatID==ImageFormat.Jpeg.Guid);using(var quality=new EncoderParameters(1)){quality.Param[0]=new EncoderParameter(System.Drawing.Imaging.Encoder.Quality,92L);bmp.Save(output,codec,quality);}if(output.Length>6*1024*1024)throw new Exception("图片过大。");photo=output.ToArray();ResetImage();preview.Image=new Bitmap(bmp);}}}return Task.CompletedTask;}
    static byte[] Wave(byte[] pcm){
        if(pcm.Length<2||pcm.Length>5760000)throw new Exception("语音须在两分钟以内。");
        using(var m=new MemoryStream())using(var w=new BinaryWriter(m)){w.Write(Utf("RIFF"));w.Write(36+pcm.Length);w.Write(Utf("WAVEfmt "));w.Write(16);w.Write((short)1);w.Write((short)1);w.Write(24000);w.Write(48000);w.Write((short)2);w.Write((short)16);w.Write(Utf("data"));w.Write(pcm.Length);w.Write(pcm);return m.ToArray();}
    }
    Task ChooseAudio(){using(var dlg=new OpenFileDialog{Filter="音频|*.wav;*.mp3;*.m4a;*.aac;*.wma"})if(dlg.ShowDialog(this)==DialogResult.OK){
        using(var src=new MediaFoundationReader(dlg.FileName))using(var conv=new MediaFoundationResampler(src,new WaveFormat(24000,16,1)))using(var m=new MemoryStream()){
            var buf=new byte[8192];int n;while((n=conv.Read(buf,0,buf.Length))>0){if(m.Length+n>5760000)throw new Exception("音频超过两分钟。");m.Write(buf,0,n);}audio=Wave(m.ToArray());StopPreview();fileLabel.Text=Path.GetFileName(dlg.FileName);}}return Task.CompletedTask;}
    void StartRecord(){
        if(busy||mic!=null||streaming)return;StopPreview();captured=new MemoryStream();mic=new WaveInEvent{WaveFormat=new WaveFormat(24000,16,1)};
        mic.DataAvailable+=(s,e)=>{lock(captured){int n=(int)Math.Min(e.BytesRecorded,5760000-captured.Length);captured.Write(e.Buffer,0,n);}};
        mic.RecordingStopped+=(s,e)=>{if(IsDisposed||Disposing)return;BeginInvoke((Action)(()=>{try{if(e.Exception!=null)throw e.Exception;audio=Wave(captured.ToArray());fileLabel.Text="本次录音";status.Text="录音已准备，可试听、保存或发送。";}catch(Exception ex){status.Text=ex.Message;}finally{CleanupMic();}}));};
        mic.StartRecording();record.Enabled=false;end.Enabled=true;recordLimit.Start();status.Text="录音中…";
    }
    void StopRecord(){recordLimit.Stop();end.Enabled=false;if(mic!=null)mic.StopRecording();}
    void CleanupMic(){recordLimit.Stop();if(mic!=null){mic.Dispose();mic=null;}if(captured!=null){captured.Dispose();captured=null;}record.Enabled=true;end.Enabled=false;}
    void StopPreview(){if(player!=null){player.Stop();player.Dispose();player=null;}if(playback!=null){playback.Dispose();playback=null;}}
    Task SaveAudio(){var bytes=Require(audio,"请先录音或选择文件");using(var dlg=new SaveFileDialog{Filter="WAV 语音|*.wav",FileName="课堂语音.wav"})if(dlg.ShowDialog(this)==DialogResult.OK)File.WriteAllBytes(dlg.FileName,bytes);return Task.CompletedTask;}
    Task<string> Plan(string cmd){return Api("plan",Utf(cmd));}
    async Task RefreshPlan(){
        var lines=(await Plan("list4")).TrimEnd().Split('\n');var h=lines[0].Split('|');if(h.Length!=11||h[0]!="B1")throw new Exception("请更新白板接收端。");
        version=h[1];size.Value=int.Parse(h[2]);volume.Value=int.Parse(h[3]);face.SelectedIndex=int.Parse(h[7]);ink=Color.FromArgb(unchecked((int)0xff000000)|int.Parse(h[8]));color.BackColor=ink;repeat.Value=int.Parse(h[9]);speed.SelectedIndex=int.Parse(h[10]);
        tasks.Items.Clear();foreach(var line in lines.Skip(1)){var t=line.Split('|');if(t.Length>=5)tasks.Items.Add(new Item{Id=t[0],Due=long.Parse(t[1]),Name=DateTimeOffset.FromUnixTimeSeconds(long.Parse(t[1])).LocalDateTime+"  "+t[4]});}
    }
    async Task SavePrefs(){if(version=="")throw new Exception("请先读取当前教室设置。");if(size.Value!=0&&size.Value<24)throw new Exception("字号请选择 0 或 24 至 192。");
        await Plan(string.Join("|","prefs4",version,size.Value,volume.Value,face.SelectedIndex,ink.ToArgb()&0xffffff,repeat.Value,speed.SelectedIndex));await RefreshPlan();status.Text="白板已保存播放设置。";}
    async Task VoiceList(string cmd){var rows=(await Plan(cmd)).TrimEnd().Split('\n');var h=rows[0].Split('|');if(h.Length!=3||h[1]!="voices")throw new Exception("白板未返回音色。");
        voices.Items.Clear();foreach(var row in rows.Skip(1)){var v=row.Split('|');if(v.Length==2){int i=voices.Items.Add(new Item{Id=v[0],Name=v[1]});if(h[2]==v[0])voices.SelectedIndex=i;}}}
    async Task AddTask(){var kind=new[]{"read","text","photo","audio"}[taskKind.SelectedIndex];var data=kind=="photo"?Require(photo,"请先选图"):kind=="audio"?Require(audio,"请先选择语音"):Utf(TextValue());
        if(due.Value<=DateTime.Now)throw new Exception("请选择未来的时间。");var dates=Occurrences();await RefreshPlan();
        var header=version+"|"+Guid.NewGuid().ToString("N").Substring(0,16)+"|"+dates[0]+"|"+hold.Value+"|"+(dates.Count>1?"~":"")+kind+"\n";
        if(dates.Count>1)header+=string.Join(",",dates.Skip(1))+"\n";
        await Api("addtask",Utf(header).Concat(data).ToArray());await RefreshPlan();status.Text="已保存 "+dates.Count+" 次任务。";}
    async Task ChangeTask(string cmd){var item=tasks.SelectedItem as Item;if(item==null)throw new Exception("请先选择任务。");if(cmd=="drop"&&MessageBox.Show(this,"取消 "+item.Name+"？","取消任务",MessageBoxButtons.YesNo)!=DialogResult.Yes)return;
        await Plan(cmd=="drop"?"drop|"+version+"|"+item.Id:"move|"+version+"|"+item.Id+"|"+cmd);await RefreshPlan();}
    async Task Receipts(){var rows=(await Plan("receipts")).TrimEnd().Split('\n');if(!rows[0].StartsWith("H1|"))throw new Exception("白板返回的记录无效。");history.Items.Clear();var states=new[]{"","播放中","已完整播放","已中断","结束未知","播放失败"};
        foreach(var row in rows.Skip(1)){var f=row.Split('|');int i;long t;if(f.Length>=7&&int.TryParse(f[3],out i)&&i>0&&i<states.Length&&long.TryParse(f[1],out t))history.Items.Add(DateTimeOffset.FromUnixTimeSeconds(t).LocalDateTime+"  "+states[i]+"  "+f[6]);}if(history.Items.Count==0)history.Items.Add("暂无记录");}
}
