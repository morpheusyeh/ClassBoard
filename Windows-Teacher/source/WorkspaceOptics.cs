// 过渡动画只改变视觉状态。相邻页面快速切换时应以最后一次选中的页面为准。
using System;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;
using System.Windows.Forms;

sealed partial class Teacher {
    [DllImport("user32.dll",EntryPoint="SystemParametersInfoW")]
    static extern bool WorkspaceSystemParameters(uint command,uint parameter,out int value,uint update);

    static bool WorkspaceMotion(){
        int value;
        return !SystemInformation.HighContrast&&WorkspaceSystemParameters(0x1042,0,out value,0)&&value!=0;
    }

    static void WorkspaceField(Graphics g,Rectangle r,bool dark,Color background){
        if(r.Width<2||r.Height<2)return;
        using(var paper=new SolidBrush(background))g.FillRectangle(paper,r);
        if(SystemInformation.HighContrast)return;
        var colors=dark?new[]{Color.FromArgb(62,84,105),Color.FromArgb(90,68,49),Color.FromArgb(46,85,78),Color.FromArgb(59,70,91)}:
                        new[]{Color.FromArgb(191,221,244),Color.FromArgb(252,222,194),Color.FromArgb(185,225,211),Color.FromArgb(211,225,244)};
        float w=r.Width,h=r.Height;
        var lights=new[]{new RectangleF(-w*.40f,-h*.60f,w*1.10f,h*1.28f),new RectangleF(w*.45f,-h*.54f,w*.99f,h*1.18f),
                         new RectangleF(-w*.48f,h*.35f,w*1.2f,h*1.05f),new RectangleF(w*.42f,h*.45f,w*1.02f,h*1.10f)};
        for(int i=0;i<lights.Length;i++){
            using(var path=new GraphicsPath()){
                path.AddEllipse(lights[i]);
                using(var light=new PathGradientBrush(path)){
                    light.CenterColor=Color.FromArgb(dark?104:150,colors[i]);
                    light.SurroundColors=new[]{Color.FromArgb(0,colors[i])};
                    g.FillPath(light,path);
                }
            }
        }
    }

    static void GlassSurface(Graphics g,Rectangle bounds,Color surface,bool isAccent,int radius=16){
        if(bounds.Width<=3||bounds.Height<=4)return;
        var r=new Rectangle(bounds.X+1,bounds.Y+1,bounds.Width-3,bounds.Height-4);
        bool dark=surface.GetBrightness()<.5;
        g.SmoothingMode=SmoothingMode.AntiAlias;
        radius=Math.Min(radius,Math.Max(1,Math.Min(r.Width,r.Height)/2));
        using(var outline=PillPath(r,radius)){
            var rim=dark?Color.FromArgb(73,92,105):Color.FromArgb(172,197,215);
            using(var fill=new LinearGradientBrush(r,
                dark?ControlPaint.Light(surface,.13f):ControlPaint.LightLight(surface),surface,90f))
                g.FillPath(fill,outline);
            if(!SystemInformation.HighContrast){
                var clip=g.Save();
                g.SetClip(outline);
                using(var wash=new LinearGradientBrush(r,Color.Transparent,
                    Color.FromArgb(isAccent?(dark?55:56):(dark?18:24),isAccent?IosBlue:Color.FromArgb(106,158,199)),90f))
                    g.FillRectangle(wash,r);
                g.Restore(clip);
                using(var shine=new Pen(dark?Color.FromArgb(108,137,154):Color.White,1.3f)){
                    g.DrawLine(shine,r.Left+radius,r.Top+1,r.Right-radius,r.Top+1);
                    g.DrawLine(shine,r.Left+1,r.Top+radius,r.Left+1,r.Bottom-radius);
                }
            }
            using(var pen=new Pen(rim))g.DrawPath(pen,outline);
        }
    }

    sealed class WorkspaceFlow : FlowLayoutPanel {
        readonly bool surface;
        public WorkspaceFlow(bool surface=false){this.surface=surface;DoubleBuffered=true;ResizeRedraw=true;}
        protected override void OnPaintBackground(PaintEventArgs e){
            if(SystemInformation.HighContrast){e.Graphics.Clear(SystemColors.Window);return;}
            if(surface){
                e.Graphics.Clear(Parent?.BackColor??BackColor);
                GlassSurface(e.Graphics,ClientRectangle,BackColor,false);
            }else WorkspaceField(e.Graphics,ClientRectangle,BackColor.GetBrightness()<.5f,BackColor);
        }
    }

    long navTransition;
    Timer navTransitionClock;
    float NavTransitionScale {
        get {
            if(navTransition==0)return 1f;
            var t=Math.Min(1,(Stopwatch.GetTimestamp()-navTransition)/(Stopwatch.Frequency*.20));
            return (float)(1-.08*Math.Pow(1-t,3));
        }
    }
    void AnimateNavigation(){
        if(!WorkspaceMotion()){navTransition=0;nav.Invalidate();return;}
        navTransition=Stopwatch.GetTimestamp();
        if(navTransitionClock==null){
            navTransitionClock=new Timer{Interval=16};
            navTransitionClock.Tick+=(s,e)=>{
                if(NavTransitionScale>=.9999){navTransition=0;navTransitionClock.Stop();}
                int index=nav.SelectedIndex;
                if(index>=0&&index<nav.Items.Count)nav.Invalidate(nav.GetItemRectangle(index));
            };
            FormClosed+=(s,e)=>navTransitionClock.Dispose();
        }
        navTransitionClock.Start();
        nav.Invalidate();
    }
}
