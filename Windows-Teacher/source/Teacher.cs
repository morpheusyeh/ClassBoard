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
using NAudio.Wave;

static class Program {
    [STAThread] static void Main() {
        AppDomain.CurrentDomain.AssemblyResolve += (s,e) => {
            string name=new AssemblyName(e.Name).Name;
            if(!new[]{"NAudio","AForge","AForge.Video","AForge.Video.DirectShow","zxing","Microsoft.Web.WebView2.Core","Microsoft.Web.WebView2.WinForms"}.Contains(name))return null;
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
    readonly HttpClient http = new HttpClient(new HttpClientHandler { AllowAutoRedirect=false, UseCookies=false }) { Timeout=TimeSpan.FromSeconds(120) };
    readonly TextBox host=new TextBox(), user=new TextBox(), password=new TextBox {UseSystemPasswordChar=true};
    readonly FlowLayoutPanel login=Column(), top=Row();
    readonly TabControl tabs=new TabControl {Dock=DockStyle.Fill};
    readonly Label status=new Label {Dock=DockStyle.Bottom,Height=55,Padding=new Padding(12,8,8,4)};
    readonly Label feedbackLine=new Label {AutoSize=true, MaximumSize=new Size(620,0), Padding=new Padding(10), BackColor=Color.FromArgb(235,244,242),Text="等待教室反馈"};
    readonly ComboBox rooms=Choice(), face=Choice(), speed=Choice(), voices=Choice();
    readonly TextBox message=new TextBox {Multiline=true, AcceptsReturn=true, WordWrap=true, Width=610, Height=110, MaxLength=600, ScrollBars=ScrollBars.Vertical};
    readonly NumericUpDown count=Number(0,10,0),size=Number(0,192,0),volume=Number(0,100,100),repeat=Number(1,10,1);
    readonly PictureBox preview=new PictureBox {Width=580,Height=175,SizeMode=PictureBoxSizeMode.Zoom};
    readonly TextBox history=new TextBox{Width=760,Height=390,ReadOnly=true,Multiline=true,
        ScrollBars=ScrollBars.Vertical,AccessibleName="最近播放记录"};
    readonly DateTimePicker due=new DateTimePicker {Format=DateTimePickerFormat.Custom,CustomFormat="yyyy-MM-dd HH:mm",Width=190,Value=DateTime.Now.AddMinutes(3)};
    readonly ListBox tasks=new ListBox {Width=640,Height=110};
    readonly ComboBox taskKind=Choice();
    readonly CheckBox closeImage=new CheckBox {Text="讲解结束时退出图片",AutoSize=true};
    readonly Button color=new PressButton{Text="选择文字颜色",AutoSize=true};
    readonly Button record=new PressButton {Text="● 开始录音",AutoSize=true};
    readonly BannerPanel recBanner=new BannerPanel{Width=610,Height=44,BackColor=Color.FromArgb(255,241,240),Visible=false,Margin=new Padding(0,4,0,6)};
    readonly System.Windows.Forms.Timer recordLimit=new System.Windows.Forms.Timer{Interval=119000};
    readonly System.Windows.Forms.Timer recUiTimer=new System.Windows.Forms.Timer{Interval=130};
    readonly ComboBox recordingFiles=Choice();
    Button previewVoiceButton;
    string audioName;
    WaveOutEvent player;
    WaveFileReader previewSource;
    readonly Label fileLabel=new Label{AutoSize=true,Text="尚未选择音频"};
    readonly string saved=Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),"ClassBoardTeacherServer.txt");
    readonly string[] fontNames={"微软雅黑","宋体","楷体","黑体","Arial"},speedNames={"很慢","较慢","标准","较快","很快"};
    Uri origin; string key="", version=""; bool busy;
    Color ink=Color.White; byte[] photo,audio; WaveInEvent mic; MemoryStream captured;
    DateTime recordStartedAt; volatile int micPeak; int recTick;
    readonly int[] recHistory=new int[14];
    sealed class BannerPanel : Panel { public BannerPanel(){DoubleBuffered=true;} }
    sealed class Item { public string Id,Name; public long Due; public override string ToString(){return Name;} }
    static readonly Color MediaToolbar=Color.FromArgb(26,38,48);
    static readonly Color IosBg=Color.FromArgb(241,245,247),IosCard=Color.White,IosLine=Color.FromArgb(219,228,234),IosInk=Color.FromArgb(22,39,51),IosMuted=Color.FromArgb(82,101,115),IosBlue=Color.FromArgb(24,91,144),IosBlueSoft=Color.FromArgb(229,242,251),IosGreen=Color.FromArgb(25,111,76),IosRed=Color.FromArgb(255,59,48),IosRedSoft=Color.FromArgb(255,236,235),IosFill=Color.FromArgb(233,239,243);
    public Teacher() {
        Text="课堂白板 · Windows 教师工作台 3.6.11"; Font=new Font("Microsoft YaHei UI",9.75f); BackColor=IosBg; ForeColor=IosInk;
        MinimumSize=new Size(860,580); Size=new Size(1160,790); StartPosition=FormStartPosition.CenterScreen;
        status.BackColor=Color.White;status.ForeColor=IosMuted;status.Height=44;status.Padding=new Padding(16,10,16,8);
        feedbackLine.BackColor=IosBlueSoft;feedbackLine.ForeColor=IosInk;
        login.Dock=DockStyle.None;login.AutoSize=true;login.Padding=new Padding(0);
        host.Width=360;user.Width=password.Width=260;
        try { if(File.Exists(saved))host.Text=File.ReadAllText(saved); }catch(IOException){}
        top.BackColor=Color.White;top.WrapContents=false;top.Height=56;top.Padding=new Padding(16,10,16,8);top.Dock=DockStyle.Top;
        rooms.Width=220;Add(top,"当前教室",rooms);
        var topBoard=PreviewButton(top,"全屏看白板");StylePrimary(topBoard);
        var topCall=new PressButton{Text="实时通话",AutoSize=true};StyleGreen(topCall);topCall.Click+=(s,e)=>SelectPage("实时通话");top.Controls.Add(topCall);
        var topState=ActionButton(top,"刷新状态",async()=>{status.Text=State(await Api("status"));});StyleTint(topState);
        var topOut=ActionButton(top,"退出账号",()=>{ForgetSession();localRoom=false;online.Text="";checkedIds.Clear();StopPreview();recordingFiles.Items.Clear();recordingFiles.Enabled=false;key="";rooms.Items.Clear();message.Clear();audio=photo=null;audioName=null;ResetImage();fileLabel.Text="尚未选择音频"; targets.Items.Clear();groups.Items.Clear();templates.Items.Clear();ShowLogin(true);return Task.CompletedTask;});StyleDanger(topOut);
        rooms.SelectedIndexChanged+=(s,e)=>{online.Text="";feedbackLine.Text="等待教室反馈";version="";tasks.Items.Clear();voices.Items.Clear();history.Clear();status.Text="";};

        AddBoardHomePage();
        AddInboxPage();
        AddFilePage();
        AddCalls();

        var text=Page("文字通知","向白板发送全屏文字通知、语音朗读或互动回应");
        var composeCard=Card(text,"编辑通知");
        Add(composeCard,"通知内容",message);
        var length=new Label{AutoSize=true,ForeColor=IosMuted,Margin=new Padding(2,4,2,6)};composeCard.Controls.Add(length);
        composeCard.Controls.Add(DictationButton(message,length,600,this));
        Action updateLength=()=>length.Text=message.Text.Length+" / 600  ·  "+(message.Text.Count(ch=>ch=='\n')+1)+" / 16 行";
        message.TextChanged+=(sender,e)=>updateLength();updateLength();
        var duration=Choice();duration.Items.AddRange(new object[]{"手动结束","10 秒","30 秒","1 分钟","3 分钟"});duration.SelectedIndex=0;
        var ask=new CheckBox{Text="请学生在白板上回应",AutoSize=true,Margin=new Padding(8,6,4,4)};
        var speak=new CheckBox{Text="同时朗读",Checked=true,AutoSize=true,Margin=new Padding(8,6,4,4)};var quick=Row();composeCard.Controls.Add(quick);
        Add(quick,"展示时长",duration);quick.Controls.Add(speak);quick.Controls.Add(ask);
        var choices=Row();var first=new TextBox{Text="已收到",MaxLength=16};var second=new TextBox{Text="需要讲解",MaxLength=16};
        Add(choices,"选项一",first);Add(choices,"选项二",second);composeCard.Controls.Add(choices);choices.Visible=false;ask.CheckedChanged+=(sender,e)=>choices.Visible=ask.Checked;
        var sendRow=Row();composeCard.Controls.Add(sendRow);
        var send=ActionButton(sendRow,"发送到当前班级   Ctrl+Enter",()=>{string a=first.Text.Trim(),b=second.Text.Trim();
            if(ask.Checked&&(a.Length==0||b.Length==0||a==b||a.Any(char.IsControl)||b.Any(char.IsControl)))throw new Exception("请填写两个不同的单行选项，每项最多 16 字。");
            return Scene("Q"+duration.SelectedIndex+(ask.Checked?"2":"0")+(speak.Checked?"1":"0")+(ask.Checked?a+"\n"+b+"\n":"")+TextValue());});
        StylePrimary(send);
        message.KeyDown+=(sender,e)=>{if(e.Control&&e.KeyCode==Keys.Enter){e.SuppressKeyPress=true;send.PerformClick();}};
        ActionButton(sendRow,"保留画面并朗读",()=>Scene("T0"+TextValue()));
        var advanced=new PressButton{Text="更多播报方式 ▾",AutoSize=true};StyleNeutral(advanced);sendRow.Controls.Add(advanced);
        var actions=Row();actions.Visible=false;composeCard.Controls.Add(actions);Add(actions,"朗读次数",count);
        advanced.Click+=(s,e)=>actions.Visible=!actions.Visible;
        ActionButton(actions,"显示并朗读",()=>Send(count.Value==0?"read":"readn",Utf((count.Value==0?"":(count.Value-1).ToString())+TextValue())));
        ActionButton(actions,"仅显示",()=>Send("text",Utf(TextValue())));
        ActionButton(actions,"插播并恢复",()=>Send("scene",Utf("I"+TextValue())));
        var fbCard=Card(text,"课堂反馈与快速查看");
        fbCard.Controls.Add(feedbackLine);
        var views=Row();fbCard.Controls.Add(views);
        ActionButton(views,"刷新回应",async()=>{EnsureRoom();await ReadFeedback(Selected(rooms));});
        var textBoard=PreviewButton(views,"全屏看白板");StyleTint(textBoard);
        AddDesktop(text,false);

        var pic=Page("图片展示","发送高清图片、拍照展示或制作多图拼图");
        var picCard=Card(pic,"单图发送与缩放");
        picCard.Controls.Add(preview);
        var imageRow=Row();picCard.Controls.Add(imageRow);
        var pickBtn=ActionButton(imageRow,"选择图片",ChoosePhoto);StyleTint(pickBtn);
        ActionButton(imageRow,"摄像头拍照",()=>Camera(false));
        var sendPic=ActionButton(imageRow,"发送到白板",()=>Send("photo",Require(photo,"请先选图")));StylePrimary(sendPic);
        var zoomRow=Row();picCard.Controls.Add(zoomRow);
        ActionButton(zoomRow,"放大",()=>Scene("+"));ActionButton(zoomRow,"缩小",()=>Scene("-"));ActionButton(zoomRow,"适应屏幕",()=>Scene("="));
        ActionButton(zoomRow,"退出图片保留声音",()=>Scene("D"));
        StyleDanger(ActionButton(zoomRow,"清空白板图片",()=>Scene("J")));
        AddDesktop(pic,true);
        LessonPictures(Card(pic,"多图展示组（最多 9 张）"));

        var voice=Page("语音播报","录制或选择本地音频发送到白板，播放时自动转写文字展示");
        var voiceCard=Card(voice,"录音与音频文件");
        voiceCard.Controls.Add(fileLabel);
        recordingFiles.Width=440;recordingFiles.Enabled=false;
        Add(voiceCard,"本次会话的录音",recordingFiles);
        recordingFiles.SelectedIndexChanged+=(s,e)=>{
            var clip=recordingFiles.SelectedItem as LocalRecording;
            if(clip!=null)UseVoice(clip.Data,clip.Name,clip.Recorded);
        };
        InitRecBanner();
        voiceCard.Controls.Add(recBanner);
        var tools=Row();voiceCard.Controls.Add(tools);
        StyleTint(record);tools.Controls.Add(record);
        record.Click+=(s,e)=>{if(mic!=null){StopRecord();return;}try{StartRecord();}catch(Exception ex){status.Text=ex.Message;CleanupMic();}};
        recordLimit.Tick+=(s,e)=>StopRecord();
        ActionButton(tools,"选择音频文件",ChooseAudio);
        previewVoiceButton=ActionButton(tools,"试听",PreviewVoice);StyleTint(previewVoiceButton);
        ActionButton(tools,"保存 WAV",SaveAudio);
        voiceCard.Controls.Add(closeImage);
        var vSendRow=Row();voiceCard.Controls.Add(vSendRow);
        var sendVoice=ActionButton(vSendRow,"发送语音（含同步字幕）",()=>{StopPreview();return Send("audio",Require(audio,"请先录音或选文件"));});StylePrimary(sendVoice);
        ActionButton(vSendRow,"配图播放",()=>{StopPreview();return Send("scene",Utf(closeImage.Checked?"V1":"V0").Concat(Require(audio,"请先录音或选文件")).ToArray());});
        var stopVoice=ActionButton(vSendRow,"只停止声音",()=>Scene("S"));StyleDanger(stopVoice);
        AddDesktop(voice,false);

        var plan=Page("定时播报","安排定时文字朗读、图片或音频播报队列");
        var planCard=Card(plan,"新建定时任务");
        taskKind.Items.AddRange(new object[]{"朗读文字","展示文字","所选图片","所选语音","朗读并请学生反馈","展示并请学生反馈","展示图片并请学生反馈","播放语音并请学生反馈"});taskKind.SelectedIndex=0;
        Add(planCard,"任务内容（取自文字、图片或语音页）",taskKind);Add(planCard,"开始时间",due);
        var saveTask=ActionButton(planCard,"保存定时任务",AddTask);StylePrimary(saveTask);
        var queueCard=Card(plan,"待执行队列");
        queueCard.Controls.Add(tasks);
        var queue=Row();queueCard.Controls.Add(queue);
        ActionButton(queue,"刷新队列",RefreshPlan);ActionButton(queue,"上移",()=>ChangeTask("up"));ActionButton(queue,"下移",()=>ChangeTask("down"));
        var dropBtn=ActionButton(queue,"取消所选任务",()=>ChangeTask("drop"));StyleDanger(dropBtn);

        var settings=Page("白板设置","管理白板字号、字体、颜色、音量、音色与教师端更新");
        var updateCard=Card(settings,"软件更新与配置读取");
        var uRow=Row();updateCard.Controls.Add(uRow);
        var upBtn=ActionButton(uRow,"检查教师端更新",UpdateTeacher);StylePrimary(upBtn);
        var readSetBtn=ActionButton(uRow,"读取当前教室设置",RefreshPlan);StyleTint(readSetBtn);
        var prefCard=Card(settings,"白板显示与朗读参数");
        face.Items.AddRange(fontNames);speed.Items.AddRange(speedNames);face.SelectedIndex=0;speed.SelectedIndex=2;
        var row=Row();prefCard.Controls.Add(row);Add(row,"字号（0 自动）",size);Add(row,"音量 %",volume);Add(row,"次数",repeat);
        var row2=Row();prefCard.Controls.Add(row2);Add(row2,"字体",face);Add(row2,"语速",speed);
        StyleNeutral(color);prefCard.Controls.Add(color);
        color.Click+=(s,e)=>{using(var d=new ColorDialog{Color=ink})if(d.ShowDialog(this)==DialogResult.OK){ink=d.Color;color.BackColor=ink;}};
        var savePrefBtn=ActionButton(prefCard,"保存播放设置",SavePrefs);StylePrimary(savePrefBtn);
        var voicePrefCard=Card(settings,"白板中文音色");
        Add(voicePrefCard,"可用音色",voices);var vs=Row();voicePrefCard.Controls.Add(vs);
        ActionButton(vs,"读取音色",()=>VoiceList("voices"));
        var applyVoiceBtn=ActionButton(vs,"应用音色",()=>VoiceList("voice|"+Selected(voices).Id));StylePrimary(applyVoiceBtn);

        var logs=Page("播报记录","查看当前教室的展示、朗读与语音播放记录");
        var logCard=Card(logs);
        var logBtn=ActionButton(logCard,"读取最近播放记录",Receipts);StyleTint(logBtn);
        logCard.Controls.Add(history);

        var account=Page("账号连接","登录学校 HTTPS 服务器或使用局域网配对码直连教室");
        var loginCard=Card(account,"学校服务器账号登录");
        loginCard.Controls.Add(login);
        Add(login,"学校 HTTPS 地址（含端口）",host);Add(login,"教师账号",user);Add(login,"密码",password);
        var loginBtn=ActionButton(login,"登录并读取教室",Login);StylePrimary(loginBtn);

        AddWorkspacePages(plan,loginCard);
        var localCard=Card(account,"局域网配对直连");
        InitConnections(localCard);
        var appearanceCard=Card(account,"外观");

        var bottom=Row();bottom.BackColor=Color.White;bottom.Dock=DockStyle.Bottom;bottom.Height=50;bottom.Padding=new Padding(16,7,16,7);
        var stopShowBtn=ActionButton(bottom,"停止播放并退出展示",async()=>{await Api("hide");status.Text="白板已确认退出展示。";});StyleDanger(stopShowBtn);
        var sidebar=workspaceSidebar=BuildSidebar();
        var layout=workspaceLayout=new TableLayoutPanel{Dock=DockStyle.Fill,ColumnCount=2,RowCount=4,BackColor=IosLine,Margin=Padding.Empty,Padding=Padding.Empty};
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute,216));layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,100));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));layout.RowStyles.Add(new RowStyle(SizeType.Percent,100));layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        top.Margin=new Padding(0,0,0,1);tabs.Margin=Padding.Empty;bottom.Margin=new Padding(0,1,0,0);status.Margin=new Padding(0,1,0,0);
        layout.Controls.Add(sidebar,0,0);layout.SetRowSpan(sidebar,3);
        layout.Controls.Add(top,1,0);layout.Controls.Add(tabs,1,1);
        tabs.Appearance=TabAppearance.FlatButtons;tabs.SizeMode=TabSizeMode.Fixed;tabs.ItemSize=new Size(1,1);
        layout.Controls.Add(bottom,1,2);layout.Controls.Add(status,0,3);layout.SetColumnSpan(status,2);Controls.Add(layout);stopPanel=bottom;
        Resize+=(s,e)=>{if(WindowState==FormWindowState.Minimized)CancelStream();};
        FormClosing+=(s,e)=>{if(streaming){e.Cancel=true;closeAfterCall=true;CancelStream();}else if(rtcActive){StopEmbeddedWebRtc();}};
        tabs.SelectedIndexChanged+=(s,e)=>{if(tabs.SelectedTab!=voice.Parent)StopPreview();};
        FormClosed+=(s,e)=>StopPreview();
        Shown+=async(s,e)=>{await ResumeLogin();};
        InitTeacherOptions(duration,ask,speak,first,second);
        ShowLogin(true);InitAppearance(appearanceCard);
    }
    static FlowLayoutPanel Column(){return new FlowLayoutPanel{FlowDirection=FlowDirection.TopDown,WrapContents=false,AutoScroll=true,Padding=new Padding(16)};}
    static FlowLayoutPanel Row(){return new FlowLayoutPanel{AutoSize=true,WrapContents=true,Padding=new Padding(0,4,0,4),Margin=new Padding(0,2,0,2)};}
    static FlowLayoutPanel Card(Control parent,string heading=null){
        var c=new FlowLayoutPanel{FlowDirection=FlowDirection.TopDown,WrapContents=false,AutoSize=true,AutoSizeMode=AutoSizeMode.GrowAndShrink,MinimumSize=new Size(680,0),BackColor=IosCard,Padding=new Padding(18,14,18,16),Margin=new Padding(0,0,0,14)};
        c.Paint+=PaintSurface;
        if(!string.IsNullOrEmpty(heading))c.Controls.Add(new Label{AutoSize=true,Text=heading,Font=new Font("Microsoft YaHei UI",11.5f,FontStyle.Bold),ForeColor=IosInk,Margin=new Padding(0,0,0,8)});
        parent.Controls.Add(c);return c;
    }
    static void PaintSurface(object sender,PaintEventArgs e){
        var c=(Control)sender;
        if(c.Width<2||c.Height<2)return;
        bool dark=c.BackColor.GetBrightness()<.5f;
        var border=dark?Color.FromArgb(61,80,94):IosLine;
        var top=dark?Color.FromArgb(44,64,79):Color.FromArgb(224,240,244);
        var edge=new Rectangle(1,1,c.Width-2,3);
        if(edge.Width>0){
            using(var wash=new System.Drawing.Drawing2D.LinearGradientBrush(edge,top,c.BackColor,0f))
                e.Graphics.FillRectangle(wash,edge);
        }
        using(var pen=new Pen(border))e.Graphics.DrawRectangle(pen,0,0,c.Width-1,c.Height-1);
    }
    static void StyleBase(Button b,Color bg,Color fg,Color hover){
        b.FlatStyle=FlatStyle.Flat;b.BackColor=bg;b.ForeColor=fg;b.UseVisualStyleBackColor=false;
        b.FlatAppearance.BorderSize=0;b.FlatAppearance.MouseOverBackColor=hover;
        b.FlatAppearance.MouseDownBackColor=Color.FromArgb(Math.Max(0,(int)(hover.R*0.85)),Math.Max(0,(int)(hover.G*0.85)),Math.Max(0,(int)(hover.B*0.85)));
        b.Padding=new Padding(12,6,12,6);b.Margin=new Padding(0,3,8,3);b.Cursor=Cursors.Hand;
        var form=b.FindForm();
        var teacher=(form as Teacher)??(form==null?null:form.Owner as Teacher);
        if(teacher!=null)teacher.RefreshControlAppearance(b);
    }
    static void StyleNeutral(Button b){StyleBase(b,IosFill,IosInk,Color.FromArgb(225,225,232));}
    static void StylePrimary(Button b){StyleBase(b,IosBlue,Color.White,Color.FromArgb(21,77,123));}
    static void StyleTint(Button b){StyleBase(b,IosBlueSoft,IosBlue,Color.FromArgb(212,232,255));}
    static void StyleGreen(Button b){StyleBase(b,IosGreen,Color.White,Color.FromArgb(20,94,63));}
    static void StyleDanger(Button b){StyleBase(b,IosRedSoft,IosRed,Color.FromArgb(255,219,217));}
    static void StyleSolidDanger(Button b){StyleBase(b,Color.FromArgb(173,42,36),Color.White,Color.FromArgb(150,34,30));}
    static NumericUpDown Number(int low,int high,int value){return new NumericUpDown{Minimum=low,Maximum=high,Value=value,Width=72};}
    static ComboBox Choice(){return new ComboBox{DropDownStyle=ComboBoxStyle.DropDownList,Width=168};}
    static void Add(Control p,string label,Control c){p.Controls.Add(new Label{Text=label,AutoSize=true,ForeColor=IosMuted,Margin=new Padding(2,8,6,3)});p.Controls.Add(c);}
    FlowLayoutPanel Page(string label,string subtitle=null){
        var t=new TabPage(label){BackColor=IosBg};tabs.TabPages.Add(t);
        var p=Column();p.Dock=DockStyle.Fill;p.BackColor=IosBg;p.Padding=new Padding(24,18,20,20);
        p.Controls.Add(new Label{AutoSize=true,Text=label,Font=new Font(Font.FontFamily,17,FontStyle.Bold),ForeColor=IosInk,Margin=new Padding(2,0,0,string.IsNullOrEmpty(subtitle)?12:2)});
        if(!string.IsNullOrEmpty(subtitle))p.Controls.Add(new Label{AutoSize=true,Text=subtitle,Font=new Font(Font.FontFamily,9.5f),ForeColor=IosMuted,Margin=new Padding(2,0,0,12)});
        t.Controls.Add(p);return p;
    }
    void ShowLogin(bool v){
        top.Visible=stopPanel.Visible=!v;
        if(v){teacherOptions=null;SelectPage("账号连接");}
        status.Text=v?"请先在「账号连接」登录学校服务器或局域网配对。":"已登录，可直接查看「白板画面」或从左侧切换功能。";
        if(!v){RestoreTeacherOptions();RefreshTargets();LoadShelves();}
    }
    Button ActionButton(Control parent,string name,Func<Task> action){
        var b=new PressButton{Text=name,AutoSize=true};StyleNeutral(b);parent.Controls.Add(b);
        b.Click+=async(s,e)=>{if(busy||mic!=null||streaming||rtcActive){status.Text="请先结束录音或等待当前操作完成。";return;}
            busy=true;rooms.Enabled=false;status.Text="处理中…";
            try {await action();if(status.Text=="处理中…")status.Text="操作完成。";}catch(Exception ex){status.Text=ex.GetBaseException().Message;}
            finally {rooms.Enabled=true;busy=false;}
        };return b;
    }
    static byte[] Utf(string s){return Encoding.UTF8.GetBytes(s);}
    static byte[] Require(byte[] data,string msg){if(data==null)throw new Exception(msg);return data;}
    static Item Selected(ComboBox c){return c.SelectedItem as Item ?? throw new Exception("请先读取并选择项目。");}
    string TextValue(){string s=message.Text.Trim();if(s.Length==0||s.Length>600||s.Split('\n').Length>16)throw new Exception("请输入 1 至 600 个字符，最多 16 行。");return s;}
    sealed class ApiException : Exception {
        public readonly int Code;
        public readonly string Reason;
        public ApiException(int code,string reason,string msg):base(msg){Code=code;Reason=reason;}
    }
    bool cbadOk=true;
    static readonly int[] ImaIdx={-1,-1,-1,-1,2,4,6,8,-1,-1,-1,-1,2,4,6,8};
    static readonly int[] ImaStep={7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,50,55,60,66,73,80,88,97,107,118,130,143,157,173,190,209,230,253,279,307,337,371,408,449,494,544,598,658,724,796,876,963,1060,1166,1282,1411,1552,1707,1878,2066,2272,2499,2749,3024,3327,3660,4026,4428,4871,5358,5894,6484,7132,7845,8630,9493,10442,11487,12635,13899,15289,16818,18500,20350,22385,24623,27086,29794,32767};
    static byte[] EncodeCbad(byte[] wav,int offset=0){
        int len=wav.Length-offset;
        if(len<=44||wav[offset]!='R'||wav[offset+1]!='I'||wav[offset+2]!='F'||wav[offset+3]!='F')return null;
        int samples=(len-44)>>1;
        if(samples<1)return null;
        var dst=new byte[16+(samples>>1)];
        dst[0]=(byte)'C';dst[1]=(byte)'B';dst[2]=(byte)'A';dst[3]=(byte)'D';
        Buffer.BlockCopy(BitConverter.GetBytes(24000),0,dst,4,4);
        Buffer.BlockCopy(BitConverter.GetBytes(samples),0,dst,8,4);
        int pred=BitConverter.ToInt16(wav,offset+44),idx=0;
        dst[12]=(byte)(pred&255);dst[13]=(byte)((pred>>8)&255);dst[14]=0;dst[15]=0;
        for(int i=1;i<samples;i++){
            int s=BitConverter.ToInt16(wav,offset+44+i*2);
            int diff=s-pred,sign=diff<0?8:0;if(sign!=0)diff=-diff;
            int step=ImaStep[idx],nib=sign,vp=step>>3;
            if(diff>=step){nib|=4;diff-=step;vp+=step;}
            step>>=1;if(diff>=step){nib|=2;diff-=step;vp+=step;}
            step>>=1;if(diff>=step){nib|=1;vp+=step;}
            pred=sign!=0?pred-vp:pred+vp;if(pred>32767)pred=32767;else if(pred<-32768)pred=-32768;
            idx+=ImaIdx[nib];if(idx<0)idx=0;else if(idx>88)idx=88;
            int p=16+((i-1)>>1);if(((i-1)&1)!=0)dst[p]|=(byte)(nib<<4);else dst[p]=(byte)nib;
        }
        return dst;
    }
    async Task<byte[]> PostBytes(string path,HttpContent data,string rev=null,System.Threading.CancellationToken cancellation=default(System.Threading.CancellationToken)){
        using(var req=new HttpRequestMessage(HttpMethod.Post,new Uri(origin,path))){req.Content=data;req.Headers.Add("X-Board-Client","1");
            if(key.Length>0)req.Headers.Add("X-Board-Key",key);if(rev!=null)req.Headers.Add("X-Board-Revision",rev);
            using(var r=await http.SendAsync(req,cancellation)){
                if(r.StatusCode!=HttpStatusCode.OK){
                    var body=await r.Content.ReadAsStringAsync();
                    throw new ApiException((int)r.StatusCode,body,body=="remote-stopped"?"白板端已停止远程桌面操控。":body=="offline"?"白板离线":body=="quiet"?"教室处于免打扰时段":body=="unconfirmed"?"未收到白板确认，请查询状态":body=="plan-changed"?"任务或设置已变化，请刷新":body=="source-missing"?"原消息已过期，无法回复。":body=="reply-in-progress"?"正在等待白板确认，请稍后查看回复记录。":body=="reply-record"?"白板已展示，回复记录暂未保存。":body=="route"&&path.EndsWith("/replydisplay",StringComparison.Ordinal)?"请先更新学校服务器，以记录全屏回复。":r.StatusCode==HttpStatusCode.Forbidden?"登录失败、登录已过期或教室未授权":"白板操作失败（"+(int)r.StatusCode+"）。");
                }
                return await r.Content.ReadAsByteArrayAsync();
            }
        }
    }
    async Task<string> Post(string path,HttpContent data,string rev=null,System.Threading.CancellationToken cancellation=default(System.Threading.CancellationToken)){
        return Encoding.UTF8.GetString(await PostBytes(path,data,rev,cancellation));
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
        var before=teacherOptions==null?null:rooms.SelectedItem as Item;
        var entries=list.Split('\n').Select(row=>row.TrimEnd('\r').Split('\t')).Where(f=>f.Length==2&&Regex.IsMatch(f[0],"^[a-z0-9][a-z0-9-]{0,30}$")).ToList();
        var visible=entries.Where(f=>!File.Exists(Entry(f[0],".hidden"))||f[0]==requestedRoom).ToList();
        if(visible.Count==0)visible=entries;rooms.Items.Clear();foreach(var f in visible)rooms.Items.Add(new Item{Id=f[0],Name=FormatRoomName(f[0],f[1])});
        ApplyAliases();RefreshTargets();
        if(rooms.Items.Count==0)throw new Exception("此账号尚无授权教室。");
        string lastRoom=null;
        if(before==null)ReadTeacherOptions().TryGetValue("room",out lastRoom);
        var available=rooms.Items.Cast<Item>();
        rooms.SelectedItem=available.FirstOrDefault(x=>x.Id==requestedRoom)
            ??available.FirstOrDefault(x=>x.Id==(before?.Id??lastRoom))??rooms.Items[0];
        requestedRoom="";
        SaveCurrentTeacherRoom();
        try{File.WriteAllText(saved,origin.AbsoluteUri);}catch(IOException){}
    }
    Task<byte[]> ApiBytes(string action,byte[] body=null,string rev=null,Item room=null,System.Threading.CancellationToken cancellation=default(System.Threading.CancellationToken)){
        EnsureRoom();
        string path=localRoom?"/api/":"/b/"+(room??Selected(rooms)).Id+"/api/";
        return PostBytes(path+action,new ByteArrayContent(body??new byte[0]),rev,cancellation);
    }
    Task<string> Api(string action,byte[] body=null,string rev=null,Item room=null,System.Threading.CancellationToken cancellation=default(System.Threading.CancellationToken)){
        EnsureRoom();
        string path=localRoom?"/api/":"/b/"+(room??Selected(rooms)).Id+"/api/";
        return Post(path+action,new ByteArrayContent(body??new byte[0]),rev,cancellation);
    }
    async Task Send(string action,byte[] body,Item room=null,bool allowDeferred=true){EnsureRoom();
        if(allowDeferred && !localRoom && ttl.SelectedIndex>0 && new[]{"read","readn","text","photo","audio"}.Contains(action)){
            await Post("/b/"+(room??Selected(rooms)).Id+"/later/"+action,new ByteArrayContent(body),expirySeconds[ttl.SelectedIndex].ToString());status.Text="已加入有效期队列。";return;
        }
        var fields=(await Api("status",room:room)).Split('|');if(fields.Length!=2||fields[0]=="offline")throw new Exception("白板离线或状态无效。");
        byte[] payload=body;
        if(cbadOk&&body!=null&&body.Length>=65536){
            if(action=="audio"){var c=EncodeCbad(body);if(c!=null)payload=c;}
            else if(action=="scene"&&body.Length>46&&body[0]==(byte)'V'&&(body[1]==(byte)'0'||body[1]==(byte)'1')){
                var c=EncodeCbad(body,2);
                if(c!=null){payload=new byte[2+c.Length];payload[0]=body[0];payload[1]=body[1];Buffer.BlockCopy(c,0,payload,2,c.Length);}
            }
        }
        try{await Api(action,payload,fields[1],room);}
        catch(ApiException ex){
            if(ex.Code==415&&payload!=body){
                cbadOk=false;
                var f2=(await Api("status",room:room)).Split('|');if(f2.Length!=2||f2[0]=="offline")throw new Exception("白板离线或状态无效。");
                await Api(action,body,f2[1],room);
            }else throw;
        }
        status.Text="白板已确认接收。";}
    Task Scene(string code){return Send("scene",Utf(code));}
    static string State(string raw){var k=raw.Split('|')[0];return k=="offline"?"白板离线":k=="idle"?"白板在线 · 待机":k=="read"?"白板正在朗读":k=="photo"?"正在展示图片":k=="audio"?"正在播放录音":"白板状态："+k;}
    void ResetImage(){var old=preview.Image;preview.Image=null;if(old!=null)old.Dispose();}
    void LessonPictures(Control page){
        var images=new List<byte[]>();var list=new CheckedListBox{Width=420,Height=108,CheckOnClick=true,BorderStyle=BorderStyle.FixedSingle};page.Controls.Add(list);
        var btns=Row();page.Controls.Add(btns);
        ActionButton(btns,"加入展示组",()=>{
            if(images.Count==9)throw new Exception("每组最多 9 张。");
            images.Add(Require(photo,"请先选图"));list.Items.Add("图片 "+images.Count,true);return Task.CompletedTask;
        });
        ActionButton(btns,"逐张发送（可点编号选图）",async()=>{var set=list.CheckedIndices.Cast<int>().Select(i=>images[i]).ToArray();if(set.Length==0)throw new IOException("请先勾选图片。");foreach(var img in set)await Send("photo",img);});
        var collage=ActionButton(btns,"拼图展示",async()=>{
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
        });StylePrimary(collage);
        var clear=ActionButton(btns,"清空图片组",()=>{images.Clear();list.Items.Clear();return Task.CompletedTask;});StyleDanger(clear);
    }
    // 收听白板声音（audmon）：mask 1=电脑声音 2=麦克风 0=停止；白板端与服务端需 ≥3.6.4。
    // 返回停止函数（参数 true 时通知白板端停止采集）。轮询在 UI 线程上 await，避免跨线程访问播放缓冲。
    Action<bool> BindAudioMonitor(Button sysBtn,Button micBtn,Func<Item> getRoom,Func<bool> alive,Action<string> onErr){
        bool audSys=false,audMic=false;int audSeq=0;Item audRoom=null;
        WaveOutEvent audOut=null;BufferedWaveProvider audBuf=null;
        Action paint=()=>{
            sysBtn.Text=audSys?"电脑声音：开":"电脑声音：关";if(audSys)StyleGreen(sysBtn);else StyleNeutral(sysBtn);
            micBtn.Text=audMic?"麦克风：开":"麦克风：关";if(audMic)StyleGreen(micBtn);else StyleNeutral(micBtn);
        };
        Action<bool> stopAud=notify=>{
            bool wasActive=audSys||audMic;var last=audRoom;
            audSeq++;audSys=false;audMic=false;audRoom=null;
            if(!sysBtn.IsDisposed&&!micBtn.IsDisposed)paint();
            if(audOut!=null){try{audOut.Stop();audOut.Dispose();}catch{}audOut=null;}
            audBuf=null;
            if(notify&&wasActive&&!localRoom&&last!=null){var _=Api("plan",Utf("audmon|0"),room:last).ContinueWith(t=>{var __=t.Exception;});}
        };
        Action<bool> toggle=isSys=>{
            if(localRoom){onErr("收听白板声音需要通过学校 HTTPS 服务器登录。");return;}
            if(!alive())return;
            var room=getRoom();if(room==null||key.Length==0){onErr("请先登录并选择教室。");return;}
            if(audRoom!=null&&audRoom!=room)stopAud(true);
            if(isSys)audSys=!audSys;else audMic=!audMic;
            paint();
            if(!audSys&&!audMic){stopAud(true);return;}
            if(audOut==null){
                try{
                    audBuf=new BufferedWaveProvider(new WaveFormat(16000,16,1)){DiscardOnBufferOverflow=true,BufferDuration=TimeSpan.FromSeconds(2)};
                    audOut=new WaveOutEvent{DesiredLatency=140};
                    audOut.Init(audBuf);audOut.Play();
                }catch(Exception ex){stopAud(false);onErr("无法打开本机扬声器："+ex.GetBaseException().Message);return;}
            }
            if(audRoom==room)return; // 轮询已在运行，下次请求会带上新的 mask
            audRoom=room;int seq=++audSeq;
            Func<Task> loop=async()=>{
                while(alive()&&seq==audSeq&&(audSys||audMic)){
                    int m=(audSys?1:0)|(audMic?2:0);
                    try{
                        var r=await Api("plan",Utf("audmon|"+m),room:room);
                        if(!alive()||seq!=audSeq)break;
                        if(!r.StartsWith("A1|"))throw new IOException("请先将白板端和服务端升级至 3.6.4 及以上版本");
                        if(r.Length>3&&r!="A1|stopped"&&audBuf!=null){
                            var pcm=Convert.FromBase64String(r.Substring(3));
                            if(pcm.Length>0){var ms=audBuf.BufferedDuration.TotalMilliseconds;if(ms<30)audBuf.AddSamples(new byte[8000],0,8000);if(ms<1200)audBuf.AddSamples(pcm,0,pcm.Length);}
                        }
                    }catch(Exception ex){
                        if(alive()&&seq==audSeq){onErr(ex.GetBaseException().Message);stopAud(false);}
                        break;
                    }
                    await Task.Delay(120);
                }
            };
            var __=loop();
        };
        sysBtn.Click+=(s,e)=>toggle(true);
        micBtn.Click+=(s,e)=>toggle(false);
        return stopAud;
    }
    void ShowLessonWindow(Item room){
        var area=Screen.FromControl(this).WorkingArea;
        int w=Math.Min(1360,Math.Max(960,area.Width-80)),h=Math.Min(820,Math.Max(580,area.Height-80));
        using(var preview=new System.Threading.CancellationTokenSource())
        using(var form=new Form{Text=room.Name+" · 白板实时画面",ClientSize=new Size(w,h),StartPosition=FormStartPosition.CenterParent,BackColor=Color.Black})
        using(var frame=new PictureBox{Dock=DockStyle.Fill,SizeMode=PictureBoxSizeMode.Zoom,BackColor=Color.Black})
        using(var bar=new Panel{Dock=DockStyle.Bottom,Height=44,BackColor=MediaToolbar,Padding=new Padding(14,6,14,6)})
        using(var label=new Label{Dock=DockStyle.Fill,ForeColor=Color.FromArgb(235,235,245),TextAlign=ContentAlignment.MiddleLeft,Text="正在连接白板画面…"}){
            var sysBtn=new PressButton{Text="电脑声音：关",AutoSize=true,Dock=DockStyle.Right,Visible=!localRoom};StyleNeutral(sysBtn);
            var micBtn=new PressButton{Text="麦克风：关",AutoSize=true,Dock=DockStyle.Right,Visible=!localRoom};StyleNeutral(micBtn);
            var ctrlBtn=new PressButton{Text="桌面操控：关",AutoSize=true,Dock=DockStyle.Right,Visible=!localRoom};StyleNeutral(ctrlBtn);
            var fs=new PressButton{Text="全屏切换",AutoSize=true,Dock=DockStyle.Right};StyleTint(fs);
            var closeBtn=new PressButton{Text="关闭",AutoSize=true,Dock=DockStyle.Right};StyleDanger(closeBtn);
            bool open=true,isFs=false,remoteCtrl=false;
            System.Threading.CancellationTokenSource wake=null;
            Action poke=()=>{var cts=wake;if(cts!=null)try{cts.Cancel();}catch{}};
            var stopAud=BindAudioMonitor(sysBtn,micBtn,()=>room,()=>open,err=>label.Text=err);
            FlowLayoutPanel deck=null;TextBox typeBox=null;Func<byte> getMode=null;
            Action<bool> setCtrl=on=>{
                remoteCtrl=on&&!localRoom;
                ctrlBtn.Text=remoteCtrl?"桌面操控：开":"桌面操控：关";
                if(remoteCtrl)StyleGreen(ctrlBtn);else StyleNeutral(ctrlBtn);
                if(deck!=null)deck.Visible=remoteCtrl;
                frame.Cursor=remoteCtrl?Cursors.Cross:Cursors.Default;
                if(remoteCtrl){label.Text="远程桌面操控已开启 · 左键/双击/右键/拖拽/滚轮直接操作白板";poke();}
            };
            Action<string> onErr=err=>{
                label.Text=err;
                if(err.Contains("已停止远程桌面操控"))setCtrl(false);
            };
            deck=BuildRemoteDeck(()=>room,poke,onErr,out typeBox,out getMode,true);
            deck.Dock=DockStyle.Bottom;deck.Visible=false;
            ctrlBtn.Click+=(s,e)=>setCtrl(!remoteCtrl);
            fs.Click+=(s,e)=>{isFs=!isFs;form.FormBorderStyle=isFs?FormBorderStyle.None:FormBorderStyle.Sizable;form.WindowState=isFs?FormWindowState.Maximized:FormWindowState.Normal;fs.Text=isFs?"退出全屏":"全屏切换";};
            closeBtn.Click+=(s,e)=>form.Close();
            form.KeyPreview=true;form.KeyDown+=(s,e)=>{
                if(e.KeyCode==Keys.Escape){if(isFs)fs.PerformClick();else form.Close();return;}
                if(remoteCtrl&&(typeBox==null||!typeBox.Focused)){
                    byte vk;if(TryMapWinKey(e.KeyCode,out vk)){
                        byte mods=(byte)((e.Control?1:0)|(e.Alt?2:0)|(e.Shift?4:0));
                        if((mods&3)!=3){e.Handled=true;e.SuppressKeyPress=true;SendRemoteInput(room,RemoteKeyPacket(vk,mods),poke,onErr);}
                    }
                }
            };
            form.FormClosed+=(s,e)=>{open=false;preview.Cancel();stopAud(true);poke();};
            bar.Controls.Add(label);bar.Controls.Add(sysBtn);bar.Controls.Add(micBtn);bar.Controls.Add(ctrlBtn);bar.Controls.Add(fs);bar.Controls.Add(closeBtn);
            form.Controls.Add(frame);form.Controls.Add(deck);form.Controls.Add(bar);
            BindDrag(frame,()=>remoteCtrl);
            BindRemoteControl(frame,()=>room,()=>remoteCtrl,getMode,poke,onErr);
            form.Shown+=async(s,e)=>{
                var frames=new DesktopFrames{CheckPresence=false};
                bool receivedFrame=false;
                while(open){
                    int delay=remoteCtrl?280:650;
                    try{
                        Bitmap bmp;
                        if(localRoom){
                            var lesson=await ReadLesson(room,frames,preview.Token);
                            if(!open)return;
                            if(lesson=="F1|idle"){var last=frame.Image;frame.Image=null;if(last!=null)last.Dispose();label.Text="当前没有课堂展示";await Task.Delay(800);continue;}
                            if(!lesson.StartsWith("F1|/9j/"))throw new IOException("未收到课堂展示图像。");
                            using(var mem=new MemoryStream(Convert.FromBase64String(lesson.Substring(3))))using(var src=Image.FromStream(mem))bmp=new Bitmap(src);
                        }else bmp=await ReadDesktop(room,frames,preview.Token);
                        if(!open){if(bmp!=null)bmp.Dispose();return;}
                        if(bmp!=null){receivedFrame=true;var old=frame.Image;frame.Image=bmp;if(old!=null)old.Dispose();}
                        label.Text=localRoom?"当前课堂展示（局域网模式）":remoteCtrl?"远程桌面操控中 · 点击画面操作白板 · Esc 关闭窗口":"Windows 主屏幕实时画面 · 按住画面拖动可移动白板图片 · Esc 退出";
                    }catch(Exception ex){
                        if(!open)return;
                        if(ex.Message=="白板端已结束预览。"){form.Close();return;}
                        if(!receivedFrame){
                            status.Text=DesktopError(ex);
                            form.Close();
                            return;
                        }
                        frames.ResetAfterDisconnect();
                        var old=frame.Image;frame.Image=null;if(old!=null)old.Dispose();
                        setCtrl(false);
                        bool retry=RetryDesktop(ex);
                        label.Text=DesktopError(ex)+(retry?" · 正在重连":"");
                        if(!retry)return;
                        delay=2500;
                    }
                    if(open){
                        using(var cts=new System.Threading.CancellationTokenSource()){
                            wake=cts;try{await Task.Delay(delay,cts.Token);}catch(TaskCanceledException){}finally{wake=null;}
                        }
                    }
                }
            };
            StyleOwnedWindow(form);
            form.ShowDialog(this);if(frame.Image!=null)frame.Image.Dispose();
        }
    }
    Task ChoosePhoto(){using(var dlg=new OpenFileDialog{Filter="图片|*.jpg;*.jpeg;*.png;*.bmp;*.gif"})if(dlg.ShowDialog(this)==DialogResult.OK){
        using(var img=Image.FromFile(dlg.FileName)){double ratio=Math.Min(1,3840.0/Math.Max(img.Width,img.Height));using(var bmp=new Bitmap(Math.Max(1,(int)(img.Width*ratio)),Math.Max(1,(int)(img.Height*ratio))))
        using(var g=Graphics.FromImage(bmp))using(var output=new MemoryStream()){g.Clear(Color.White);g.DrawImage(img,0,0,bmp.Width,bmp.Height);var codec=ImageCodecInfo.GetImageEncoders().First(k=>k.FormatID==ImageFormat.Jpeg.Guid);using(var quality=new EncoderParameters(1)){quality.Param[0]=new EncoderParameter(System.Drawing.Imaging.Encoder.Quality,92L);bmp.Save(output,codec,quality);}if(output.Length>6*1024*1024)throw new Exception("图片过大。");photo=output.ToArray();ResetImage();preview.Image=new Bitmap(bmp);}}}return Task.CompletedTask;}
    static byte[] Wave(byte[] pcm){
        const int maxPcm=64*1024*1024-44;
        if(pcm.Length<2||pcm.Length>maxPcm)throw new Exception("音频转换后超过 64 MB（约 23 分钟）上限。");
        using(var m=new MemoryStream())using(var w=new BinaryWriter(m)){w.Write(Utf("RIFF"));w.Write(36+pcm.Length);w.Write(Utf("WAVEfmt "));w.Write(16);w.Write((short)1);w.Write((short)1);w.Write(24000);w.Write(48000);w.Write((short)2);w.Write((short)16);w.Write(Utf("data"));w.Write(pcm.Length);w.Write(pcm);return m.ToArray();}
    }
    Task ChooseAudio(){using(var dlg=new OpenFileDialog{Filter="音频|*.wav;*.mp3;*.m4a;*.aac;*.wma"})if(dlg.ShowDialog(this)==DialogResult.OK){
        const int maxPcm=64*1024*1024-44;
        using(var src=new MediaFoundationReader(dlg.FileName))using(var conv=new MediaFoundationResampler(src,new WaveFormat(24000,16,1)))using(var m=new MemoryStream()){
            var buf=new byte[8192];int n;while((n=conv.Read(buf,0,buf.Length))>0){if(m.Length+n>maxPcm)throw new Exception("音频转换后超过 64 MB（约 23 分钟）上限。");m.Write(buf,0,n);}recordingFiles.SelectedIndex=-1;UseVoice(Wave(m.ToArray()),Path.GetFileNameWithoutExtension(dlg.FileName));}}return Task.CompletedTask;}
    void InitRecBanner(){
        recUiTimer.Tick+=(s,e)=>{
            recTick++;
            int p=micPeak;micPeak=Math.Max(0,p-18);
            Array.Copy(recHistory,1,recHistory,0,recHistory.Length-1);
            recHistory[recHistory.Length-1]=Math.Max(12,p);
            int sec=Math.Min(119,(int)(DateTime.UtcNow-recordStartedAt).TotalSeconds);
            record.Text=string.Format("■ 结束录音 ({0:00}:{1:00})",sec/60,sec%60);
            recBanner.Invalidate();
        };
        recBanner.Paint+=(s,e)=>{
            var g=e.Graphics;g.SmoothingMode=System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
            using(var pen=new Pen(Color.FromArgb(255,184,180)))g.DrawRectangle(pen,0,0,recBanner.Width-1,recBanner.Height-1);
            bool bright=SystemInformation.UIEffectsEnabled&&(recTick%6)<3;
            using(var halo=new SolidBrush(Color.FromArgb(bright?72:28,255,59,48)))g.FillEllipse(halo,10,11,22,22);
            using(var dot=new SolidBrush(IosRed))g.FillEllipse(dot,16,17,10,10);
            using(var fBold=new Font("Microsoft YaHei UI",9.75f*fontScale,FontStyle.Bold))
            using(var fMono=new Font("Consolas",10f*fontScale,FontStyle.Bold)){
                var ink=darkMode?Color.FromArgb(255,181,176):Color.FromArgb(167,30,25);
                var labelBounds=new Rectangle(34,0,TextRenderer.MeasureText("正在录音",fBold).Width,recBanner.Height);
                TextRenderer.DrawText(g,"正在录音",fBold,labelBounds,ink,TextFormatFlags.Left|TextFormatFlags.VerticalCenter);
                int bx=labelBounds.Right+10;
                using(var barBrush=new SolidBrush(IosRed)){
                    for(int i=0;i<recHistory.Length;i++){
                        int h=Math.Max(4,recHistory[i]*24/100);
                        g.FillRectangle(barBrush,bx+i*9,(recBanner.Height-h)/2,5,h);
                    }
                }
                int sec=Math.Min(119,Math.Max(0,(int)(DateTime.UtcNow-recordStartedAt).TotalSeconds));
                string tm=string.Format("{0:00}:{1:00} / 01:59",sec/60,sec%60);
                TextRenderer.DrawText(g,tm,fMono,new Rectangle(recBanner.Width-140,0,128,recBanner.Height),ink,TextFormatFlags.Right|TextFormatFlags.VerticalCenter);
            }
        };
    }
    void StartRecord(){
        if(busy||mic!=null||streaming||rtcActive)return;StopPreview();captured=new MemoryStream();mic=new WaveInEvent{WaveFormat=new WaveFormat(24000,16,1)};
        micPeak=0;recTick=0;Array.Clear(recHistory,0,recHistory.Length);recordStartedAt=DateTime.UtcNow;
        mic.DataAvailable+=(s,e)=>{
            int peak=0;
            for(int i=0;i+1<e.BytesRecorded;i+=2){
                short sample=(short)(e.Buffer[i]|(e.Buffer[i+1]<<8));
                int a=sample==short.MinValue?32767:Math.Abs((int)sample);
                if(a>peak)peak=a;
            }
            int scaled=Math.Min(100,peak*100/15000);
            if(scaled>micPeak)micPeak=scaled;
            lock(captured){int n=(int)Math.Min(e.BytesRecorded,5760000-captured.Length);captured.Write(e.Buffer,0,n);}
        };
        mic.RecordingStopped+=(s,e)=>{if(IsDisposed||Disposing)return;BeginInvoke((Action)(()=>{try{if(e.Exception!=null)throw e.Exception;RememberRecording(Wave(captured.ToArray()),recordStartedAt);status.Text="录音已准备，可试听、保存或发送。";}catch(Exception ex){status.Text=ex.Message;}finally{CleanupMic();}}));};
        mic.StartRecording();
        record.Text="■ 结束录音 (00:00)";StyleSolidDanger(record);
        recBanner.Visible=true;recBanner.Invalidate();
        recUiTimer.Start();recordLimit.Start();
        status.Text="● 正在录音… 点击红色「■ 结束录音」按钮即可完成录制。";
    }
    void StopRecord(){recordLimit.Stop();recUiTimer.Stop();record.Enabled=false;if(mic!=null)mic.StopRecording();}
    void CleanupMic(){recordLimit.Stop();recUiTimer.Stop();micPeak=0;recBanner.Visible=false;if(mic!=null){mic.Dispose();mic=null;}if(captured!=null){captured.Dispose();captured=null;}record.Text="● 开始录音";StyleTint(record);record.Enabled=true;}
    sealed class LocalRecording {
        public byte[] Data;
        public DateTime Recorded;
        public string Name;
        public override string ToString(){return Name+" · "+VoiceDuration(Data)+" · "+Recorded.ToLocalTime().ToString("yyyy-MM-dd HH:mm:ss");}
    }
    static string VoiceDuration(byte[] bytes){
        var duration=TimeSpan.FromSeconds(Math.Max(0,bytes.Length-44)/48000.0);
        return duration.ToString(@"mm\:ss");
    }
    void RememberRecording(byte[] bytes,DateTime time){
        if(bytes.Length<=44)throw new IOException("录音为空，请重新录制。");
        var clip=new LocalRecording{Data=bytes,Recorded=time,Name="录音-"+time.ToLocalTime().ToString("yyyyMMdd-HHmmss")};
        recordingFiles.SelectedIndex=-1;
        recordingFiles.Items.Insert(0,clip);
        if(recordingFiles.Items.Count>8)recordingFiles.Items.RemoveAt(8);
        recordingFiles.Enabled=true;
        recordingFiles.SelectedIndex=0;
    }
    void UseVoice(byte[] bytes,string name,DateTime? time=null){
        StopPreview();
        audio=bytes;audioName=name;
        fileLabel.Text="已选："+name+" · "+VoiceDuration(bytes)+(time.HasValue?" · "+time.Value.ToLocalTime().ToString("yyyy-MM-dd HH:mm:ss"):"");
    }
    Task PreviewVoice(){
        if(player!=null){StopPreview();return Task.CompletedTask;}
        var bytes=Require(audio,"请先录音或选文件");
        var output=new WaveOutEvent();
        try{
            previewSource=new WaveFileReader(new MemoryStream(bytes));
            player=output;
            output.Init(previewSource);
            output.PlaybackStopped+=(s,e)=>{
                if(IsDisposed||Disposing||!IsHandleCreated)return;
                BeginInvoke((Action)(()=>{
                    if(player!=output)return;
                    StopPreview();
                    if(e.Exception!=null)status.Text=e.Exception.Message;
                }));
            };
            output.Play();
            previewVoiceButton.Text="■ 正在播放 · 停止";
            StylePrimary(previewVoiceButton);
        }catch{StopPreview();throw;}
        return Task.CompletedTask;
    }
    void StopPreview(){
        var output=player;player=null;
        if(output!=null){output.Stop();output.Dispose();}
        if(previewSource!=null){previewSource.Dispose();previewSource=null;}
        if(previewVoiceButton!=null&&!previewVoiceButton.IsDisposed){
            previewVoiceButton.Text="试听";
            StyleTint(previewVoiceButton);
        }
    }
    Task SaveAudio(){
        var bytes=Require(audio,"请先录音或选择文件");
        using(var dlg=new SaveFileDialog{Filter="WAV 语音|*.wav",FileName=(audioName??"课堂语音")+".wav"})
            if(dlg.ShowDialog(this)==DialogResult.OK)File.WriteAllBytes(dlg.FileName,bytes);
        return Task.CompletedTask;
    }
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
    async Task AddTask(){var kind=new[]{"read","text","photo","audio","readfeedback","feedback","photofeedback","audiofeedback"}[taskKind.SelectedIndex];var data=kind.StartsWith("photo")?Require(photo,"请先选图"):kind.StartsWith("audio")?Require(audio,"请先选择语音"):Utf(TextValue());
        if(due.Value<=DateTime.Now)throw new Exception("请选择未来的时间。");var dates=Occurrences();await RefreshPlan();
        var header=version+"|"+Guid.NewGuid().ToString("N").Substring(0,16)+"|"+dates[0]+"|"+hold.Value+"|"+(dates.Count>1?"~":"")+kind+"\n";
        if(dates.Count>1)header+=string.Join(",",dates.Skip(1))+"\n";
        await Api("addtask",Utf(header).Concat(data).ToArray());await RefreshPlan();status.Text="已保存 "+dates.Count+" 次任务。";}
    async Task ChangeTask(string cmd){var item=tasks.SelectedItem as Item;if(item==null)throw new Exception("请先选择任务。");if(cmd=="drop"&&MessageBox.Show(this,"取消 "+item.Name+"？","取消任务",MessageBoxButtons.YesNo)!=DialogResult.Yes)return;
        await Plan(cmd=="drop"?"drop|"+version+"|"+item.Id:"move|"+version+"|"+item.Id+"|"+cmd);await RefreshPlan();}
    sealed class InboxPhoto {
        public string Room, Title;
        public long Seq;
        public override string ToString(){return Title;}
    }
    async Task ChangeBoardMessaging(){
        if(localRoom)throw new InvalidOperationException("白板发件设置需要学校服务器账号。");
        EnsureRoom();
        var room=Selected(rooms);
        var current=await Api("messagepolicy",room:room);
        if(current!="allowed"&&current!="blocked")throw new IOException("服务器未返回白板发件状态。");
        bool block=current=="allowed";
        var action=block?"禁止发信息":"允许发信息";
        if(MessageBox.Show(this,room.Name+" · "+action+"？","白板发件设置",MessageBoxButtons.YesNo)!=DialogResult.Yes)return;
        string result=await Api("messagepolicy",Utf(block?"block":"allow"),room:room);
        if(result!=(block?"blocked":"allowed"))throw new IOException("服务器未确认白板发件设置。");
        status.Text=room.Name+" · 已"+action+"。";
    }
    sealed class ClassroomInbox {
        public Item Room;
        public readonly List<InboxPhoto> Photos=new List<InboxPhoto>();
        public readonly List<InboxMessage> Messages=new List<InboxMessage>();
        public readonly SortedDictionary<long,string> Received=new SortedDictionary<long,string>();
        public readonly SortedDictionary<long,string> Replies=new SortedDictionary<long,string>();
        public bool InboxFailed,HistoryFailed;

        public string ReplyText(){
            if(HistoryFailed)return "未能读取该班回复记录";
            return Replies.Count==0?"暂无回复":string.Join(Environment.NewLine+Environment.NewLine,Replies.Values.Reverse());
        }
        public string MessageText(){
            if(InboxFailed)return "未能读取该班消息";
            return Received.Count==0?"暂无消息或定时反馈":string.Join(Environment.NewLine+Environment.NewLine,Received.Values.Reverse());
        }
    }

    void AddInboxPage(){
        var inbox=new TabPage("白板消息"){BackColor=IosBg,Padding=new Padding(16,12,16,12)};
        var toolbar=new FlowLayoutPanel{Dock=DockStyle.Top,AutoSize=true,BackColor=IosCard,Padding=new Padding(12,8,12,8)};
        toolbar.Paint+=PaintSurface;
        var refresh=new PressButton{Text="刷新消息",AutoSize=true};StylePrimary(refresh);
        var summary=new Label{Text="白板消息与定时反馈",AutoSize=true,ForeColor=IosMuted,Margin=new Padding(8,10,8,6)};
        var classFilter=Choice();classFilter.Width=210;classFilter.Enabled=false;classFilter.AccessibleName="筛选白板消息班级";
        var allClasses=new Item{Id="",Name="所有班级"};
        var groups=new List<ClassroomInbox>();
        var body=new TextBox{Dock=DockStyle.Fill,ReadOnly=true,Multiline=true,ScrollBars=ScrollBars.Vertical,
            BackColor=IosCard,ForeColor=IosInk,AccessibleName="各教室的白板消息与定时反馈"};
        var stage=new Panel{Dock=DockStyle.Fill,Padding=new Padding(0,10,0,0),BackColor=IosBg};
        var photos=new FlowLayoutPanel{Dock=DockStyle.Bottom,AutoSize=true,Visible=false,Padding=new Padding(4,6,4,0)};
        var choice=Choice();choice.Width=320;choice.AccessibleName="收到的白板图片";
        var viewPhoto=new PressButton{Text="查看图片",AutoSize=true};StylePrimary(viewPhoto);
        var savePhoto=new PressButton{Text="保存原图",AutoSize=true};StyleTint(savePhoto);
        photos.Controls.Add(choice);photos.Controls.Add(viewPhoto);photos.Controls.Add(savePhoto);
        stage.Controls.Add(body);stage.Controls.Add(photos);
        Func<bool,Task> openPhoto=async preview=>{
            var selected=choice.SelectedItem as InboxPhoto;if(selected==null)return;
            var session=key;
            viewPhoto.Enabled=savePhoto.Enabled=false;
            try{
                var bytes=await ReadInboxPhoto(selected);
                if(IsDisposed||key!=session||tabs.SelectedTab!=inbox)return;
                if(classFilter.SelectedItem is Item current&&current.Id!=""&&current.Id!=selected.Room)return;
                if(preview)ShowInboxPhoto(selected,bytes);
                else SaveInboxPhoto(this,selected,bytes);
            }catch(Exception ex){
                if(!IsDisposed&&key==session)summary.Text=(preview?"无法查看图片：":"原图未能保存：")+ex.GetBaseException().Message;
            }finally{if(!savePhoto.IsDisposed)viewPhoto.Enabled=savePhoto.Enabled=true;}
        };
        viewPhoto.Click+=async(s,e)=>await openPhoto(true);
        savePhoto.Click+=async(s,e)=>await openPhoto(false);
        Add(toolbar,"班级",classFilter);
        toolbar.Controls.Add(refresh);
        ActionButton(toolbar,"当前控制教室发件设置",ChangeBoardMessaging);
        var recent=new List<InboxMessage>();
        var replyHistory="";
        var showHistory=new PressButton{Text="回复记录",AutoSize=true,Enabled=false};
        StyleTint(showHistory);toolbar.Controls.Add(showHistory);
        showHistory.Click+=(s,e)=>MessagePanel("回复记录",replyHistory,740,520);
        var reply=new PressButton{Text="回复白板消息",AutoSize=true,Enabled=false};
        StyleTint(reply);toolbar.Controls.Add(reply);
        toolbar.Controls.Add(summary);
        inbox.Controls.Add(stage);inbox.Controls.Add(toolbar);
        tabs.TabPages.Add(inbox);

        var gap=Environment.NewLine+Environment.NewLine;
        Action render=()=>{
            var filter=classFilter.SelectedItem as Item;
            var shown=groups.Where(group=>filter==null||filter.Id==""||group.Room.Id==filter.Id).ToArray();
            body.Text=shown.Length==0?"暂无授权班级":string.Join(gap+Environment.NewLine,
                shown.Select(group=>group.Room.Name+gap+group.MessageText()+gap+"回复记录"+Environment.NewLine+group.ReplyText()));
            replyHistory=string.Join(gap+Environment.NewLine,shown.Select(group=>group.Room.Name+gap+group.ReplyText()));
            showHistory.Enabled=shown.Length>0;
            recent.Clear();
            recent.AddRange(shown.SelectMany(group=>group.Messages.OrderByDescending(entry=>entry.Seq)));
            reply.Enabled=recent.Count>0;
            var oldPhoto=choice.SelectedItem as InboxPhoto;
            choice.Items.Clear();
            choice.Items.AddRange(shown.SelectMany(group=>group.Photos.OrderByDescending(photo=>photo.Seq)).ToArray());
            photos.Visible=choice.Items.Count>0;
            if(photos.Visible){
                var match=choice.Items.Cast<InboxPhoto>().FirstOrDefault(photo=>oldPhoto!=null&&photo.Room==oldPhoto.Room&&photo.Seq==oldPhoto.Seq);
                choice.SelectedItem=match??choice.Items[0];
            }
        };
        bool refilling=false;
        classFilter.SelectedIndexChanged+=(s,e)=>{if(!refilling)render();};
        Action clear=()=>{
            groups.Clear();
            classFilter.Items.Clear();classFilter.Enabled=false;
            body.Clear();choice.Items.Clear();photos.Visible=false;recent.Clear();
            reply.Enabled=showHistory.Enabled=false;replyHistory="";
        };

        Func<Task> load=async()=>{
            if(localRoom||key.Length==0){
                clear();
                summary.Text="请先在「账号连接」登录学校服务器。";
                return;
            }
            if(!refresh.Enabled)return;
            var session=key;
            refresh.Enabled=false;
            summary.Text="正在读取各班消息…";
            try{
                var content=await ReadInbox(session);
                if(IsDisposed||key!=session)return;
                var previous=classFilter.SelectedItem as Item;
                groups=content;
                refilling=true;
                try{
                    classFilter.Items.Clear();
                    classFilter.Items.Add(allClasses);
                    classFilter.Items.AddRange(groups.Select(group=>group.Room).ToArray());
                    classFilter.SelectedItem=groups.Select(group=>group.Room).FirstOrDefault(item=>item.Id==previous?.Id)??allClasses;
                    classFilter.Enabled=groups.Count>0;
                }finally{refilling=false;}
                render();
                summary.Text="白板消息与定时反馈";
            }catch(Exception ex){
                if(!IsDisposed&&key==session){clear();summary.Text="未能读取消息："+ex.GetBaseException().Message;}
            }finally{
                if(!refresh.IsDisposed)refresh.Enabled=true;
            }
        };
        reply.Click+=(s,e)=>{if(recent.Count>0)ReplyPanel("回复白板消息",recent,load);};
        refresh.Click+=async(s,e)=>await load();
        tabs.SelectedIndexChanged+=async(s,e)=>{
            if(key.Length==0)clear();
            if(tabs.SelectedTab==inbox)await load();
        };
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
                    var stamp=DateTimeOffset.FromUnixTimeSeconds(time).LocalDateTime;
                    group.Received[seq]=stamp+Environment.NewLine+record[2];
                    group.Messages.Add(new InboxMessage{Room=classroom,Seq=seq,Body=record[2]});
                    if(record.Length==4&&record[3]=="image")
                        group.Photos.Add(new InboxPhoto{Room=classroom.Id,Seq=seq,Title=classroom.Name+" · "+stamp});
                }
            }catch(Exception){group.InboxFailed=true;}
            if(key!=session||IsDisposed)break;
            try{
                var raw=await Api("replyhistory",room:classroom);
                foreach(var row in raw.Split('\n')){
                    var record=row.Split(new[]{'\t'},5);
                    if(record.Length!=5||!long.TryParse(record[0],out var seq)||!long.TryParse(record[2],out var time))continue;
                    if(record[3]!="window"&&record[3]!="display")continue;
                    var destination=record[3]=="display"?"全屏展示":"白板发消息窗口";
                    group.Replies[seq]=DateTimeOffset.FromUnixTimeSeconds(time).LocalDateTime
                        +" · "+destination+" · 原消息 #"+record[1]+Environment.NewLine+record[4];
                }
            }catch(Exception){group.HistoryFailed=true;}
        }
        return groups;
    }
    async Task Receipts(){
        var room=Selected(rooms);var session=key;
        string raw;
        try{raw=localRoom?await Api("plan",Utf("receipts2"),room:room):await Api("receiptdetails",room:room);}
        catch(ApiException ex) when(ex.Code==400||ex.Code==404){raw=await Api("plan",Utf("receipts"),room:room);}
        if(key!=session||rooms.SelectedItem!=room||IsDisposed)return;
        var rows=raw.TrimEnd('\r','\n').Split('\n');
        if(rows.Length==0||!new[]{"H1|0","H1|1","H2|0","H2|1"}.Contains(rows[0]))throw new IOException("白板返回的记录无效。");
        bool detailed=rows[0].StartsWith("H2|",StringComparison.Ordinal);
        var result=new List<string>{room.Name};
        if(rows[0].EndsWith("|1",StringComparison.Ordinal))result.Add("白板暂时无法将记录写入磁盘。");
        if(!detailed)result.Add("当前白板或服务器提供旧版记录，文字仅保留摘要。");
        var records=rows.Skip(1).Select(row=>FormatPlaybackRecord(row,detailed)).Where(row=>row!=null).ToList();
        if(records.Count!=rows.Length-1)result.Add("部分播放记录无法读取。");
        result.AddRange(records.Count==0?new[]{"暂无播放记录。"}:(IEnumerable<string>)records);
        history.Text=string.Join(Environment.NewLine+Environment.NewLine,result);
        history.SelectionStart=0;
        history.ScrollToCaret();
    }

    static string FormatPlaybackRecord(string row,bool detailed){
        var f=row.TrimEnd('\r').Split('|');
        if(f.Length!=(detailed?12:7)||!uint.TryParse(f[0],out var serial)||!uint.TryParse(f[1],out var begin)
            ||!uint.TryParse(f[2],out var end)||!int.TryParse(f[3],out var state)||state<1||state>5)return null;
        string kind;
        switch(f[4]){
            case "read":kind="文字朗读";break;
            case "audio":kind="语音播放";break;
            case "text":kind="文字展示";break;
            case "photo":kind="图片展示";break;
            default:return null;
        }
        var display=f[4]=="text"||f[4]=="photo";
        var states=new[]{"","播放中",display?"已展示":"已完整播放","已中断","结束情况未知","播放失败"};
        var styles=new[]{"","保留画面朗读","配图讲解","插播朗读"};
        if(detailed&&int.TryParse(f[6],out var style)&&style>0&&style<styles.Length)kind=styles[style];
        var lines=new List<string>{
            "#"+serial+" · "+(f[5]==""?"即时":"定时")+" · "+kind+" · "+states[state],
            (display?"展示 ":"开始 ")+DateTimeOffset.FromUnixTimeSeconds(begin).LocalDateTime
        };
        if(!display&&end>0)lines.Add("结束 "+DateTimeOffset.FromUnixTimeSeconds(end).LocalDateTime);
        if(f[5]!="")lines.Add("任务编号 "+f[5]);
        string content=f[6];
        if(detailed){
            try{content=Encoding.UTF8.GetString(Convert.FromBase64String(f[11]));}catch(FormatException){return null;}
            if(uint.TryParse(f[7],out var count)&&count>0)lines.Add("设定播放 "+count+" 遍");
            if(uint.TryParse(f[8],out var ms)&&ms>0)lines.Add("单遍时长 "+(ms/1000.0).ToString("F1")+" 秒");
            switch(f[9]){
                case "1":lines.Add("原因：语音合成失败");break;
                case "2":lines.Add("原因：音频输出失败");break;
                case "3":lines.Add("原因：音频解码失败");break;
            }
            if(f[10]=="1"&&content.Length>0)lines.Add("旧版文字摘要");
        }
        if(content.Length>0)lines.Add(content.Replace("\r\n","\n").Replace("\n",Environment.NewLine));
        return string.Join(Environment.NewLine,lines);
    }
}
