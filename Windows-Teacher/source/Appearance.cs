using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Windows.Forms;
using Microsoft.Win32;

sealed partial class Teacher {
    readonly ComboBox themeChoice=Choice(), fontChoice=Choice();
    readonly Dictionary<Control,Tuple<Color,Color,Font>> originalStyles=new Dictionary<Control,Tuple<Color,Color,Font>>();
    readonly Dictionary<Font,Font> scaledFonts=new Dictionary<Font,Font>();
    bool darkMode;
    float fontScale { get { return 1f+.15f*Math.Max(0,fontChoice.SelectedIndex); } }
    bool WantsDark(){
        if(themeChoice.SelectedIndex!=0)return themeChoice.SelectedIndex==2;
        return Convert.ToString(Registry.GetValue(@"HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize","AppsUseLightTheme",1))=="0";
    }
    void InitAppearance(Control card){
        Add(card,"主题",themeChoice);Add(card,"界面字号",fontChoice);
        Choices(themeChoice,"跟随系统","浅色","夜间");Choices(fontChoice,"标准","大","更大");
        string path=saved+".appearance";
        try{
            var values=File.ReadAllLines(path);
            if(values.Length==2){
                int a,b;
                if(int.TryParse(values[0],out a)&&a>=0&&a<3)themeChoice.SelectedIndex=a;
                if(int.TryParse(values[1],out b)&&b>=0&&b<3)fontChoice.SelectedIndex=b;
            }
        }catch(IOException){}
        RememberStyles(this);
        EventHandler changed=(s,e)=>{
            try{Atomic(path,Utf(themeChoice.SelectedIndex+"\n"+fontChoice.SelectedIndex));}
            catch(IOException){status.Text="无法保存外观设置。";}
            ApplyAppearance();
        };
        themeChoice.SelectedIndexChanged+=changed;fontChoice.SelectedIndexChanged+=changed;
        poll.Tick+=(s,e)=>{if(WantsDark()!=darkMode)ApplyAppearance();};
        ApplyAppearance();
        FormClosed+=(s,e)=>{foreach(var f in scaledFonts.Values)f.Dispose();};
    }
    void RememberStyles(Control c){
        originalStyles[c]=Tuple.Create(c.BackColor,c.ForeColor,c.Font);
        foreach(Control child in c.Controls)RememberStyles(child);
    }
    Color Background(Color c){
        if(!darkMode||c.GetBrightness()<.55f)return c;
        if(c.B>c.R+8)return Color.FromArgb(39,56,75);
        if(c.R>c.G+10)return Color.FromArgb(69,43,45);
        return c.ToArgb()==Color.White.ToArgb()?Color.FromArgb(38,38,41):Color.FromArgb(29,30,33);
    }
    Color Foreground(Color c){
        if(!darkMode||c.GetBrightness()>.76f)return c;
        return c.GetSaturation()>.45f?ControlPaint.LightLight(c):Color.Gainsboro;
    }
    void ApplyAppearance(){
        darkMode=WantsDark();
        var oldFonts=scaledFonts.Values.ToArray();scaledFonts.Clear();
        foreach(var entry in originalStyles){
            var c=entry.Key;var style=entry.Value;
            if(c.IsDisposed)continue;
            c.BackColor=Background(style.Item1);c.ForeColor=Foreground(style.Item2);
            Font f=style.Item3;
            if(fontScale!=1&&!scaledFonts.TryGetValue(style.Item3,out f)){
                f=new Font(style.Item3.FontFamily,style.Item3.Size*fontScale,style.Item3.Style);
                scaledFonts[style.Item3]=f;
            }
            c.Font=f;
        }
        foreach(var font in oldFonts)font.Dispose();
        Invalidate(true);
    }
    void MessagePanel(string title,string text,int width,int height){
        using(var dlg=new Form{Text=title,Size=new Size(width,height),StartPosition=FormStartPosition.CenterParent,
            MinimizeBox=false,MaximizeBox=false,Font=Font}){
            var body=new TextBox{ReadOnly=true,Multiline=true,ScrollBars=ScrollBars.Vertical,Dock=DockStyle.Fill,
                BackColor=Background(Color.White),ForeColor=Foreground(Color.Black),Text=text};
            var ok=new Button{Text="关闭",Dock=DockStyle.Bottom,Height=42,DialogResult=DialogResult.OK,
                BackColor=Background(IosFill),ForeColor=Foreground(IosInk)};
            dlg.Controls.Add(body);dlg.Controls.Add(ok);dlg.CancelButton=ok;dlg.AcceptButton=ok;
            dlg.ShowDialog(this);
        }
    }
}
