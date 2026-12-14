// 主题切换需要保留按钮的原有用途色。反复切换时以初始样式为基准，避免颜色逐次偏移。
using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Windows.Forms;
using Microsoft.Win32;

sealed partial class Teacher {
    sealed class PressButton : Button {
        bool mouseDown, spaceDown;
        protected override void OnMouseDown(MouseEventArgs e){
            base.OnMouseDown(e);
            mouseDown=e.Button==MouseButtons.Left;Invalidate();
        }
        protected override void OnMouseUp(MouseEventArgs e){mouseDown=false;Invalidate();base.OnMouseUp(e);}
        protected override void OnMouseCaptureChanged(EventArgs e){
            if(!Capture){mouseDown=false;Invalidate();}
            base.OnMouseCaptureChanged(e);
        }
        protected override void OnMouseEnter(EventArgs e){if(mouseDown)Invalidate();base.OnMouseEnter(e);}
        protected override void OnMouseLeave(EventArgs e){if(mouseDown)Invalidate();base.OnMouseLeave(e);}
        protected override void OnKeyDown(KeyEventArgs e){if(e.KeyCode==Keys.Space){spaceDown=true;Invalidate();}base.OnKeyDown(e);}
        protected override void OnKeyUp(KeyEventArgs e){if(e.KeyCode==Keys.Space){spaceDown=false;Invalidate();}base.OnKeyUp(e);}
        protected override void OnLostFocus(EventArgs e){spaceDown=false;Invalidate();base.OnLostFocus(e);}
        protected override void OnPaint(PaintEventArgs e){
            base.OnPaint(e);
            if(!Enabled||!(spaceDown||mouseDown&&ClientRectangle.Contains(PointToClient(System.Windows.Forms.Cursor.Position))))return;
            using(var inset=new Pen(SystemInformation.HighContrast?ForeColor:Color.FromArgb(96,Color.Black),2f))
                e.Graphics.DrawLine(inset,2,2,Width-3,2);
        }
    }
    readonly ComboBox themeChoice=Choice(), fontChoice=Choice(), menuChoice=Choice();
    float MenuPoints { get { return menuChoice.SelectedIndex>0?10f+menuChoice.SelectedIndex*2:12f*fontScale; } }
    readonly Dictionary<Control,Tuple<Color,Color,Font>> originalStyles=new Dictionary<Control,Tuple<Color,Color,Font>>();
    readonly Dictionary<Button,Tuple<Color,Color>> originalButtonColors=new Dictionary<Button,Tuple<Color,Color>>();
    readonly Dictionary<Font,Font> scaledFonts=new Dictionary<Font,Font>();
    bool darkMode;
    float fontScale { get { return 1f+.15f*Math.Max(0,fontChoice.SelectedIndex); } }
    bool WantsDark(){
        if(themeChoice.SelectedIndex!=0)return themeChoice.SelectedIndex==2;
        return Convert.ToString(Registry.GetValue(@"HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize","AppsUseLightTheme",1))=="0";
    }
    void InitAppearance(Control card){
        Add(card,"界面皮肤",themeChoice);Add(card,"界面字号",fontChoice);Add(card,"菜单字号",menuChoice);
        Choices(menuChoice,"跟随界面","12 磅","14 磅","16 磅");
        Choices(themeChoice,"跟随系统","浅色","夜间");Choices(fontChoice,"标准","大","更大","特大");
        string path=saved+".appearance";
        try{
            var values=File.ReadAllLines(path);
            if(values.Length>=2){
                int a,b;
                if(int.TryParse(values[0],out a)&&a>=0&&a<3)themeChoice.SelectedIndex=a;
                if(int.TryParse(values[1],out b)&&b>=0&&b<4)fontChoice.SelectedIndex=b;
                if(values.Length>=3&&int.TryParse(values[2],out int m)&&m>=0&&m<4)menuChoice.SelectedIndex=m;
            }
        }catch(IOException){}
        RememberStyles(this);
        EventHandler changed=(s,e)=>{
            try{Atomic(path,Utf(themeChoice.SelectedIndex+"\n"+fontChoice.SelectedIndex+"\n"+menuChoice.SelectedIndex));}
            catch(IOException){status.Text="无法保存外观设置。";}
            ApplyAppearance();
        };
        themeChoice.SelectedIndexChanged+=changed;fontChoice.SelectedIndexChanged+=changed;menuChoice.SelectedIndexChanged+=changed;
        poll.Tick+=(s,e)=>{if(WantsDark()!=darkMode)ApplyAppearance();};
        ApplyAppearance();
        FormClosed+=(s,e)=>{foreach(var f in scaledFonts.Values)f.Dispose();};
    }
    static void CopyDraft(object sender,KeyEventArgs e){
        var field=(TextBox)sender;
        if(e.KeyData!= (Keys.Control|Keys.C)||field.SelectionLength!=0||field.TextLength==0||
            field.UseSystemPasswordChar||field.PasswordChar!='\0')return;
        int caret=field.SelectionStart;
        field.SelectAll();
        field.Copy();
        field.Select(caret,0);
        e.SuppressKeyPress=true;
    }
    void RememberStyles(Control c,bool apply=false){
        var input=c as TextBox;
        if(input!=null&&!input.ReadOnly&&!input.UseSystemPasswordChar&&input.PasswordChar=='\0'){
            input.ShortcutsEnabled=true;
            input.KeyDown-=CopyDraft;
            input.KeyDown+=CopyDraft;
        }
        originalStyles[c]=Tuple.Create(c.BackColor,c.ForeColor,c.Font);
        var button=c as Button;
        if(button!=null)RememberButtonColors(button);
        if(apply)c.Disposed+=(s,e)=>{
            originalStyles.Remove(c);
            if(button!=null)originalButtonColors.Remove(button);
        };
        // Capture inherited fonts and colors before styling the parent.
        foreach(Control child in c.Controls)RememberStyles(child,apply);
        if(apply)ApplyControlAppearance(c);
    }
    void RememberButtonColors(Button button){
        if(button.FlatStyle==FlatStyle.Flat)
            originalButtonColors[button]=Tuple.Create(button.FlatAppearance.MouseOverBackColor,button.FlatAppearance.MouseDownBackColor);
    }
    void RefreshControlAppearance(Control control){
        Tuple<Color,Color,Font> style;
        if(!originalStyles.TryGetValue(control,out style))return;
        originalStyles[control]=Tuple.Create(control.BackColor,control.ForeColor,style.Item3);
        var button=control as Button;
        if(button!=null)RememberButtonColors(button);
        ApplyControlAppearance(control);
    }
    Color Background(Color c){
        if(!darkMode||c.A==0||c.GetBrightness()<.55f)return c;
        if(c.B>c.R+8)return Color.FromArgb(39,56,75);
        if(c.R>c.G+10)return Color.FromArgb(69,43,45);
        return c.ToArgb()==Color.White.ToArgb()||c.ToArgb()==SystemColors.Window.ToArgb()
            ?Color.FromArgb(31,44,54):Color.FromArgb(23,34,42);
    }
    Color Foreground(Color c){
        if(!darkMode||c.GetBrightness()>.76f)return c;
        return c.GetSaturation()>.45f?ControlPaint.LightLight(c):Color.FromArgb(227,236,242);
    }
    void ApplyControlAppearance(Control c){
        var style=originalStyles[c];
        c.BackColor=Background(style.Item1);c.ForeColor=c is Label&&c.Tag is NoticeTone tone?NoticeColor(tone):Foreground(style.Item2);
        Font f=style.Item3;
        if(fontScale!=1&&!scaledFonts.TryGetValue(style.Item3,out f)){
            f=new Font(style.Item3.FontFamily,style.Item3.Size*fontScale,style.Item3.Style);
            scaledFonts[style.Item3]=f;
        }
        c.Font=f;
        if(c is LinkLabel link)link.LinkColor=darkMode?Color.FromArgb(150,208,255):IosBlue;
        var button=c as Button;
        Tuple<Color,Color> colors;
        if(button==null||!originalButtonColors.TryGetValue(button,out colors))return;
        bool useDarkColors=darkMode&&style.Item1.GetBrightness()>.55f;
        button.FlatAppearance.MouseOverBackColor=useDarkColors?ControlPaint.Light(button.BackColor,.1f):colors.Item1;
        button.FlatAppearance.MouseDownBackColor=useDarkColors?ControlPaint.Dark(button.BackColor,.15f):colors.Item2;
    }
    void ApplyAppearance(){
        darkMode=WantsDark();
        using(var font=new Font(WorkspaceTypography.Family,MenuPoints,FontStyle.Bold)){
            int needed=TextRenderer.MeasureText("白板画面",font).Width+90+SystemInformation.VerticalScrollBarWidth;
            workspaceLayout.ColumnStyles[0].Width=Math.Max(216,needed);
        }
        nav.Invalidate();
        var oldFonts=scaledFonts.Values.ToArray();scaledFonts.Clear();
        foreach(var c in originalStyles.Keys.ToArray())if(!c.IsDisposed)ApplyControlAppearance(c);
        foreach(var font in oldFonts)font.Dispose();
        Invalidate(true);
        foreach(Form window in OwnedForms)window.Invalidate(true);
    }
    void StyleOwnedWindow(Form window){
        window.SuspendLayout();
        try{
            window.Font=originalStyles[this].Item3;
            RememberStyles(window,true);
        }finally{window.ResumeLayout(true);}
    }
    void MessagePanel(string title,string text,int width,int height){
        using(var dlg=new Form{Text=title,Size=new Size(width,height),StartPosition=FormStartPosition.CenterParent,
            MinimizeBox=false,MaximizeBox=false,BackColor=IosBg,Padding=new Padding(14)}){
            var body=new TextBox{ReadOnly=true,Multiline=true,ScrollBars=ScrollBars.Vertical,Dock=DockStyle.Fill,
                BackColor=IosCard,ForeColor=IosInk,Text=text};
            var ok=new PressButton{Text="关闭",Dock=DockStyle.Bottom,Height=44,DialogResult=DialogResult.OK};
            StylePrimary(ok);
            dlg.Controls.Add(body);dlg.Controls.Add(ok);dlg.CancelButton=ok;dlg.AcceptButton=ok;
            StyleOwnedWindow(dlg);
            dlg.ShowDialog(this);
        }
    }
}
