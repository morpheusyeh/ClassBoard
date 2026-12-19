// 工作台主窗体由多个 partial 文件组成。异步操作返回时应核对当前会话、教室以及控件是否已释放。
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
        // .NET Framework 同主机默认连接数较低，给预览、监听、收件和操控留出并行通道。
        ServicePointManager.DefaultConnectionLimit=Math.Max(12,ServicePointManager.DefaultConnectionLimit);
        ServicePointManager.Expect100Continue=false;
        ServicePointManager.UseNagleAlgorithm=false;
        ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
        Application.EnableVisualStyles(); Application.SetCompatibleTextRenderingDefault(false);
        using(var typography=new WorkspaceTypography())Application.Run(new Teacher());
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
    enum NoticeTone { Progress, Success, Error }
    Color NoticeColor(NoticeTone tone){
        if(SystemInformation.HighContrast)return SystemColors.WindowText;
        switch(tone){
            case NoticeTone.Success:return darkMode?Color.FromArgb(145,224,183):IosGreen;
            case NoticeTone.Error:return darkMode?Color.FromArgb(255,172,174):Color.FromArgb(167,37,42);
            default:return darkMode?Color.FromArgb(154,200,255):IosBlue;
        }
    }
    void SetNotice(Label label,string text,NoticeTone tone){
        label.Tag=tone;
        label.ForeColor=NoticeColor(tone);
        label.Text=text;
    }
    public Teacher() {
        Text="课堂白板 · Windows 教师工作台 "+Assembly.GetExecutingAssembly().GetName().Version.ToString(3); Font=new Font(WorkspaceTypography.Family,9.75f); BackColor=IosBg; ForeColor=IosInk;
        MinimumSize=new Size(860,580); Size=new Size(1160,790); StartPosition=FormStartPosition.CenterScreen;
        status.BackColor=Color.White;status.ForeColor=IosMuted;status.Height=44;status.Padding=new Padding(16,10,16,8);
        feedbackLine.BackColor=IosBlueSoft;feedbackLine.ForeColor=IosInk;
        login.Dock=DockStyle.None;login.AutoSize=true;login.Padding=new Padding(0);
        host.Width=360;user.Width=password.Width=260;
        try { if(File.Exists(saved))host.Text=File.ReadAllText(saved); }catch(IOException){}
        // 顶部栏在 TableLayoutPanel 中使用 DockStyle.Fill 随宽自适应，移除「退出账号」至「设置 → 账户管理」避免右上角拥挤截断。
        top.BackColor=IosCard;top.WrapContents=true;top.AutoSize=true;top.AutoSizeMode=AutoSizeMode.GrowAndShrink;
        top.MinimumSize=new Size(0,54);top.Padding=new Padding(14,8,12,7);top.Dock=DockStyle.Fill;top.Paint+=PaintSurface;
        rooms.Width=186;Add(top,"当前教室",rooms);
        var topBoard=PreviewButton(top,"全屏看白板");StylePrimary(topBoard);
        var topCall=new PressButton{Text="实时通话",AutoSize=true};StyleGreen(topCall);topCall.Click+=(s,e)=>SelectPage("实时通话");top.Controls.Add(topCall);
        var topState=ActionButton(top,"刷新状态",async()=>{status.Text=State(await Api("status"));});StyleTint(topState);
        var topPortal=new PressButton{Text="教师管理台",AutoSize=true};StyleNeutral(topPortal);topPortal.Click+=(s,e)=>OpenTeacherPortal();top.Controls.Add(topPortal);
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
        ActionButton(imageRow,"左旋",()=>RotateLocalPhoto(false));
        ActionButton(imageRow,"右旋",()=>RotateLocalPhoto(true));
        var sendPic=ActionButton(imageRow,"发送到白板",()=>Send("photo",Require(photo,"请先选图")));StylePrimary(sendPic);
        var zoomRow=Row();picCard.Controls.Add(zoomRow);
        ActionButton(zoomRow,"放大",()=>Scene("+"));ActionButton(zoomRow,"缩小",()=>Scene("-"));ActionButton(zoomRow,"适应屏幕",()=>Scene("="));
        ActionButton(zoomRow,"左旋白板",()=>Scene("L"));ActionButton(zoomRow,"右旋白板",()=>Scene("R"));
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
        ActionButton(logCard,"清空播放记录",async ()=>{
            var room=Selected(rooms);
            if(room!=logRoom||key!=logSession||latestLog==0){status.Text="请先读取最近播放记录。";return;}
            if(MessageBox.Show(this,"清空 "+room.Name+" 白板全部播放记录？此操作影响所有教师。","清空播放记录",MessageBoxButtons.YesNo,MessageBoxIcon.Warning,MessageBoxDefaultButton.Button2)!=DialogResult.Yes)return;
            await Api("plan",Utf("clearlogs|"+latestLog),room:room);
            await Receipts();
        });
        logCard.Controls.Add(history);
        moreLogs=ActionButton(logCard,"…",()=>ReadLogs(true));
        moreLogs.AccessibleName="加载更早的播放记录";
        foldLogs=ActionButton(logCard,"收起",()=>{
            if(!loadingLogs&&logRoom==rooms.SelectedItem&&logSession==key)ShowLogs(30);
            return Task.CompletedTask;
        });
        moreLogs.Visible=foldLogs.Visible=false;

        var appSettings=Page("设置","管理已登录账号与名下教室（同步服务端），调整界面皮肤与字号，并查看版本状态");
        var accountCard=Card(appSettings,"账户管理");
        var acctUserLabel=new Label{AutoSize=true,Text="未登录学校教师账号",ForeColor=IosInk,Font=new Font(WorkspaceTypography.Family,10f,FontStyle.Bold),Margin=new Padding(0,2,0,3)};
        var acctOriginLabel=new Label{AutoSize=true,Text="服务器：未连接",ForeColor=IosMuted,Margin=new Padding(0,0,0,8)};
        accountCard.Controls.Add(acctUserLabel);accountCard.Controls.Add(acctOriginLabel);
        var acctTopRow=Row();accountCard.Controls.Add(acctTopRow);
        var ownedRoomIds=new HashSet<string>(StringComparer.Ordinal);
        var acctRoomsList=new ListBox{Width=500,Height=126,BorderStyle=BorderStyle.FixedSingle,Margin=new Padding(0,4,0,6)};
        Button acctCreateBtn=null,acctSignOutBtn=null,acctRefreshBtn=null,acctRenameBtn=null,acctPassBtn=null,acctDeleteBtn=null;
        Action syncAccountListUi=()=>{};
        // 刷新设置页「账户管理」卡片：读取当前账号归属教室（旧服务端返回 404 时自动降级为仅本机别名/隐藏），并保持当前选中班级不变。
        Func<bool,Task> refreshAccountPanel=async fetchRemote=>{
            bool schoolSigned=!localRoom&&origin!=null&&key.Length>0;
            bool anySigned=key.Length>0;
            if(schoolSigned){
                if(string.IsNullOrEmpty(loginOwner)&&fetchRemote){
                    try{var who=(await Post("/account/who",new ByteArrayContent(EmptyRequest))).Trim();if(!string.IsNullOrEmpty(who))loginOwner=who;}catch{}
                }
                acctUserLabel.Text="已登录账号："+(string.IsNullOrEmpty(loginOwner)?"（教师账号）":loginOwner);
                acctOriginLabel.Text="学校服务器："+origin.AbsoluteUri;
            }else if(localRoom&&origin!=null&&key.Length>0){
                acctUserLabel.Text="当前模式：局域网直连白板";
                acctOriginLabel.Text="白板地址："+origin.AbsoluteUri;
            }else{
                acctUserLabel.Text="未登录学校教师账号";
                acctOriginLabel.Text="服务器：未连接";
            }
            if(acctCreateBtn!=null)acctCreateBtn.Enabled=schoolSigned;
            if(acctRefreshBtn!=null)acctRefreshBtn.Enabled=schoolSigned;
            if(acctSignOutBtn!=null)acctSignOutBtn.Enabled=anySigned;
            if(schoolSigned&&fetchRemote){
                try{
                    var raw=await Post("/account/owned-rooms",new ByteArrayContent(EmptyRequest));
                    ownedRoomIds.Clear();
                    foreach(var row in raw.Split('\n')){
                        var p=row.TrimEnd('\r').Split('\t');
                        if(p.Length>=1&&Regex.IsMatch(p[0],"^[a-z0-9][a-z0-9-]{0,30}$"))ownedRoomIds.Add(p[0]);
                    }
                }catch(ApiException ex) when(ex.Code==404){ownedRoomIds.Clear();}
                catch{}
            }else if(!schoolSigned){ownedRoomIds.Clear();}
            syncAccountListUi();
        };
        syncAccountListUi=()=>{
            var prevSel=acctRoomsList.SelectedItem as Item;
            var activeItem=rooms.SelectedItem as Item;
            acctRoomsList.BeginUpdate();
            acctRoomsList.Items.Clear();
            foreach(Item it in rooms.Items){
                string tag="";
                if(activeItem!=null&&activeItem.Id==it.Id)tag+=" [当前选中]";
                if(localRoom)tag+=" [LAN]";
                else if(ownedRoomIds.Contains(it.Id))tag+=" [同步服务端]";
                acctRoomsList.Items.Add(new Item{Id=it.Id,Name=it.Name+tag});
            }
            if(acctRoomsList.Items.Count>0){
                int idx=0;
                if(prevSel!=null){
                    for(int i=0;i<acctRoomsList.Items.Count;i++)if(((Item)acctRoomsList.Items[i]).Id==prevSel.Id){idx=i;break;}
                }else if(activeItem!=null){
                    for(int i=0;i<acctRoomsList.Items.Count;i++)if(((Item)acctRoomsList.Items[i]).Id==activeItem.Id){idx=i;break;}
                }
                acctRoomsList.SelectedIndex=idx;
            }
            acctRoomsList.EndUpdate();
            bool hasItem=acctRoomsList.SelectedItem is Item;
            bool isOwned=hasItem&&!localRoom&&ownedRoomIds.Contains(((Item)acctRoomsList.SelectedItem).Id);
            if(acctRenameBtn!=null)acctRenameBtn.Enabled=hasItem;
            if(acctPassBtn!=null)acctPassBtn.Enabled=isOwned;
            if(acctDeleteBtn!=null)acctDeleteBtn.Enabled=hasItem&&!localRoom;
        };
        acctRoomsList.SelectedIndexChanged+=(s,e)=>{
            bool hasItem=acctRoomsList.SelectedItem is Item;
            bool isOwned=hasItem&&!localRoom&&ownedRoomIds.Contains(((Item)acctRoomsList.SelectedItem).Id);
            if(acctRenameBtn!=null)acctRenameBtn.Enabled=hasItem;
            if(acctPassBtn!=null)acctPassBtn.Enabled=isOwned;
            if(acctDeleteBtn!=null)acctDeleteBtn.Enabled=hasItem&&!localRoom;
        };
        acctCreateBtn=ActionButton(acctTopRow,"新增学校教室",async()=>{
            if(localRoom||origin==null||key.Length==0)throw new Exception("请先登录学校教师账号。");
            string newId="",newLabel="",newPw="";
            using(var dlg=new Form{Text="新增学校教室（同步服务端）",Width=440,Height=260,FormBorderStyle=FormBorderStyle.FixedDialog,StartPosition=FormStartPosition.CenterParent,MaximizeBox=false,MinimizeBox=false}){
                var l1=new Label{Left=18,Top=14,Width=390,Text="教室编号（1–31 位小写字母、数字或连字符，如 g7-01）："};
                var t1=new TextBox{Left=18,Top=36,Width=386};
                var l2=new Label{Left=18,Top=68,Width=390,Text="教室名称（如 初一1班）："};
                var t2=new TextBox{Left=18,Top=90,Width=386};
                var l3=new Label{Left=18,Top=122,Width=390,Text="白板登录密码（至少 10 位）："};
                var t3=new TextBox{Left=18,Top=144,Width=386,UseSystemPasswordChar=true};
                var ok=new Button{Text="创建并同步",Left=224,Top=182,Width=92,DialogResult=DialogResult.OK};
                var cancel=new Button{Text="取消",Left=324,Top=182,Width=80,DialogResult=DialogResult.Cancel};
                dlg.Controls.AddRange(new Control[]{l1,t1,l2,t2,l3,t3,ok,cancel});dlg.AcceptButton=ok;dlg.CancelButton=cancel;
                if(dlg.ShowDialog(this)!=DialogResult.OK)return;
                newId=t1.Text.Trim().ToLowerInvariant();newLabel=t2.Text.Trim();newPw=t3.Text;
            }
            if(!Regex.IsMatch(newId,"^[a-z0-9][a-z0-9-]{0,30}$"))throw new Exception("教室编号需为 1–31 位小写字母、数字或连字符。");
            if(newLabel.Length==0)throw new Exception("请输入教室名称。");
            if(new System.Globalization.StringInfo(newPw).LengthInTextElements<10||Encoding.UTF8.GetByteCount(newPw)>128)throw new Exception("白板登录密码至少 10 位且不超过 128 字节。");
            await Post("/account/create-room",new FormUrlEncodedContent(new Dictionary<string,string>{{"id",newId},{"label",newLabel},{"password",newPw}}));
            await ReadRooms();
            await refreshAccountPanel(true);
            SetNotice(status,"已创建并同步教室："+newLabel+"（"+newId+"），当前选中班级保持不变。",NoticeTone.Success);
        });StylePrimary(acctCreateBtn);
        var acctLanBtn=ActionButton(acctTopRow,"添加局域网教室",async()=>{
            string rawAddr="",rawPin="";
            using(var dlg=new Form{Text="添加局域网教室（HTTP :18765）",Width=440,Height=210,FormBorderStyle=FormBorderStyle.FixedDialog,StartPosition=FormStartPosition.CenterParent,MaximizeBox=false,MinimizeBox=false}){
                var l1=new Label{Left=18,Top=14,Width=390,Text="局域网白板地址（如 http://192.168.1.100:18765）："};
                var t1=new TextBox{Left=18,Top=36,Width=386,Text=localRoom&&origin!=null?origin.AbsoluteUri:"http://"};
                var l2=new Label{Left=18,Top=68,Width=390,Text="8 位配对码："};
                var t2=new TextBox{Left=18,Top=90,Width=200,MaxLength=8,UseSystemPasswordChar=true};
                var ok=new Button{Text="配对并连接",Left=224,Top=130,Width=92,DialogResult=DialogResult.OK};
                var cancel=new Button{Text="取消",Left=324,Top=130,Width=80,DialogResult=DialogResult.Cancel};
                dlg.Controls.AddRange(new Control[]{l1,t1,l2,t2,ok,cancel});dlg.AcceptButton=ok;dlg.CancelButton=cancel;
                if(dlg.ShowDialog(this)!=DialogResult.OK)return;
                rawAddr=t1.Text.Trim();rawPin=t2.Text.Trim();
            }
            if(!rawAddr.Contains("://"))rawAddr="http://"+rawAddr;
            if(!rawAddr.Contains(":18765"))rawAddr=rawAddr.TrimEnd('/')+":18765";
            var uri=LocalAddress(rawAddr);
            if(!Regex.IsMatch(rawPin,"^[0-9]{8}$"))throw new Exception("请输入白板上的 8 位配对码。");
            if(key.Length>0){
                if(MessageBox.Show(this,"切换到局域网直连将先退出当前连接，是否继续？","添加局域网教室",MessageBoxButtons.YesNo)!=DialogResult.Yes)return;
                SignOutAccount(false);
            }
            host.Text=uri.GetLeftPart(UriPartial.Authority);pin.Text=rawPin;
            await Pair();
            await refreshAccountPanel(false);
            SetNotice(status,"已配对并连接局域网白板："+uri.Host,NoticeTone.Success);
        });StyleTint(acctLanBtn);
        acctRefreshBtn=ActionButton(acctTopRow,"刷新班级列表",async()=>{
            await ReadRooms();
            await refreshAccountPanel(true);
            SetNotice(status,"已刷新班级列表，当前选中班级保持不变。",NoticeTone.Success);
        });StyleNeutral(acctRefreshBtn);
        acctSignOutBtn=ActionButton(acctTopRow,"退出登录",()=>{
            if(MessageBox.Show(this,"确认退出当前登录账号？","退出登录",MessageBoxButtons.YesNo,MessageBoxIcon.Question)!=DialogResult.Yes)return Task.CompletedTask;
            SignOutAccount(true);
            return Task.CompletedTask;
        });StyleDanger(acctSignOutBtn);
        accountCard.Controls.Add(new Label{AutoSize=true,Text="管理中的班级（本人创建的学校教室修改将直接同步到服务端）",ForeColor=IosMuted,Margin=new Padding(0,8,0,2)});
        accountCard.Controls.Add(acctRoomsList);
        var acctRoomRow=Row();accountCard.Controls.Add(acctRoomRow);
        acctRenameBtn=ActionButton(acctRoomRow,"重命名教室",async()=>{
            var sel=acctRoomsList.SelectedItem as Item;
            if(sel==null)throw new Exception("请先在上方列表中选择教室。");
            bool isOwned=!localRoom&&ownedRoomIds.Contains(sel.Id);
            string newName="";
            using(var dlg=new Form{Text=isOwned?"重命名教室（同步服务端）":"设置本机别名",Width=420,Height=175,FormBorderStyle=FormBorderStyle.FixedDialog,StartPosition=FormStartPosition.CenterParent,MaximizeBox=false,MinimizeBox=false}){
                var l1=new Label{Left=18,Top=16,Width=370,Text=isOwned?"新的教室名称（同步到服务端）：":"本机显示别名（留空恢复原名）："};
                var t1=new TextBox{Left=18,Top=42,Width=366};
                var ok=new Button{Text="保存",Left=212,Top=86,Width=84,DialogResult=DialogResult.OK};
                var cancel=new Button{Text="取消",Left=304,Top=86,Width=80,DialogResult=DialogResult.Cancel};
                dlg.Controls.AddRange(new Control[]{l1,t1,ok,cancel});dlg.AcceptButton=ok;dlg.CancelButton=cancel;
                if(dlg.ShowDialog(this)!=DialogResult.OK)return;
                newName=t1.Text.Trim();
            }
            if(isOwned){
                if(newName.Length==0)throw new Exception("请输入新的教室名称。");
                await Post("/account/rename-room",new FormUrlEncodedContent(new Dictionary<string,string>{{"id",sel.Id},{"label",newName}}));
                var aliasPath=Entry(sel.Id,".alias");if(File.Exists(aliasPath))File.Delete(aliasPath);
                await ReadRooms();
                await refreshAccountPanel(false);
                SetNotice(status,"教室名称已同步到服务端。",NoticeTone.Success);
            }else{
                var aliasPath=Entry(sel.Id,".alias");
                if(newName.Length==0){if(File.Exists(aliasPath))File.Delete(aliasPath);}
                else Atomic(aliasPath,Utf(newName));
                if(!localRoom)await ReadRooms();else ApplyAliases();
                await refreshAccountPanel(false);
                SetNotice(status,"本机别名已更新。",NoticeTone.Success);
            }
        });StyleNeutral(acctRenameBtn);
        acctPassBtn=ActionButton(acctRoomRow,"重置白板密码",async()=>{
            var sel=acctRoomsList.SelectedItem as Item;
            if(sel==null||localRoom||!ownedRoomIds.Contains(sel.Id))throw new Exception("仅本人创建的学校教室可重置白板登录密码。");
            string newPw="";
            using(var dlg=new Form{Text="重置白板登录密码（同步服务端）",Width=420,Height=175,FormBorderStyle=FormBorderStyle.FixedDialog,StartPosition=FormStartPosition.CenterParent,MaximizeBox=false,MinimizeBox=false}){
                var l1=new Label{Left=18,Top=16,Width=370,Text="为教室「"+sel.Id+"」设置新的白板登录密码（至少 10 位）："};
                var t1=new TextBox{Left=18,Top=42,Width=366,UseSystemPasswordChar=true};
                var ok=new Button{Text="保存",Left=212,Top=86,Width=84,DialogResult=DialogResult.OK};
                var cancel=new Button{Text="取消",Left=304,Top=86,Width=80,DialogResult=DialogResult.Cancel};
                dlg.Controls.AddRange(new Control[]{l1,t1,ok,cancel});dlg.AcceptButton=ok;dlg.CancelButton=cancel;
                if(dlg.ShowDialog(this)!=DialogResult.OK)return;
                newPw=t1.Text;
            }
            if(new System.Globalization.StringInfo(newPw).LengthInTextElements<10||Encoding.UTF8.GetByteCount(newPw)>128)throw new Exception("白板登录密码至少 10 位且不超过 128 字节。");
            await Post("/account/board-password",new FormUrlEncodedContent(new Dictionary<string,string>{{"id",sel.Id},{"password",newPw}}));
            SetNotice(status,"白板登录密码已更新，该教室白板需重新登录。",NoticeTone.Success);
        });StyleTint(acctPassBtn);
        acctDeleteBtn=ActionButton(acctRoomRow,"删除 / 移除教室",async()=>{
            var sel=acctRoomsList.SelectedItem as Item;
            if(sel==null)throw new Exception("请先在上方列表中选择教室。");
            if(localRoom)throw new Exception("局域网教室请点击「退出登录」断开。");
            bool isOwned=ownedRoomIds.Contains(sel.Id);
            if(isOwned){
                if(MessageBox.Show(this,"将从服务端永久删除教室「"+sel.Id+"」及其白板账号，确定继续？","删除教室（同步服务端）",MessageBoxButtons.YesNo,MessageBoxIcon.Warning,MessageBoxDefaultButton.Button2)!=DialogResult.Yes)return;
                await Post("/account/delete-room",new FormUrlEncodedContent(new Dictionary<string,string>{{"id",sel.Id}}));
                var aliasPath=Entry(sel.Id,".alias");if(File.Exists(aliasPath))File.Delete(aliasPath);
                var hiddenPath=Entry(sel.Id,".hidden");if(File.Exists(hiddenPath))File.Delete(hiddenPath);
                await ReadRooms();
                await refreshAccountPanel(true);
                SetNotice(status,"已从服务端删除教室："+sel.Id,NoticeTone.Success);
            }else{
                if(rooms.Items.Count<=1)throw new Exception("仅剩一个教室，如需清除请点击「退出登录」。");
                if(MessageBox.Show(this,"仅从本机列表移除「"+sel.Id+"」，不会删除服务端教室，继续？","移除教室",MessageBoxButtons.YesNo)!=DialogResult.Yes)return;
                Atomic(Entry(sel.Id,".hidden"),new byte[0]);
                await ReadRooms();
                await refreshAccountPanel(false);
                SetNotice(status,"已从本机列表移除教室："+sel.Id,NoticeTone.Success);
            }
        });StyleDanger(acctDeleteBtn);
        var appearanceCard=Card(appSettings,"外观与字体");
        var aboutCard=Card(appSettings,"关于课堂白板");
        var teacherVerText="v"+Assembly.GetExecutingAssembly().GetName().Version.ToString(3);
        var aboutTeacherVer=new Label{AutoSize=true,Text="教师端版本："+teacherVerText,ForeColor=IosInk,Margin=new Padding(0,2,0,4)};
        var aboutServerVer=new Label{AutoSize=true,Text="服务端版本：未连接",ForeColor=IosInk,Margin=new Padding(0,2,0,4)};
        var aboutBoardVer=new Label{AutoSize=true,Text="白板端版本：未选择教室",ForeColor=IosInk,Margin=new Padding(0,2,0,8)};
        aboutCard.Controls.Add(aboutTeacherVer);aboutCard.Controls.Add(aboutServerVer);aboutCard.Controls.Add(aboutBoardVer);
        // 异步查询服务端与当前教室白板的在线状态和版本；旧服务端返回 404 或网络异常时降级提示，不阻塞界面。
        Func<Task> refreshAbout=async()=>{
            aboutServerVer.Text=localRoom?"服务端版本：局域网直连":origin==null?"服务端版本：未连接":"服务端版本：查询中…";
            aboutBoardVer.Text=rooms.SelectedItem==null?"白板端版本：未选择教室":"白板端版本：查询中…";
            if(!localRoom&&origin!=null){
                try{
                    using(var r=await http.GetAsync(new Uri(origin,"/version"))){
                        var v=(await r.Content.ReadAsStringAsync()).Trim();
                        aboutServerVer.Text=r.IsSuccessStatusCode&&v!=""?"服务端：在线 · v"+v:"服务端：在线 · 版本未知";
                    }
                }catch{aboutServerVer.Text="服务端：离线或无法连接";}
            }
            if(rooms.SelectedItem is Item curRoom&&key!=""){
                try{
                    var bv=(await Api("boardversion",room:curRoom)).Trim();
                    aboutBoardVer.Text="白板端（"+curRoom.Name+"）："+(bv=="offline"?"离线":bv=="unknown"||bv==""?"在线 · 旧版白板（未上报）":"在线 · v"+bv);
                }catch{
                    // 旧版服务端没有 boardversion：退回 status 只判断在线状态。
                    try{
                        var st=(await Api("status",room:curRoom)).Split('|')[0];
                        aboutBoardVer.Text="白板端（"+curRoom.Name+"）："+(st=="offline"?"离线":"在线 · 版本未知");
                    }catch{aboutBoardVer.Text="白板端（"+curRoom.Name+"）：状态获取失败";}
                }
            }
        };
        var aboutRow=Row();aboutCard.Controls.Add(aboutRow);
        var aboutRefreshBtn=ActionButton(aboutRow,"刷新版本信息",refreshAbout);StyleTint(aboutRefreshBtn);
        var aboutUpBtn=ActionButton(aboutRow,"检查教师端更新",UpdateTeacher);StylePrimary(aboutUpBtn);

        var account=Page("账号连接","登录学校 HTTPS 服务器或使用局域网配对码直连教室");
        var loginCard=Card(account,"学校服务器账号登录");
        loginCard.Controls.Add(login);
        Add(login,"学校 HTTPS 地址（含端口）",host);Add(login,"教师账号",user);Add(login,"密码",password);
        var loginRow=Row();login.Controls.Add(loginRow);
        var loginBtn=ActionButton(loginRow,"登录并读取教室",Login);StylePrimary(loginBtn);
        var regBtn=ActionButton(loginRow,"注册教师账号",RegisterTeacher);StyleTint(regBtn);
        var portalBtn=new PressButton{Text="打开教师管理台",AutoSize=true};StyleNeutral(portalBtn);portalBtn.Click+=(s,e)=>OpenTeacherPortal();loginRow.Controls.Add(portalBtn);

        AddWorkspacePages(plan,loginCard);
        var localCard=Card(account,"局域网配对直连");
        InitConnections(localCard);

        var bottom=Row();bottom.BackColor=Color.White;bottom.Dock=DockStyle.Bottom;bottom.Height=50;bottom.Padding=new Padding(16,7,16,7);
        var stopShowBtn=ActionButton(bottom,"停止播放并退出展示",async()=>{await Api("hide");status.Text="白板已确认退出展示。";});StyleDanger(stopShowBtn);
        var sidebar=workspaceSidebar=BuildSidebar();
        var layout=workspaceLayout=new TableLayoutPanel{Dock=DockStyle.Fill,ColumnCount=2,RowCount=4,BackColor=IosBg,Margin=Padding.Empty,Padding=new Padding(10,10,10,6)};
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute,216));layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,100));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));layout.RowStyles.Add(new RowStyle(SizeType.Percent,100));layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        top.Margin=new Padding(2,0,0,6);tabs.Margin=new Padding(2,0,0,0);bottom.Margin=new Padding(2,4,0,0);status.Margin=new Padding(0,4,0,0);
        bottom.Paint+=PaintSurface;
        layout.Controls.Add(sidebar,0,0);layout.SetRowSpan(sidebar,3);
        layout.Controls.Add(top,1,0);layout.Controls.Add(tabs,1,1);
        tabs.Appearance=TabAppearance.FlatButtons;tabs.SizeMode=TabSizeMode.Fixed;tabs.ItemSize=new Size(1,1);
        layout.Controls.Add(bottom,1,2);layout.Controls.Add(status,0,3);layout.SetColumnSpan(status,2);Controls.Add(layout);stopPanel=bottom;
        Resize+=(s,e)=>{if(WindowState==FormWindowState.Minimized)CancelStream();};
        FormClosing+=(s,e)=>{if(streaming){e.Cancel=true;closeAfterCall=true;CancelStream();}else if(rtcActive){StopEmbeddedWebRtc();}};
        tabs.SelectedIndexChanged+=(s,e)=>{if(tabs.SelectedTab!=voice.Parent)StopPreview();if(tabs.SelectedTab==appSettings.Parent)BeginInvoke((Action)(()=>{var _=refreshAbout();var __=refreshAccountPanel(true);}));};
        rooms.SelectedIndexChanged+=(s,e)=>{if(tabs.SelectedTab==appSettings.Parent)BeginInvoke((Action)(()=>{var _=refreshAbout();var __=refreshAccountPanel(false);}));};
        FormClosed+=(s,e)=>StopPreview();
        Shown+=async(s,e)=>{await ResumeLogin();};
        InitTeacherOptions(duration,ask,speak,first,second);
        ShowLogin(true);InitAppearance(appearanceCard);
    }
    static FlowLayoutPanel Column(){return new WorkspaceFlow{FlowDirection=FlowDirection.TopDown,WrapContents=false,AutoScroll=true,Padding=new Padding(16)};}
    static FlowLayoutPanel Row(){return new FlowLayoutPanel{AutoSize=true,WrapContents=true,Padding=new Padding(0,4,0,4),Margin=new Padding(0,2,0,2)};}
    static FlowLayoutPanel Card(Control parent,string heading=null){
        var c=new WorkspaceFlow(true){FlowDirection=FlowDirection.TopDown,WrapContents=false,AutoSize=true,AutoSizeMode=AutoSizeMode.GrowAndShrink,MinimumSize=new Size(540,0),BackColor=IosCard,Padding=new Padding(20,15,20,17),Margin=new Padding(0,0,0,14)};
        if(!string.IsNullOrEmpty(heading))c.Controls.Add(new Label{AutoSize=true,Text=heading,Font=new Font(WorkspaceTypography.Family,11.5f,FontStyle.Bold),ForeColor=IosInk,Margin=new Padding(0,0,0,8)});
        parent.Controls.Add(c);return c;
    }
    static void PaintSurface(object sender,PaintEventArgs e){
        var c=(Control)sender;
        if(c is Label)return;
        GlassSurface(e.Graphics,c.ClientRectangle,c.BackColor,false,12);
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
        if(!v){
            RestoreTeacherOptions();RefreshTargets();LoadShelves();
            // 新账号及删除最后一个教室后重新登录时，保留会话以便创建首个教室。
            if(!localRoom&&rooms.Items.Count==0)SelectPage("设置");
        }
    }
    Button ActionButton(Control parent,string name,Func<Task> action){
        var b=new PressButton{Text=name,AutoSize=true};StyleNeutral(b);parent.Controls.Add(b);
        b.Click+=async(s,e)=>{if(busy||mic!=null||streaming||rtcActive){SetNotice(status,"请先结束录音或等待当前操作完成。",NoticeTone.Progress);return;}
            busy=true;rooms.Enabled=false;SetNotice(status,"处理中…",NoticeTone.Progress);
            try {await action();if(status.Text=="处理中…")SetNotice(status,"操作完成。",NoticeTone.Success);}catch(Exception ex){SetNotice(status,ex.GetBaseException().Message,NoticeTone.Error);}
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
                    throw new ApiException((int)r.StatusCode,body,body=="remote-stopped"?"白板端已停止远程桌面操控。":body=="exists"?"该账号或教室编号已被占用，请更换后再试。":body=="wait"||(int)r.StatusCode==429?"操作过于频繁，请稍后再试。":body=="invalid"?"输入格式无效（账号需小写字母、数字或连字符，密码至少 10 位）。":body=="offline"?"白板离线":body=="quiet"?"教室处于免打扰时段":body=="unconfirmed"?"未收到白板确认，请查询状态":body=="plan-changed"?"任务或设置已变化，请刷新":body=="source-missing"?"原消息已过期，无法回复。":body=="reply-in-progress"?"正在等待白板确认，请稍后查看回复记录。":body=="reply-record"?"白板已展示，回复记录暂未保存。":body=="upload-expired"?"续传已过期，请重新发送。":body=="upload-changed"?"白板展示已改变，请重新发送。":body=="route"&&path.EndsWith("/replydisplay",StringComparison.Ordinal)?"请先更新学校服务器，以记录全屏回复。":r.StatusCode==HttpStatusCode.Forbidden?"登录失败、登录已过期或教室未授权":"白板操作失败（"+(int)r.StatusCode+"）。");
                }
                return await r.Content.ReadAsByteArrayAsync();
            }
        }
    }
    async Task<string> Post(string path,HttpContent data,string rev=null,System.Threading.CancellationToken cancellation=default(System.Threading.CancellationToken)){
        return Encoding.UTF8.GetString(await PostBytes(path,data,rev,cancellation));
    }
    Uri ParseServerOrigin(){
        string address=host.Text.Trim();if(!address.Contains("://"))address="https://"+address;
        Uri u;if(!Uri.TryCreate(address,UriKind.Absolute,out u)||u.Scheme!="https"||u.UserInfo!=""||u.Query!=""||u.Fragment!=""||u.AbsolutePath!="/")throw new Exception("请填写 HTTPS 服务器地址和端口。");
        return u;
    }
    // 控制端只提供教师管理台（/teacher）入口，不暴露服务器管理后台（/admin）。
    void OpenTeacherPortal(){
        try{
            Uri u=(!localRoom&&origin!=null)?origin:ParseServerOrigin();
            System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(new Uri(u,"/teacher").AbsoluteUri){UseShellExecute=true});
        }catch(Exception ex){SetNotice(status,ex.GetBaseException().Message,NoticeTone.Error);}
    }
    async Task RegisterTeacher(){
        Uri u=ParseServerOrigin();
        if(key.Length!=0)throw new Exception("注册新账号前请先退出当前账号。");
        string account=user.Text.Trim().ToLowerInvariant(),pw=password.Text;
        if(!Regex.IsMatch(account,"^[a-z0-9][a-z0-9-]{0,30}$")||account=="admin")throw new Exception("账号需为 1–31 位小写字母、数字或连字符，不能使用 admin。");
        int codePoints=new System.Globalization.StringInfo(pw).LengthInTextElements;
        if(codePoints<10||Encoding.UTF8.GetByteCount(pw)>128)throw new Exception("密码至少 10 位且不超过 128 字节。");
        using(var dlg=new Form{Text="确认注册教师账号",Width=420,Height=210,FormBorderStyle=FormBorderStyle.FixedDialog,StartPosition=FormStartPosition.CenterParent,MaximizeBox=false,MinimizeBox=false}){
            var tip=new Label{Left=18,Top=16,Width=370,Height=38,Text="即将注册教师账号："+account+"\n请再次输入密码以确认："};
            var confirm=new TextBox{Left=18,Top=62,Width=366,UseSystemPasswordChar=true};
            var ok=new Button{Text="确认注册",Left=212,Top=112,Width=84,DialogResult=DialogResult.OK};
            var cancel=new Button{Text="取消",Left=304,Top=112,Width=80,DialogResult=DialogResult.Cancel};
            dlg.Controls.AddRange(new Control[]{tip,confirm,ok,cancel});dlg.AcceptButton=ok;dlg.CancelButton=cancel;
            if(dlg.ShowDialog(this)!=DialogResult.OK)return;
            if(confirm.Text!=pw)throw new Exception("两次输入的密码不一致。");
        }
        origin=u;localRoom=false;key="";
        string token=await Post("/account/register",new FormUrlEncodedContent(new Dictionary<string,string>{{"user",account},{"password",pw}}));
        if(!Regex.IsMatch(token,"^[a-f0-9]{32}$"))throw new Exception("注册响应无效。");
        user.Text=account;password.Clear();
        try{File.WriteAllText(saved,origin.AbsoluteUri);}catch(IOException){}
        await EnterSchoolAccount(token);
        SetNotice(status,"教师账号已注册，请在设置的账户管理中创建教室。",NoticeTone.Success);
    }
    async Task Login(){
        Uri u=ParseServerOrigin();
        if(key.Length!=0)throw new Exception("更换账号前请先退出。");origin=u;localRoom=false;loginOwner=user.Text.Trim();key="";string token=await Post("/account/login",new FormUrlEncodedContent(new Dictionary<string,string>{{"user",user.Text.Trim()},{"password",password.Text}}));
        if(!Regex.IsMatch(token,"^[a-f0-9]{32}$"))throw new Exception("登录响应无效。");
        password.Clear();
        await EnterSchoolAccount(token);
    }
    async Task EnterSchoolAccount(string token){
        key=token;loginOwner=user.Text.Trim();
        try{await ReadRooms();StoreSession();ShowLogin(false);}catch{key="";throw;}
    }
    // 退出登录：清理本机凭据与界面状态，并异步通知服务端撤销当前学校会话令牌。
    void SignOutAccount(bool showLoginPage){
        var prevOrigin=origin;var prevKey=key;bool wasSchool=!localRoom&&prevOrigin!=null&&prevKey.Length>0;
        ForgetSession();localRoom=false;online.Text="";checkedIds.Clear();StopPreview();
        recordingFiles.Items.Clear();recordingFiles.Enabled=false;key="";loginOwner="";rooms.Items.Clear();
        message.Clear();audio=photo=null;audioName=null;ResetImage();fileLabel.Text="尚未选择音频";
        targets.Items.Clear();groups.Items.Clear();templates.Items.Clear();
        if(wasSchool){
            var _=Task.Run(async()=>{
                try{
                    using(var req=new HttpRequestMessage(HttpMethod.Post,new Uri(prevOrigin,"/account/logout"))){
                        req.Headers.Add("X-Board-Client","1");req.Headers.Add("X-Board-Key",prevKey);
                        req.Content=new ByteArrayContent(EmptyRequest);
                        await http.SendAsync(req);
                    }
                }catch{}
            });
        }
        if(showLoginPage)ShowLogin(true);
    }
    async Task ReadRooms(){
        if(key.Length==0)throw new Exception("请先登录学校服务器。");if(localRoom){status.Text=State(await Api("status"));return;}
        string list=await Post("/account/rooms",new ByteArrayContent(new byte[0]));
        var before=teacherOptions==null?null:rooms.SelectedItem as Item;
        var entries=list.Split('\n').Select(row=>row.TrimEnd('\r').Split('\t')).Where(f=>f.Length==2&&Regex.IsMatch(f[0],"^[a-z0-9][a-z0-9-]{0,30}$")).ToList();
        var visible=entries.Where(f=>!File.Exists(Entry(f[0],".hidden"))||f[0]==requestedRoom).ToList();
        if(visible.Count==0)visible=entries;rooms.Items.Clear();foreach(var f in visible)rooms.Items.Add(new Item{Id=f[0],Name=FormatRoomName(f[0],f[1])});
        ApplyAliases();RefreshTargets();
        if(rooms.Items.Count==0){requestedRoom="";return;}
        string lastRoom=null;
        if(before==null)ReadTeacherOptions().TryGetValue("room",out lastRoom);
        var available=rooms.Items.Cast<Item>();
        rooms.SelectedItem=available.FirstOrDefault(x=>x.Id==requestedRoom)
            ??available.FirstOrDefault(x=>x.Id==(before?.Id??lastRoom))??rooms.Items[0];
        requestedRoom="";
        SaveCurrentTeacherRoom();
        try{File.WriteAllText(saved,origin.AbsoluteUri);}catch(IOException){}
    }
    // 增量追加网页端新授权的教室，不清空下拉框也不触发 SelectedIndexChanged，避免打断预览或监听。
    async Task SyncNewRooms(){
        if(key.Length==0||localRoom)return;
        var session=key;
        var server=origin;
        string list=await Post("/account/rooms",new ByteArrayContent(new byte[0]));
        // 调用方恢复执行时列表已写入，必须在此处先排除旧会话和已关闭的窗口。
        if(IsDisposed||Disposing||localRoom||key!=session||origin!=server)return;
        var existing=new HashSet<string>(rooms.Items.Cast<Item>().Select(i=>i.Id),StringComparer.Ordinal);
        bool added=false;
        foreach(var f in list.Split('\n').Select(row=>row.TrimEnd('\r').Split('\t')).Where(f=>f.Length==2&&Regex.IsMatch(f[0],"^[a-z0-9][a-z0-9-]{0,30}$"))){
            if(existing.Contains(f[0])||File.Exists(Entry(f[0],".hidden")))continue;
            rooms.Items.Add(new Item{Id=f[0],Name=FormatRoomName(f[0],f[1])});
            existing.Add(f[0]);
            added=true;
        }
        if(added){ApplyAliases();RefreshTargets();}
    }
    // 在这里统一构造教室路径。批量操作和弹窗回复可指定目标，不应始终读取当前下拉框。
    Task<byte[]> ApiBytes(string action,byte[] body=null,string rev=null,Item room=null,System.Threading.CancellationToken cancellation=default(System.Threading.CancellationToken)){
        EnsureRoom();
        string path=localRoom?"/api/":"/b/"+(room??Selected(rooms)).Id+"/api/";
        return RoomTransport(path,action,body??EmptyRequest,rev,cancellation);
    }
    async Task<string> Api(string action,byte[] body=null,string rev=null,Item room=null,System.Threading.CancellationToken cancellation=default(System.Threading.CancellationToken)){
        return Encoding.UTF8.GetString(await ApiBytes(action,body,rev,room,cancellation));
    }
    // 分块重试必须复用本次发送的媒体编号。服务端确认的字节偏移决定下一块起点。
    async Task<bool> SendResumableMedia(string action,byte[] body,Item room){
        if(body==null||body.Length==0||body.Length>64*1024*1024)return false;
        byte type=action=="photo"?(byte)'P':action=="audio"?(byte)'A':
            action=="scene"&&body[0]=='V'?body[0]:(byte)0;
        if(type==0)return false;
        try{
            string path=localRoom?"/api/uploadfeatures":"/b/"+room.Id+"/api/uploadfeatures";
            using(var timeout=new System.Threading.CancellationTokenSource(TimeSpan.FromSeconds(10))){
                if(await Post(path,new ByteArrayContent(EmptyRequest),cancellation:timeout.Token)!="B1|upload1")return false;
            }
        }
        catch(ApiException ex) when(ex.Code==400||ex.Code==404||ex.Code==415){return false;}
        var id=Guid.NewGuid().ToByteArray();
        byte[] Packet(byte phase,int offset,int count){
            var packet=new byte[count+27];
            packet[0]=(byte)'U';packet[1]=phase;packet[2]=type;
            Buffer.BlockCopy(id,0,packet,3,id.Length);
            Buffer.BlockCopy(BitConverter.GetBytes(body.Length),0,packet,19,4);
            Buffer.BlockCopy(BitConverter.GetBytes(offset),0,packet,23,4);
            if(count!=0)Buffer.BlockCopy(body,offset,packet,27,count);
            return packet;
        }
        string account=key;
        async Task<string[]> Transmit(byte[] packet){
            var elapsed=System.Diagnostics.Stopwatch.StartNew();
            int delay=500;
            while(true){
                if(key!=account)throw new OperationCanceledException();
                try{
                    using(var timeout=new System.Threading.CancellationTokenSource(TimeSpan.FromSeconds(12)))
                        return (await Api("scene",packet,room:room,cancellation:timeout.Token)).Split('|');
                }
                catch(Exception ex) when(ex is HttpRequestException||ex is IOException||ex is TaskCanceledException||
                    ex is ApiException api&&(api.Code==503||api.Code==408||api.Code==409&&api.Reason=="changed")){
                    if(elapsed.Elapsed.TotalSeconds>=45)throw;
                    status.Text="网络中断，正在续传…";
                    await Task.Delay(delay);
                    delay=Math.Min(delay*2,3000);
                }
            }
        }
        var reply=await Transmit(Packet((byte)'B',0,0));
        int offset=0;
        while(true){
            int next;
            if(reply.Length!=2||!Int32.TryParse(reply[1],out next)||next<offset||next>body.Length)
                throw new IOException("白板返回的续传进度无效。");
            if(reply[0]=="U2"&&next==body.Length)return true;
            if(reply[0]!="U1"||next>=body.Length)throw new IOException("白板返回的续传进度无效。");
            offset=next;
            reply=await Transmit(Packet((byte)'D',offset,Math.Min(256*1024,body.Length-offset)));
            if(reply.Length==2&&reply[1]==offset.ToString())throw new IOException("白板未确认上传分块。");
        }
    }
    async Task Send(string action,byte[] body,Item room=null,bool allowDeferred=true){EnsureRoom();
        if(allowDeferred && !localRoom && ttl.SelectedIndex>0 && new[]{"read","readn","text","photo","audio"}.Contains(action)){
            await Post("/b/"+(room??Selected(rooms)).Id+"/later/"+action,new ByteArrayContent(body),expirySeconds[ttl.SelectedIndex].ToString());status.Text="已加入有效期队列。";return;
        }
        room=room??Selected(rooms);
        byte[] payload=body;
        if(cbadOk&&body!=null&&body.Length>=65536){
            if(action=="audio"){var c=EncodeCbad(body);if(c!=null)payload=c;}
            else if(action=="scene"&&body.Length>46&&body[0]==(byte)'V'&&(body[1]==(byte)'0'||body[1]==(byte)'1')){
                var c=EncodeCbad(body,2);
                if(c!=null){payload=new byte[2+c.Length];payload[0]=body[0];payload[1]=body[1];Buffer.BlockCopy(c,0,payload,2,c.Length);}
            }
        }
        async Task SendMediaOrCommand(byte[] bytes){
            if(await SendResumableMedia(action,bytes,room))return;
            var state=(await Api("status",room:room)).Split('|');
            if(state.Length!=2||state[0]=="offline")throw new IOException("白板离线或状态无效。");
            await Api(action,bytes,state[1],room);
        }
        try{await SendMediaOrCommand(payload);}
        catch(ApiException ex){
            if(ex.Code==415&&payload!=body){
                cbadOk=false;
                await SendMediaOrCommand(body);
            }else throw;
        }
        SetNotice(status,"白板已确认接收。",NoticeTone.Success);}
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
                System.Diagnostics.Stopwatch reconnect=null;
                while(alive()&&seq==audSeq&&(audSys||audMic)){
                    int m=(audSys?1:0)|(audMic?2:0);
                    try{
                        string r;
                        using(var timeout=new System.Threading.CancellationTokenSource(TimeSpan.FromSeconds(10)))
                            r=await Api("plan",Utf("audmon|"+m),room:room,cancellation:timeout.Token);
                        if(!alive()||seq!=audSeq)break;
                        reconnect=null;
                        if(!r.StartsWith("A1|"))throw new IOException("请先将白板端和服务端升级至 3.6.4 及以上版本");
                        if(r=="A1|stopped")throw new InvalidOperationException("白板声音监听已停止。");
                        if(r.Length>3&&audBuf!=null){
                            var pcm=Convert.FromBase64String(r.Substring(3));
                            if(pcm.Length>0){var ms=audBuf.BufferedDuration.TotalMilliseconds;if(ms<30)audBuf.AddSamples(new byte[8000],0,8000);if(ms<1200)audBuf.AddSamples(pcm,0,pcm.Length);}
                        }
                    }catch(Exception ex){
                        if(!alive()||seq!=audSeq)break;
                        if(ex is HttpRequestException||ex is TaskCanceledException||ex is IOException&&ex.InnerException!=null||
                           ex is ApiException api&&(api.Code==503||api.Code==408)){
                            if(reconnect==null){reconnect=System.Diagnostics.Stopwatch.StartNew();audBuf?.ClearBuffer();}
                            if(reconnect.Elapsed.TotalSeconds<45){await Task.Delay(1000);continue;}
                        }
                        onErr(ex.GetBaseException().Message);stopAud(false);break;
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
                        }else bmp=await ReadDesktop(room,frames,preview.Token,frame.Image);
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
    // 发送前将本机待发图片顺/逆时针旋转 90° 并刷新预览。
    Task RotateLocalPhoto(bool clockwise){
        var data=Require(photo,"请先选图或拍照");
        using(var input=new MemoryStream(data))using(var img=Image.FromStream(input))using(var bmp=new Bitmap(img))using(var output=new MemoryStream()){
            bmp.RotateFlip(clockwise?RotateFlipType.Rotate90FlipNone:RotateFlipType.Rotate270FlipNone);
            var codec=ImageCodecInfo.GetImageEncoders().First(k=>k.FormatID==ImageFormat.Jpeg.Guid);
            using(var quality=new EncoderParameters(1)){quality.Param[0]=new EncoderParameter(System.Drawing.Imaging.Encoder.Quality,92L);bmp.Save(output,codec,quality);}
            if(output.Length>6*1024*1024)throw new Exception("图片过大。");
            photo=output.ToArray();ResetImage();preview.Image=new Bitmap(bmp);
        }
        return Task.CompletedTask;
    }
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
            using(var fBold=new Font(WorkspaceTypography.Family,9.75f*fontScale,FontStyle.Bold))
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
    uint olderLog,latestLog;
    Item logRoom;
    string logSession;
    Button moreLogs,foldLogs;
    bool loadingLogs;
    int shownLogs;
    List<string> logRecords=new List<string>(),logNotes=new List<string>();
    Task Receipts(){return ReadLogs(false);}
    void ShowLogs(int limit){
        int position=limit>30?history.TextLength:0;
        shownLogs=Math.Min(limit,logRecords.Count);
        history.Text=string.Join(Environment.NewLine+Environment.NewLine,logNotes.Concat(logRecords.Take(shownLogs)));
        history.SelectionStart=Math.Min(position,history.TextLength);
        history.ScrollToCaret();
        moreLogs.Visible=olderLog>0||shownLogs<logRecords.Count;
        foldLogs.Visible=shownLogs>30;
    }
    // 显示批次与归档页边界可能交错。保留本次多读的记录，避免下次点击省略号时跨过它们。
    async Task ReadLogs(bool more){
        if(loadingLogs)return;
        var room=Selected(rooms);var session=key;
        if(more&&(logRoom!=room||logSession!=session)){status.Text="请先刷新播放记录。";return;}
        int limit=more?shownLogs+30:30;
        uint cursor=more?olderLog:0,latest=more?latestLog:0;
        var records=more?new List<string>(logRecords):new List<string>();
        var notes=more?new List<string>(logNotes):new List<string>{room.Name};
        loadingLogs=true;
        try{
            bool first=!more;
            while(records.Count<limit&&(first||cursor>0)){
                string raw;
                try{
                    raw=cursor>0?await Api("plan",Utf("receipts2|"+cursor),room:room):
                        localRoom?await Api("plan",Utf("receipts2"),room:room):await Api("receiptdetails",room:room);
                }catch(ApiException ex) when(ex.Code==400||ex.Code==404){
                    if(cursor>0){cursor=0;break;}
                    raw=await Api("plan",Utf("receipts"),room:room);
                }
                if(key!=session||rooms.SelectedItem!=room||IsDisposed)return;
                var rows=raw.TrimEnd('\r','\n').Split('\n');
                if(!new[]{"H1|0","H1|1","H2|0","H2|1"}.Contains(rows[0]))throw new IOException("白板返回的记录无效。");
                bool detailed=rows[0].StartsWith("H2|",StringComparison.Ordinal);
                uint top=0,oldest=0;
                if(detailed&&rows.Length>1){
                    uint.TryParse(rows[1].Split('|')[0],out top);
                    uint.TryParse(rows.Last().Split('|')[0],out oldest);
                }
                if(cursor>0&&top!=cursor){cursor=0;break;}
                if(first)latest=top;
                first=false;
                cursor=oldest>1?oldest-1:0;
                if(rows[0].EndsWith("|1",StringComparison.Ordinal))notes.Add("白板暂时无法将记录写入磁盘。");
                if(!detailed)notes.Add("当前白板或服务器提供旧版记录，文字仅保留摘要。");
                foreach(var row in rows.Skip(1)){
                    var record=FormatPlaybackRecord(row,detailed);
                    if(record!=null)records.Add(record);else notes.Add("部分播放记录无法读取。");
                }
            }
            if(key!=session||rooms.SelectedItem!=room||IsDisposed)return;
            if(records.Count==0)notes.Add("暂无播放记录。");
            logRoom=room;logSession=session;olderLog=cursor;latestLog=latest;
            logRecords=records;logNotes=notes.Distinct().ToList();
            ShowLogs(limit);
        }finally{loadingLogs=false;}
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
