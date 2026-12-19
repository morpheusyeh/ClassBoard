// 工作台导航与教室选择各自保存状态。重绘侧栏时只更新悬停和选中区域，避免整列闪烁。
using System;
using System.IO;
using System.Linq;
using System.Text;
using System.Drawing;
using System.Globalization;
using System.Windows.Forms;
using System.Threading.Tasks;
using System.Collections.Generic;
using System.Security.Cryptography;
using System.Net.Http;

sealed partial class Teacher {
    sealed class NavEntry {
        public string Title, Icon;
        public bool IsGroup;
        public int TabIndex;
        public override string ToString(){return Title;}
    }
    sealed class MenuList : ListBox {
        protected override void OnDrawItem(DrawItemEventArgs e){
            if(e.Index<0||e.Bounds.Width<=0||e.Bounds.Height<=0)return;
            using(var buffer=BufferedGraphicsManager.Current.Allocate(e.Graphics,e.Bounds)){
                // GDI text and GDI+ shapes must share the same row-local origin.
                buffer.Graphics.ResetTransform();
                var row=new Rectangle(Point.Empty,e.Bounds.Size);
                base.OnDrawItem(new DrawItemEventArgs(buffer.Graphics,e.Font,row,e.Index,e.State,e.ForeColor,e.BackColor));
                buffer.Render(e.Graphics);
            }
        }
    }
    void HoverMenu(int next){
        if(next==hoverNav)return;
        int old=hoverNav;
        hoverNav=next;
        nav.Cursor=next>=0?Cursors.Hand:Cursors.Default;
        if(old>=0&&old<nav.Items.Count)nav.Invalidate(nav.GetItemRectangle(old));
        if(next>=0)nav.Invalidate(nav.GetItemRectangle(next));
    }
    readonly ListBox nav=new MenuList{Dock=DockStyle.Fill,IntegralHeight=false,DrawMode=DrawMode.OwnerDrawVariable,BorderStyle=BorderStyle.None};
    int hoverNav=-1, lastValidNav=-1;
    bool syncingNav;
    Control stopPanel;
    readonly CheckBox keep=new CheckBox{Text="在本机记住登录",AutoSize=true};
    readonly ComboBox ttl=Choice(),mode=Choice(),cycle=Choice(),groups=Choice(),templates=Choice();
    readonly int[] expirySeconds={0,60,600,3600,86400};
    readonly NumericUpDown hold=Number(1,3600,10), hours=Number(0,24,0), minutes=Number(0,59,5), seconds=Number(0,59,0);
    readonly CheckBox bell=new CheckBox{Text="结束时响铃",AutoSize=true};
    readonly CheckedListBox days=new CheckedListBox{Width=360,Height=52,MultiColumn=true,ColumnWidth=50,CheckOnClick=true};
    readonly CheckedListBox targets=new CheckedListBox{Width=425,Height=140,CheckOnClick=true,HorizontalScrollbar=true};
    readonly DateTimePicker until=new DateTimePicker{Format=DateTimePickerFormat.Short,Value=DateTime.Today.AddDays(28)};
    readonly TextBox skip=new TextBox{Width=350}, search=new TextBox{Width=210}, shelfName=new TextBox{Width=250};
    readonly DateTimePicker quietFrom=Clock(8,0),quietTo=Clock(8,45);
    readonly HashSet<string> checkedIds=new HashSet<string>();
    bool filling;
    string loginOwner="",requestedRoom="";
    static DateTimePicker Clock(int h,int m){return new DateTimePicker{Value=DateTime.Today.AddHours(h).AddMinutes(m),Format=DateTimePickerFormat.Custom,CustomFormat="HH:mm",ShowUpDown=true,Width=85};}
    static void Choices(ComboBox box,params string[] names){box.Items.AddRange(names);box.SelectedIndex=0;}
    void EnsureRoom(){if(key==""||origin==null||rooms.SelectedItem==null)throw new InvalidOperationException("请先在「账号连接」登录并选择教室。");}
    string SessionFile{get{return saved+".session";}}
    void StoreSession(){
        loginOwner=user.Text.Trim();
        if(!keep.Checked){ForgetSession();return;}
        var data=ProtectedData.Protect(Utf(origin.AbsoluteUri+"\n"+loginOwner+"\n"+key),null,DataProtectionScope.CurrentUser);
        Atomic(SessionFile,data);
    }
    static void Atomic(string path,byte[] bytes){string tmp=path+"."+Guid.NewGuid().ToString("N");try{File.WriteAllBytes(tmp,bytes);if(File.Exists(path))File.Replace(tmp,path,null);else File.Move(tmp,path);}finally{if(File.Exists(tmp))File.Delete(tmp);}}
    void ForgetSession(){if(File.Exists(SessionFile))File.Delete(SessionFile);}
    // 恢复登录后重新读取学校授权列表，本机上次选中的教室不一定还可访问。
    async Task ResumeLogin(){
        if(!File.Exists(SessionFile))return;
        busy=true;
        try{var f=Encoding.UTF8.GetString(ProtectedData.Unprotect(File.ReadAllBytes(SessionFile),null,DataProtectionScope.CurrentUser)).Split('\n');
            if(f.Length!=3||new Uri(f[0]).Scheme!="https"||!System.Text.RegularExpressions.Regex.IsMatch(f[2],"^[a-f0-9]{32}$"))throw new Exception();
            origin=new Uri(f[0]);host.Text=f[0];loginOwner=user.Text=f[1];key=f[2];keep.Checked=true;await ReadRooms();ShowLogin(false);
        }catch{key="";status.Text="自动登录未完成，请核对网络或重新登录。";}finally{busy=false;}
    }
    static System.Drawing.Drawing2D.GraphicsPath PillPath(Rectangle r,int radius){
        int d=radius*2;var p=new System.Drawing.Drawing2D.GraphicsPath();
        p.AddArc(r.X,r.Y,d,d,180,90);p.AddArc(r.Right-d,r.Y,d,d,270,90);
        p.AddArc(r.Right-d,r.Bottom-d,d,d,0,90);p.AddArc(r.X,r.Bottom-d,d,d,90,90);
        p.CloseFigure();return p;
    }
    static void DrawNavIcon(Graphics g,Rectangle box,string kind,Color fg){
        using(var pen=new Pen(fg,1.65f){StartCap=System.Drawing.Drawing2D.LineCap.Round,EndCap=System.Drawing.Drawing2D.LineCap.Round,LineJoin=System.Drawing.Drawing2D.LineJoin.Round})
        using(var brush=new SolidBrush(fg)){
            float x=box.X,y=box.Y,w=box.Width,h=box.Height,cx=x+w/2f,cy=y+h/2f;
            if(kind=="board"){
                g.DrawRectangle(pen,x+5,y+6,w-10,h-14);
                g.DrawLine(pen,cx-3.5f,y+h-6,cx+3.5f,y+h-6);
                g.DrawLine(pen,cx,y+h-8,cx,y+h-6);
                g.FillEllipse(brush,x+8,y+9,3,3);
            }else if(kind=="call"){
                g.DrawRectangle(pen,x+5,y+8,w-14,h-16);
                g.DrawPolygon(pen,new[]{new PointF(x+w-9,y+10.5f),new PointF(x+w-5,y+8),new PointF(x+w-5,y+h-8),new PointF(x+w-9,y+h-10.5f)});
            }else if(kind=="text"){
                g.DrawRectangle(pen,x+5.5f,y+6,w-11,h-13.5f);
                g.DrawLine(pen,x+8.5f,y+10,x+w-8.5f,y+10);
                g.DrawLine(pen,x+8.5f,y+14,x+w-10.5f,y+14);
                g.DrawLine(pen,x+9,y+h-7.5f,x+7,y+h-5);
            }else if(kind=="inbox"){
                g.DrawRectangle(pen,x+5,y+7,w-10,h-14);
                g.DrawLines(pen,new[]{new PointF(x+5,cy-2),new PointF(cx-3,cy-2),new PointF(cx-3,cy+1),
                    new PointF(cx+3,cy+1),new PointF(cx+3,cy-2),new PointF(x+w-5,cy-2)});
            }else if(kind=="pic"){
                g.DrawRectangle(pen,x+5,y+6,w-10,h-12);
                g.FillEllipse(brush,x+8,y+9,3.2f,3.2f);
                g.DrawLines(pen,new[]{new PointF(x+6.5f,y+h-7.5f),new PointF(cx-1,y+12.5f),new PointF(cx+2,y+15.5f),new PointF(x+w-8.5f,y+11.5f),new PointF(x+w-6.5f,y+h-7.5f)});
            }else if(kind=="voice"){
                g.DrawLine(pen,cx-6,cy-2,cx-6,cy+2);
                g.DrawLine(pen,cx-3,cy-5,cx-3,cy+5);
                g.DrawLine(pen,cx,cy-7,cx,cy+7);
                g.DrawLine(pen,cx+3,cy-5,cx+3,cy+5);
                g.DrawLine(pen,cx+6,cy-2,cx+6,cy+2);
            }else if(kind=="multi"){
                g.DrawRectangle(pen,x+5,y+9,w-13,h-15);
                g.DrawLine(pen,x+8.5f,y+6.5f,x+w-5.5f,y+6.5f);
                g.DrawLine(pen,x+w-5.5f,y+6.5f,x+w-5.5f,y+h-9.5f);
            }else if(kind=="plan"){
                g.DrawEllipse(pen,x+5.5f,y+5.5f,w-11,h-11);
                g.DrawLine(pen,cx,cy,cx,cy-4.2f);
                g.DrawLine(pen,cx,cy,cx+3.6f,cy+1.8f);
            }else if(kind=="tools"){
                g.DrawLine(pen,x+6,y+9,x+w-6,y+9);
                g.DrawLine(pen,x+6,y+h-9,x+w-6,y+h-9);
                g.FillEllipse(brush,x+9,y+6.5f,5,5);
                g.FillEllipse(brush,x+w-14,y+h-11.5f,5,5);
            }else if(kind=="shelf"){
                g.DrawPolygon(pen,new[]{new PointF(x+5,y+8),new PointF(x+11,y+8),new PointF(x+13,y+10),new PointF(x+w-5,y+10),new PointF(x+w-5,y+h-6.5f),new PointF(x+5,y+h-6.5f)});
            }else if(kind=="logs"){
                g.DrawLine(pen,x+9.5f,y+8.5f,x+w-6,y+8.5f);
                g.DrawLine(pen,x+9.5f,cy,x+w-6,cy);
                g.DrawLine(pen,x+9.5f,y+h-8.5f,x+w-6,y+h-8.5f);
                g.FillEllipse(brush,x+5.5f,y+7.2f,2.6f,2.6f);
                g.FillEllipse(brush,x+5.5f,cy-1.3f,2.6f,2.6f);
                g.FillEllipse(brush,x+5.5f,y+h-9.8f,2.6f,2.6f);
            }else if(kind=="settings"){
                g.DrawEllipse(pen,cx-3.2f,cy-3.2f,6.4f,6.4f);
                for(int i=0;i<8;i++){
                    double a=i*Math.PI/4.0;
                    g.DrawLine(pen,(float)(cx+Math.Cos(a)*4.8),(float)(cy+Math.Sin(a)*4.8),(float)(cx+Math.Cos(a)*7.2),(float)(cy+Math.Sin(a)*7.2));
                }
            }else{
                g.DrawEllipse(pen,cx-3.2f,y+6,6.4f,6.4f);
                g.DrawArc(pen,cx-6.2f,y+13.5f,12.4f,9,190,160);
            }
        }
    }
    void SelectPage(string tabTitle){
        for(int i=0;i<nav.Items.Count;i++){
            var item=nav.Items[i] as NavEntry;
            if(item!=null&&!item.IsGroup&&item.Title==tabTitle){
                syncingNav=true;
                try{nav.SelectedIndex=i;lastValidNav=i;if(item.TabIndex>=0&&item.TabIndex<tabs.TabPages.Count)tabs.SelectedIndex=item.TabIndex;AnimateNavigation();}
                finally{syncingNav=false;}
                return;
            }
        }
    }
    Panel BuildSidebar(){
        var sideBg=Color.FromArgb(244,248,250);
        var sidebar=new Panel{Dock=DockStyle.Fill,BackColor=sideBg,Margin=new Padding(0,0,8,0),Padding=new Padding(4)};
        var brand=new Panel{Dock=DockStyle.Top,Height=72,BackColor=sideBg,Padding=new Padding(14,12,12,8)};
        brand.Paint+=(s,e)=>{
            if(brand.ClientRectangle.Width==0||brand.ClientRectangle.Height==0)return;
            WorkspaceField(e.Graphics,brand.ClientRectangle,darkMode,brand.BackColor);
            e.Graphics.SmoothingMode=System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
            var badge=new Rectangle(10,13,36,36);
            GlassSurface(e.Graphics,badge,darkMode?Color.FromArgb(32,74,106):IosBlueSoft,true,12);
            DrawNavIcon(e.Graphics,new Rectangle(badge.X+5,badge.Y+4,27,27),"board",Foreground(IosBlue));
            using(var ft=new Font(WorkspaceTypography.Family,10.8f*fontScale,FontStyle.Bold))
            using(var fs=new Font(WorkspaceTypography.Family,8.2f*fontScale,FontStyle.Regular)){
                TextRenderer.DrawText(e.Graphics,"ClassBoard",ft,new Rectangle(54,13,150,20),Foreground(IosInk),TextFormatFlags.Left|TextFormatFlags.VerticalCenter);
                TextRenderer.DrawText(e.Graphics,"教师控制工作台",fs,new Rectangle(54,32,150,16),Foreground(IosMuted),TextFormatFlags.Left|TextFormatFlags.VerticalCenter);
            }
            using(var pen=new Pen(darkMode?Color.FromArgb(60,75,86):IosLine))
                e.Graphics.DrawLine(pen,14,brand.Height-1,brand.Width-14,brand.Height-1);
        };
        nav.BackColor=sideBg;
        nav.MeasureItem+=(s,e)=>{
            if(e.Index<0||e.Index>=nav.Items.Count)return;
            var item=nav.Items[e.Index] as NavEntry;
            e.ItemHeight=(item!=null&&item.IsGroup)?31:43;
        };
        nav.DrawItem+=(s,e)=>{
            if(e.Index<0||e.Index>=nav.Items.Count)return;
            var item=nav.Items[e.Index] as NavEntry;
            using(var bg=new SolidBrush(nav.BackColor))e.Graphics.FillRectangle(bg,e.Bounds);
            if(item==null)return;
            e.Graphics.SmoothingMode=System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
            if(item.IsGroup){
                using(var fg=new Font(WorkspaceTypography.Family,MenuPoints*.8f,FontStyle.Bold)){
                    var r=new Rectangle(e.Bounds.X+16,e.Bounds.Y+1,e.Bounds.Width-24,e.Bounds.Height-2);
                    TextRenderer.DrawText(e.Graphics,item.Title,fg,r,Foreground(IosMuted),TextFormatFlags.Left|TextFormatFlags.VerticalCenter);
                }
                return;
            }
            bool selected=(e.State&DrawItemState.Selected)!=0;
            bool hovered=!selected&&e.Index==hoverNav;
            var pill=new Rectangle(e.Bounds.X+10,e.Bounds.Y+3,e.Bounds.Width-20,e.Bounds.Height-6);
            if(selected){
                int inset=(int)(pill.Width*(1-NavTransitionScale)/2f);
                GlassSurface(e.Graphics,Rectangle.Inflate(pill,-inset,-Math.Min(3,inset)),
                    darkMode?Color.FromArgb(39,65,86):IosBlueSoft,true,12);
            }else if(hovered){
                using(var path=PillPath(pill,10))using(var fill=new SolidBrush(Background(Color.FromArgb(232,236,244))))e.Graphics.FillPath(fill,path);
            }
            var iconBox=new Rectangle(pill.X+10,pill.Y+(pill.Height-26)/2,26,26);
            using(var ip=PillPath(iconBox,7))
            using(var ib=new SolidBrush(selected?Background(IosCard):Background(IosBlueSoft)))e.Graphics.FillPath(ib,ip);
            DrawNavIcon(e.Graphics,iconBox,item.Icon,Foreground(IosBlue));
            var textRect=new Rectangle(iconBox.Right+11,pill.Y,pill.Right-iconBox.Right-16,pill.Height);
            using(var f=new Font(WorkspaceTypography.Family,MenuPoints,selected?FontStyle.Bold:FontStyle.Regular)){
                TextRenderer.DrawText(e.Graphics,item.Title,f,textRect,Foreground(IosInk),TextFormatFlags.Left|TextFormatFlags.VerticalCenter|TextFormatFlags.EndEllipsis);
            }
            if((e.State&DrawItemState.Focus)!=0&&(e.State&DrawItemState.NoFocusRect)==0){
                var focus=Rectangle.Inflate(pill,-3,-3);
                ControlPaint.DrawFocusRectangle(e.Graphics,focus,Foreground(IosInk),selected?Background(IosBlueSoft):nav.BackColor);
            }
        };
        nav.MouseMove+=(s,e)=>{
            int idx=nav.IndexFromPoint(e.Location);
            var item=(idx>=0&&idx<nav.Items.Count)?nav.Items[idx] as NavEntry:null;
            int next=(item!=null&&!item.IsGroup)?idx:-1;
            HoverMenu(next);
        };
        nav.MouseLeave+=(s,e)=>HoverMenu(-1);
        nav.SelectedIndexChanged+=(s,e)=>{
            if(syncingNav||nav.SelectedIndex<0)return;
            var item=nav.Items[nav.SelectedIndex] as NavEntry;
            if(item==null||item.IsGroup){
                if(lastValidNav>=0&&lastValidNav<nav.Items.Count){syncingNav=true;try{nav.SelectedIndex=lastValidNav;}finally{syncingNav=false;}}
                return;
            }
            lastValidNav=nav.SelectedIndex;AnimateNavigation();
            if(item.TabIndex>=0&&item.TabIndex<tabs.TabPages.Count)tabs.SelectedIndex=item.TabIndex;
        };
        tabs.SelectedIndexChanged+=(s,e)=>{
            if(syncingNav||tabs.SelectedIndex<0)return;
            for(int i=0;i<nav.Items.Count;i++){
                var item=nav.Items[i] as NavEntry;
                if(item!=null&&!item.IsGroup&&item.TabIndex==tabs.SelectedIndex){
                    syncingNav=true;try{nav.SelectedIndex=i;lastValidNav=i;}finally{syncingNav=false;}
                    break;
                }
            }
        };
        var specs=new[]{
            Tuple.Create("课堂控制","",true),
            Tuple.Create("白板画面","board",false),
            Tuple.Create("白板消息","inbox",false),
            Tuple.Create("实时通话","call",false),
            Tuple.Create("文字通知","text",false),
            Tuple.Create("图片展示","pic",false),
            Tuple.Create("发送文件","pic",false),
            Tuple.Create("语音播报","voice",false),
            Tuple.Create("教学管理","",true),
            Tuple.Create("多班群发","multi",false),
            Tuple.Create("定时播报","plan",false),
            Tuple.Create("课堂工具","tools",false),
            Tuple.Create("模板分组","shelf",false),
            Tuple.Create("系统与记录","",true),
            Tuple.Create("播报记录","logs",false),
            Tuple.Create("白板设置","settings",false),
            Tuple.Create("设置","settings",false),
            Tuple.Create("账号连接","account",false)
        };
        foreach(var sp in specs){
            if(sp.Item3){nav.Items.Add(new NavEntry{Title=sp.Item1,IsGroup=true,TabIndex=-1});continue;}
            int tabIdx=tabs.TabPages.Cast<TabPage>().ToList().FindIndex(x=>x.Text==sp.Item1);
            if(tabIdx>=0)nav.Items.Add(new NavEntry{Title=sp.Item1,Icon=sp.Item2,IsGroup=false,TabIndex=tabIdx});
        }
        sidebar.Controls.Add(nav);
        sidebar.Controls.Add(brand);
        return sidebar;
    }
    void AddWorkspacePages(FlowLayoutPanel plan,FlowLayoutPanel account){
        account.Controls.Add(keep);var scanBtn=ActionButton(account,"扫描白板二维码",()=>Camera(true));StyleTint(scanBtn);
        var multi=Page("多班群发","一次向多间授权教室发送通知、图片或语音");
        var multiRooms=Card(multi,"选择目标教室");
        Add(multiRooms,"筛选教室（名称或编号）",search);multiRooms.Controls.Add(targets);
        var roomBtns=Row();multiRooms.Controls.Add(roomBtns);
        ActionButton(roomBtns,"刷新教室",ReadRooms);ActionButton(roomBtns,"修改备注",RenameRoom);ActionButton(roomBtns,"本机隐藏",()=>HideRoom(false));ActionButton(roomBtns,"恢复已隐藏",()=>HideRoom(true));
        search.TextChanged+=(s,e)=>RefreshTargets();
        targets.ItemCheck+=(s,e)=>{if(!filling){var id=((Item)targets.Items[e.Index]).Id;if(e.NewValue==CheckState.Checked)checkedIds.Add(id);else checkedIds.Remove(id);SaveTeacherTargets();}};
        var multiSend=Card(multi,"群发内容与操作");
        Add(multiSend,"消息类型（内容取自文字、图片或语音页）",mode);
        Choices(mode,"朗读文字","展示文字","图片","语音","插播后恢复");
        Add(multiSend,"消息有效期（用于单班和群发）",ttl);
        Choices(ttl,"立即发送","1 分钟","10 分钟","1 小时","24 小时");
        var multiAct=Row();multiSend.Controls.Add(multiAct);
        var sendAll=ActionButton(multiAct,"预览并群发",()=>Broadcast("send"));StylePrimary(sendAll);
        var stopAll=ActionButton(multiAct,"停止所选白板",()=>Broadcast("hide"));StyleDanger(stopAll);
        ActionButton(multiAct,"应用选中音色到所选教室",()=>Broadcast("voice"));
        var shelf=Page("模板分组","在本机保存常用教室分组与通知模板");
        var shelfCard=Card(shelf);
        Add(shelfCard,"名称（保存时填写）",shelfName);
        ShelfButtons(shelfCard,"教室分组",groups,true);ShelfButtons(shelfCard,"通知模板",templates,false);
        var tools=Page("课堂工具","课堂倒计时、播报声音自检与每日免打扰");
        var timerCard=Card(tools);
        // 倒计时默认收起，点击标题按钮展开或收起三列拨盘与操作区。
        var timerBody=new FlowLayoutPanel{FlowDirection=FlowDirection.TopDown,WrapContents=false,AutoSize=true,AutoSizeMode=AutoSizeMode.GrowAndShrink,Visible=false,Margin=new Padding(0,6,0,0),Padding=new Padding(0)};
        Func<string> timerSummary=()=>{
            int h=(int)hours.Value,m=h>=24?0:(int)minutes.Value,s=h>=24?0:(int)seconds.Value;
            return h>0?string.Format("{0:D2}:{1:D2}:{2:D2}",h,m,s):string.Format("{0:D2}:{1:D2}",m,s);
        };
        var timerToggle=new Button{AutoSize=true,Height=34,Font=new Font(WorkspaceTypography.Family,11f,FontStyle.Bold),Padding=new Padding(10,4,10,4),Margin=new Padding(0)};
        StyleNeutral(timerToggle);
        Action refreshTimerToggle=()=>{timerToggle.Text=(timerBody.Visible?"▾ 课堂倒计时 · ":"▸ 课堂倒计时 · ")+timerSummary();};
        timerToggle.Click+=(s,e)=>{timerBody.Visible=!timerBody.Visible;refreshTimerToggle();};
        timerCard.Controls.Add(timerToggle);
        timerCard.Controls.Add(timerBody);
        var presetRow=Row();timerBody.Controls.Add(presetRow);
        foreach(int presetSec in new[]{60,180,300,600,900,3600,86400}){
            int p=presetSec;
            var pb=new Button{Text=p>=3600?(p/3600)+" 小时":(p/60)+" 分钟",AutoSize=true,Height=30,Padding=new Padding(8,0,8,0),Margin=new Padding(0,0,6,0)};
            pb.Click+=(s,e)=>{hours.Value=p/3600;minutes.Value=(p%3600)/60;seconds.Value=0;};
            presetRow.Controls.Add(pb);
        }
        hours.ValueChanged+=(s,e)=>{bool cap=hours.Value>=24;if(cap){if(minutes.Value!=0)minutes.Value=0;if(seconds.Value!=0)seconds.Value=0;}minutes.Enabled=!cap;seconds.Enabled=!cap;refreshTimerToggle();};
        minutes.ValueChanged+=(s,e)=>refreshTimerToggle();
        seconds.ValueChanged+=(s,e)=>refreshTimerToggle();
        refreshTimerToggle();
        var timerRow=Row();timerBody.Controls.Add(timerRow);
        // 滚轮式三列拨盘（支持鼠标滚轮上下拨动、点击上下项步进，同时与 NumericUpDown 偏好同步）。
        Func<NumericUpDown,string,Panel> makeDrum=(num,unit)=>{
            int maxVal=(int)num.Maximum;
            var drum=new Panel{Width=86,Height=96,Margin=new Padding(0,0,10,0),BorderStyle=BorderStyle.FixedSingle,Cursor=Cursors.Hand};
            var prevLbl=new Label{Dock=DockStyle.Top,Height=28,TextAlign=ContentAlignment.MiddleCenter,ForeColor=Color.Gray};
            var curLbl=new Label{Dock=DockStyle.Fill,TextAlign=ContentAlignment.MiddleCenter,Font=new Font(Font.FontFamily,13f,FontStyle.Bold)};
            var nextLbl=new Label{Dock=DockStyle.Bottom,Height=28,TextAlign=ContentAlignment.MiddleCenter,ForeColor=Color.Gray};
            drum.Controls.Add(curLbl);drum.Controls.Add(prevLbl);drum.Controls.Add(nextLbl);
            Action stepUp=()=>{if(!num.Enabled)return;int v=(int)num.Value;num.Value=v<=0?maxVal:v-1;};
            Action stepDown=()=>{if(!num.Enabled)return;int v=(int)num.Value;num.Value=v>=maxVal?0:v+1;};
            Action paint=()=>{
                int v=(int)num.Value,p=v<=0?maxVal:v-1,n=v>=maxVal?0:v+1;
                prevLbl.Text=p.ToString("00")+" "+unit;
                curLbl.Text=v.ToString("00")+" "+unit;
                nextLbl.Text=n.ToString("00")+" "+unit;
                curLbl.ForeColor=num.Enabled?ForeColor:Color.Gray;
            };
            prevLbl.Click+=(s,e)=>stepUp();
            nextLbl.Click+=(s,e)=>stepDown();
            MouseEventHandler onWheel=(s,e)=>{
                if(e.Delta>0)stepUp();else if(e.Delta<0)stepDown();
                if(e is HandledMouseEventArgs hm)hm.Handled=true;
            };
            drum.MouseWheel+=onWheel;prevLbl.MouseWheel+=onWheel;curLbl.MouseWheel+=onWheel;nextLbl.MouseWheel+=onWheel;
            drum.MouseEnter+=(s,e)=>drum.Focus();
            num.ValueChanged+=(s,e)=>paint();
            num.EnabledChanged+=(s,e)=>paint();
            paint();
            return drum;
        };
        timerRow.Controls.Add(makeDrum(hours,"时"));
        timerRow.Controls.Add(makeDrum(minutes,"分"));
        timerRow.Controls.Add(makeDrum(seconds,"秒"));
        timerRow.Controls.Add(bell);
        var r=Row();timerBody.Controls.Add(r);
        var tStart=ActionButton(r,"开始倒计时",()=>{
            int total=(int)hours.Value*3600+(hours.Value>=24?0:(int)minutes.Value*60+(int)seconds.Value);
            if(total<1||total>86400)throw new Exception("倒计时时长需在 1 秒至 24 小时之间。");
            return Scene("K"+(bell.Checked?"1":"0")+total);
        });StylePrimary(tStart);
        ActionButton(r,"暂停 / 继续",()=>Scene("KP"));ActionButton(r,"加一分钟",()=>Scene("KA"));
        var tCancel=ActionButton(r,"取消倒计时",()=>Scene("KC"));StyleDanger(tCancel);
        var diagCard=Card(tools,"播报自检");
        var diagRow=Row();diagCard.Controls.Add(diagRow);
        ActionButton(diagRow,"声音设备自检",async()=>{var v=(await Plan("diag")).Split('|');if(v.Length<7||v[0]!="D1")throw new Exception("白板未提供自检结果。");MessageBox.Show(this,"输出设备："+v[5]+"（"+v[1]+" 个）\n中文朗读："+(v[2]=="1"?"正常":"不可用")+"\n播报音量："+v[3]+"%\n系统音量："+v[4]+"%\n系统静音："+(v[6]=="1"?"是":v[6]=="0"?"否":"未知"),"声音设备自检");});
        var testBtn=ActionButton(diagRow,"试播一句中文",()=>Scene("I同学们好，这是课堂白板中文试音。"));StyleTint(testBtn);
        var quietCard=Card(tools,"免打扰模式");
        var qTime=Row();quietCard.Controls.Add(qTime);
        Add(qTime,"开始时间",quietFrom);Add(qTime,"结束时间",quietTo);
        var qBtns=Row();quietCard.Controls.Add(qBtns);
        var qNow=ActionButton(qBtns,"立即开启免打扰",async()=>{await Api("quiet",Utf("now"));status.Text="免打扰已立即开启，直到手动关闭。";});StylePrimary(qNow);
        ActionButton(qBtns,"查看免打扰",async()=>{var v=(await Api("quiet")).Split('|');int a=int.Parse(v[0]),b=int.Parse(v[1]);bool manual=v.Length>=4&&v[3].Trim()!="0";quietFrom.Value=DateTime.Today.AddMinutes(a);quietTo.Value=DateTime.Today.AddMinutes(b);var daily=a==b?"":("每日 "+quietFrom.Text+" 至 "+quietTo.Text+"（UTC 偏移 "+v[2]+" 分钟）");status.Text=manual?(daily==""?"免打扰已立即开启（直到手动关闭）。":"免打扰已立即开启；"+daily+"。"):(daily==""?"免打扰已关闭。":"免打扰："+daily+"。");});
        var qSave=ActionButton(qBtns,"保存时段",async()=>{var a=quietFrom.Value.Hour*60+quietFrom.Value.Minute;var b=quietTo.Value.Hour*60+quietTo.Value.Minute;if(a==b)throw new Exception("起止时间须不同。");await Api("quiet",Utf(a+"|"+b+"|"+(int)TimeZoneInfo.Local.GetUtcOffset(DateTime.Now).TotalMinutes));status.Text="已保存每日免打扰时段。";});StyleTint(qSave);
        var qOff=ActionButton(qBtns,"关闭免打扰",async()=>{await Api("quiet",Utf("0|0|0"));status.Text="免打扰已关闭。";});StyleDanger(qOff);
        var repeatCard=Card(plan,"循环与高级设置");
        Add(repeatCard,"至少展示秒数",hold);Add(repeatCard,"重复方式",cycle);Choices(cycle,"仅一次","每周","单周","双周");
        foreach(var name in new[]{"一","二","三","四","五","六","日"})days.Items.Add("周"+name,days.Items.Count<5);
        Add(repeatCard,"循环星期",days);Add(repeatCard,"循环截止日期",until);Add(repeatCard,"跳过日期（YYYY-MM-DD，空格分隔）",skip);
        ActionButton(repeatCard,"接在所选任务同一时间",()=>{var it=tasks.SelectedItem as Item;if(it==null)throw new Exception("请先刷新并选择任务。");due.Value=DateTimeOffset.FromUnixTimeSeconds(it.Due).LocalDateTime;cycle.SelectedIndex=0;return Task.CompletedTask;});
    }
    void RefreshTargets(){
        filling=true;try{targets.Items.Clear();var q=search.Text.Trim();foreach(Item it in rooms.Items)
            if((it.Name+" "+it.Id).IndexOf(q,StringComparison.OrdinalIgnoreCase)>=0)targets.Items.Add(it,checkedIds.Contains(it.Id));
        }finally{filling=false;}
    }
    string ShelfDirectory(){
        if(key==""||origin==null)throw new Exception("请先登录。");
        using(var h=SHA256.Create()){
            var dir=Path.Combine(Path.GetDirectoryName(saved),"ClassBoardTeacher",BitConverter.ToString(h.ComputeHash(Utf(origin.AbsoluteUri+"\n"+loginOwner))).Replace("-",""));
            Directory.CreateDirectory(dir);return dir;}
    }
    string Entry(string name,string ext){
        if(string.IsNullOrWhiteSpace(name)||name.Length>60)throw new Exception("请输入 1 至 60 字的名称。");
        string file=BitConverter.ToString(Utf(name)).Replace("-","");if(file.Length>185)throw new Exception("名称过长，请缩短。");
        return Path.Combine(ShelfDirectory(),file+ext);
    }
    void LoadShelves(){foreach(var pair in new[]{Tuple.Create(groups,".group"),Tuple.Create(templates,".template")}){
        pair.Item1.Items.Clear();foreach(var f in Directory.GetFiles(ShelfDirectory(),"*"+pair.Item2)){using(var rd=new BinaryReader(File.OpenRead(f)))pair.Item1.Items.Add(rd.ReadString());}
        if(pair.Item1.Items.Count>0)pair.Item1.SelectedIndex=0;
    }}
    void ShelfButtons(FlowLayoutPanel p,string title,ComboBox box,bool group){
        Add(p,title,box);var r=Row();p.Controls.Add(r);
        foreach(var verb in new[]{"保存","载入","删除"})ActionButton(r,verb+title,()=>{
            string n=verb=="保存"?shelfName.Text.Trim():box.SelectedItem as string;string path=Entry(n,group?".group":".template");
            if(verb=="删除"){if(MessageBox.Show(this,"删除 "+n+"？",title,MessageBoxButtons.YesNo)==DialogResult.Yes)File.Delete(path);}
            else if(verb=="保存"){
                if(File.Exists(path)&&MessageBox.Show(this,"覆盖 "+n+"？",title,MessageBoxButtons.YesNo)!=DialogResult.Yes)return Task.CompletedTask;
                using(var m=new MemoryStream())using(var w=new BinaryWriter(m)){w.Write(n);
                    if(group){if(checkedIds.Count==0)throw new Exception("请先勾选教室。");w.Write(string.Join(",",checkedIds));}
                    else {var bytes=Content();w.Write(mode.SelectedIndex);w.Write((int)count.Value);w.Write(bytes.Length);w.Write(bytes);}
                    w.Flush();Atomic(path,m.ToArray());}
            }else using(var rd=new BinaryReader(File.OpenRead(path))){
                rd.ReadString();if(group){checkedIds.Clear();foreach(var id in rd.ReadString().Split(','))checkedIds.Add(id);RefreshTargets();SaveTeacherTargets();}
                else{int k=rd.ReadInt32(),c=rd.ReadInt32(),length=rd.ReadInt32();if(k<0||k>=5||c<0||c>10||length<0||length>7*1024*1024)throw new Exception("模板无效。");
                    var bytes=rd.ReadBytes(length);if(bytes.Length!=length)throw new Exception("模板文件不完整。");mode.SelectedIndex=k;count.Value=c;
                    if(k==2){using(var stream=new MemoryStream(bytes))using(var im=Image.FromStream(stream)){ResetImage();preview.Image=new Bitmap(im);}photo=bytes;}
                    else if(k==3){recordingFiles.SelectedIndex=-1;UseVoice(bytes,n);}else message.Text=Encoding.UTF8.GetString(bytes);}
                SelectPage("多班群发");
            }
            LoadShelves();return Task.CompletedTask;
        });
    }
    string AskName(string caption,string value){
        using(var f=new Form{Text=caption,Width=380,Height=150,StartPosition=FormStartPosition.CenterParent,BackColor=IosBg,Padding=new Padding(14)}){
            var field=new TextBox{Dock=DockStyle.Top,Text=value,MaxLength=40};
            var ok=new PressButton{Text="保存",Dock=DockStyle.Bottom,Height=38,DialogResult=DialogResult.OK};StylePrimary(ok);
            f.Controls.Add(field);f.Controls.Add(ok);f.AcceptButton=ok;StyleOwnedWindow(f);
            return f.ShowDialog(this)==DialogResult.OK?field.Text.Trim():null;}
    }
    static string FormatRoomName(string id,string label){if(string.IsNullOrEmpty(label)||label==id)return id;string tag="（"+id+"）";return label.EndsWith(tag)?label:label+tag;}
    void ApplyAliases(){foreach(Item it in rooms.Items){var p=Entry(it.Id,".alias");if(File.Exists(p))it.Name=FormatRoomName(it.Id,File.ReadAllText(p).Trim());}}
    Task RenameRoom(){EnsureRoom();var it=Selected(rooms);var name=AskName("本机教室备注",it.Name);if(!string.IsNullOrEmpty(name)){Atomic(Entry(it.Id,".alias"),Utf(name));it.Name=FormatRoomName(it.Id,name);int i=rooms.SelectedIndex;rooms.Items[i]=it;rooms.SelectedIndex=i;RefreshTargets();}return Task.CompletedTask;}
    byte[] Content(){return mode.SelectedIndex==2?Require(photo,"请先选择图片。"):mode.SelectedIndex==3?Require(audio,"请先录音或选择音频。"):Utf(TextValue());}
    async Task Broadcast(string op){
        EnsureRoom();var dest=rooms.Items.Cast<Item>().Where(i=>checkedIds.Contains(i.Id)).ToArray();
        if(dest.Length==0)throw new Exception("请先勾选目标教室或载入分组。");
        int k=mode.SelectedIndex;var bytes=op=="send"?Content():new byte[0];
        string action=new[]{"read","text","photo","audio","scene"}[k],voice=op=="voice"?Selected(voices).Id:"";
        var checks=new List<string>();foreach(var it in dest){try{checks.Add(it.Name+" · "+State(await Api("status",room:it)));}catch{checks.Add(it.Name+" · 状态未知");}}
        if(!Review(op,bytes,checks))return;
        if(op=="send"&&k==4)bytes=Utf("I").Concat(bytes).ToArray();
        if(op=="send"&&k==0&&count.Value>0){action="readn";bytes=Utf((count.Value-1).ToString()).Concat(bytes).ToArray();}
        var results=new List<string>();foreach(var it in dest){try{if(op=="send")await Send(action,bytes,it);else await Api(op=="hide"?"hide":"plan",op=="voice"?Utf("voice|"+voice):null,room:it);
            results.Add(it.Name+" · "+(op=="send"?status.Text:"白板已确认"));}catch(Exception ex){results.Add(it.Name+" · "+ex.Message);}}
        MessagePanel("逐班结果",string.Join("\n",results),580,430);
    }
    bool Review(string op,byte[] bytes,List<string> checks){
        using(var f=new Form{Text="发送预览",Width=550,Height=465,StartPosition=FormStartPosition.CenterParent,BackColor=IosBg})
        using(var sounds=new System.Media.SoundPlayer()){
            var p=Column();p.Dock=DockStyle.Fill;f.Controls.Add(p);
            p.Controls.Add(new Label{AutoSize=true,MaximumSize=new Size(480,0),Text=string.Join("、",checks)});
            p.Controls.Add(new Label{AutoSize=true,Text=op=="send"?mode.Text+" · "+(mode.SelectedIndex==4?"立即插播":ttl.Text):op=="hide"?"停止展示":"应用音色"});
            if(op=="send"){if(mode.SelectedIndex==2)p.Controls.Add(new PictureBox{Image=preview.Image,Size=new Size(410,185),SizeMode=PictureBoxSizeMode.Zoom});
                else if(mode.SelectedIndex==3){var b=new PressButton{Text="试听",AutoSize=true};StyleTint(b);sounds.Stream=new MemoryStream(bytes);b.Click+=(s,e)=>sounds.Play();p.Controls.Add(b);}
                else p.Controls.Add(new TextBox{Text=Encoding.UTF8.GetString(bytes),ReadOnly=true,Multiline=true,Size=new Size(420,110)});}
            var actions=Row();p.Controls.Add(actions);
            var go=new PressButton{Text="确认",AutoSize=true,DialogResult=DialogResult.OK};StylePrimary(go);
            var cancel=new PressButton{Text="取消",AutoSize=true,DialogResult=DialogResult.Cancel};StyleNeutral(cancel);
            actions.Controls.Add(go);actions.Controls.Add(cancel);f.CancelButton=cancel;
            StyleOwnedWindow(f);
            return f.ShowDialog(this)==DialogResult.OK;
        }
    }
    List<long> Occurrences(){
        if(cycle.SelectedIndex==0)return new List<long>{new DateTimeOffset(due.Value).ToUnixTimeSeconds()};
        var start=due.Value;int span=(until.Value.Date-start.Date).Days;
        if(span<0||span>366||days.CheckedIndices.Count==0)throw new Exception("请选择循环星期和一年内的截止日期。");
        var exceptions=new HashSet<DateTime>();foreach(var s in skip.Text.Split(new[]{' ','，',',',';','\n'},StringSplitOptions.RemoveEmptyEntries)){
            DateTime d;if(!DateTime.TryParseExact(s,"yyyy-MM-dd",CultureInfo.InvariantCulture,DateTimeStyles.None,out d))throw new Exception("跳过日期格式为 YYYY-MM-DD。");exceptions.Add(d.Date);}
        var dates=new List<long>();for(int i=0;i<=span;i++){var d=start.AddDays(i);int day=((int)d.DayOfWeek+6)%7, week=(i+((int)start.DayOfWeek+6)%7)/7;
            if(days.GetItemChecked(day)&&!exceptions.Contains(d.Date)&&(cycle.SelectedIndex==1||week%2==cycle.SelectedIndex-2))dates.Add(new DateTimeOffset(d).ToUnixTimeSeconds());}
        if(dates.Count==0)throw new Exception("范围内没有符合条件的日期。");return dates;
    }
}
