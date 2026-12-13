// 私有字体依赖加载它的字体集合。控件仍在绘制时不能提前释放字体资源。
using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Text;
using System.IO;
using System.Reflection;
using System.Runtime.InteropServices;

sealed class WorkspaceTypography : IDisposable {
    [DllImport("gdi32.dll")]
    static extern IntPtr AddFontMemResourceEx(IntPtr font,uint size,IntPtr reserved,out uint count);
    [DllImport("gdi32.dll")]
    static extern bool RemoveFontMemResourceEx(IntPtr font);

    readonly PrivateFontCollection collection=new PrivateFontCollection();
    readonly List<IntPtr> buffers=new List<IntPtr>(), registrations=new List<IntPtr>();

    public static FontFamily Family {get;private set;}=SystemFonts.MessageBoxFont.FontFamily;
    public WorkspaceTypography(){
        foreach(string file in new[]{"ClassBoardSans-Regular.ttf","ClassBoardSans-Bold.ttf"}){
            using(var stream=Assembly.GetExecutingAssembly().GetManifestResourceStream(file)){
                if(stream==null)continue;
                using(var data=new MemoryStream()){
                    stream.CopyTo(data);byte[] bytes=data.ToArray();
                    var memory=Marshal.AllocHGlobal(bytes.Length);buffers.Add(memory);
                    Marshal.Copy(bytes,0,memory,bytes.Length);
                    try{
                        collection.AddMemoryFont(memory,bytes.Length);
                        uint count;
                        var handle=AddFontMemResourceEx(memory,(uint)bytes.Length,IntPtr.Zero,out count);
                        if(handle!=IntPtr.Zero)registrations.Add(handle);
                    }catch(ArgumentException){}
                }
            }
        }
        foreach(var family in collection.Families){
            if(family.IsStyleAvailable(FontStyle.Regular)&&family.IsStyleAvailable(FontStyle.Bold)){
                Family=family;
                break;
            }
        }
    }
    public void Dispose(){
        var selected=Family;
        Family=SystemFonts.MessageBoxFont.FontFamily;
        if(selected.Name=="ClassBoard Sans")selected.Dispose();
        collection.Dispose();
        foreach(var handle in registrations)RemoveFontMemResourceEx(handle);
        foreach(var memory in buffers)Marshal.FreeHGlobal(memory);
    }
}
