// 预览缩放只改变绘制区域。保存时沿用下载的原始图片，避免把屏幕尺寸写回文件。
using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Globalization;
using System.IO;
using System.Threading.Tasks;
using System.Windows.Forms;

sealed partial class Teacher {
    Task<byte[]> ReadInboxPhoto(InboxPhoto photo){
        return ApiBytes("inboximage",Utf(photo.Seq.ToString(CultureInfo.InvariantCulture)),room:new Item{Id=photo.Room});
    }

    static void SaveInboxPhoto(IWin32Window owner,InboxPhoto photo,byte[] bytes){
        bool png=bytes.Length>0&&bytes[0]==137;
        using(var picker=new SaveFileDialog{
            FileName="ClassBoard-"+photo.Seq+(png?".png":".jpg"),
            Filter=png?"PNG 图片|*.png":"JPEG 图片|*.jpg"
        })
            if(picker.ShowDialog(owner)==DialogResult.OK)File.WriteAllBytes(picker.FileName,bytes);
    }

    void ShowInboxPhoto(InboxPhoto photo,byte[] bytes){
        using(var stream=new MemoryStream(bytes,false))
        using(var image=Image.FromStream(stream))
        using(var dialog=new Form{
            Text="白板图片 · "+photo.Title, ClientSize=new Size(850,600), MinimumSize=new Size(430,320),
            StartPosition=FormStartPosition.CenterParent, ShowInTaskbar=false, BackColor=IosBg
        })
        using(var canvas=new InboxPhotoViewport(image)){
            var toolbar=new FlowLayoutPanel{Dock=DockStyle.Bottom,AutoSize=true,BackColor=IosCard,Padding=new Padding(12,6,12,6)};
            var larger=new PressButton{Text="放大 +",AutoSize=true};
            var smaller=new PressButton{Text="缩小 −",AutoSize=true};
            var fit=new PressButton{Text="适应窗口",AutoSize=true};
            var save=new PressButton{Text="保存原图",AutoSize=true};
            var close=new PressButton{Text="关闭",AutoSize=true,DialogResult=DialogResult.Cancel};
            foreach(var button in new[]{larger,smaller,fit,close})StyleNeutral(button);
            StylePrimary(save);
            larger.Click+=(s,e)=>canvas.Zoom(1.25);
            smaller.Click+=(s,e)=>canvas.Zoom(0.8);
            fit.Click+=(s,e)=>canvas.Fit();
            save.Click+=(s,e)=>{
                try{SaveInboxPhoto(dialog,photo,bytes);}
                catch(Exception ex) when(ex is IOException||ex is UnauthorizedAccessException){
                    MessageBox.Show(dialog,"原图未能保存："+ex.Message,"保存原图",MessageBoxButtons.OK,MessageBoxIcon.Warning);
                }
            };
            toolbar.Controls.AddRange(new Control[]{larger,smaller,fit,save,close});
            dialog.Controls.Add(canvas);
            dialog.Controls.Add(toolbar);
            dialog.CancelButton=close;
            dialog.Shown+=(s,e)=>canvas.Focus();
            canvas.MouseEnter+=(s,e)=>canvas.Focus();
            StyleOwnedWindow(dialog);
            dialog.ShowDialog(this);
        }
    }

    sealed class InboxPhotoViewport : Control {
        readonly Image picture;
        double zoom=1;
        PointF offset;
        Point? dragStart;

        internal InboxPhotoViewport(Image image){
            picture=image;
            Dock=DockStyle.Fill;
            BackColor=Color.FromArgb(18,21,25);
            AccessibleName="白板图片，可用滚轮缩放，按住左键拖动";
            DoubleBuffered=true;
            TabStop=true;
            SetStyle(ControlStyles.Selectable|ControlStyles.ResizeRedraw,true);
        }

        SizeF ScaledSize(){
            double fit=Math.Min(1,Math.Min((double)ClientSize.Width/picture.Width,(double)ClientSize.Height/picture.Height));
            return new SizeF((float)(picture.Width*fit*zoom),(float)(picture.Height*fit*zoom));
        }

        void Position(float x,float y){
            var size=ScaledSize();
            offset=new PointF(
                size.Width<=ClientSize.Width?(ClientSize.Width-size.Width)/2:Math.Max(ClientSize.Width-size.Width,Math.Min(0,x)),
                size.Height<=ClientSize.Height?(ClientSize.Height-size.Height)/2:Math.Max(ClientSize.Height-size.Height,Math.Min(0,y)));
            Invalidate();
        }

        internal void Fit(){
            zoom=1;
            Position(0,0);
        }

        internal void Zoom(double factor){Zoom(factor,new Point(ClientSize.Width/2,ClientSize.Height/2));}

        void Zoom(double factor,Point anchor){
            double next=Math.Max(1,Math.Min(8,zoom*factor));
            float ratio=(float)(next/zoom);
            zoom=next;
            Position(anchor.X-(anchor.X-offset.X)*ratio,anchor.Y-(anchor.Y-offset.Y)*ratio);
        }

        protected override void OnResize(EventArgs e){
            base.OnResize(e);
            if(picture!=null)Position(offset.X,offset.Y);
        }

        protected override void OnPaint(PaintEventArgs e){
            base.OnPaint(e);
            if(ClientSize.Width<1||ClientSize.Height<1)return;
            e.Graphics.InterpolationMode=InterpolationMode.HighQualityBicubic;
            e.Graphics.DrawImage(picture,new RectangleF(offset,ScaledSize()));
        }

        protected override void OnMouseWheel(MouseEventArgs e){
            base.OnMouseWheel(e);
            Zoom(Math.Pow(1.25,e.Delta/120.0),e.Location);
        }

        protected override void OnMouseDown(MouseEventArgs e){
            base.OnMouseDown(e);
            if(e.Button!=MouseButtons.Left)return;
            Focus();
            dragStart=e.Location;
            Capture=true;
        }

        protected override void OnMouseMove(MouseEventArgs e){
            base.OnMouseMove(e);
            if(!dragStart.HasValue)return;
            var previous=dragStart.Value;
            Position(offset.X+e.X-previous.X,offset.Y+e.Y-previous.Y);
            dragStart=e.Location;
        }

        protected override void OnMouseUp(MouseEventArgs e){
            base.OnMouseUp(e);
            if(e.Button==MouseButtons.Left)Capture=false;
        }

        protected override void OnMouseCaptureChanged(EventArgs e){
            base.OnMouseCaptureChanged(e);
            if(!Capture)dragStart=null;
        }
    }
}
