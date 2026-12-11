using System;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Windows.Forms;

sealed partial class Teacher {
    const int ClassroomFileChunk=1048576;
    const long ClassroomFileLimit=256L*ClassroomFileChunk;

    void AddFilePage(){
        var page=Page("发送文件","把视频、课件或其他文件发送到当前教室白板的 Windows「下载」文件夹");
        var card=Card(page,"文件送达");
        var progress=new Label{AutoSize=true,ForeColor=IosMuted,Text="每次选择一个文件，最大 256 MB。"};
        var actions=Row();
        card.Controls.Add(actions);card.Controls.Add(progress);
        Item target=null;
        string transferId="",session="";
        var check=new PressButton{Text="查看保存状态",AutoSize=true,Enabled=false};
        StyleTint(check);
        var choose=ActionButton(actions,"选择并发送文件",async()=>{
            EnsureRoom();
            if(localRoom)throw new Exception("发送文件需要连接学校服务器。");
            var room=Selected(rooms);
            using(var picker=new OpenFileDialog{Title="发送文件到 "+room.Name,Filter="所有文件|*.*"}){
                if(picker.ShowDialog(this)!=DialogResult.OK)return;
                progress.Text="正在准备文件…";
                check.Enabled=false;
                transferId="";
                try{
                    transferId=await UploadClassroomFile(room,picker.FileName,value=>progress.Text=value);
                    target=room;session=key;check.Enabled=true;
                    progress.Text="文件已上传。白板保存后可在这里查看结果。";
                    status.Text=progress.Text;
                }catch(Exception ex){progress.Text=ex.Message;throw;}
            }
        });
        StylePrimary(choose);
        actions.Controls.Add(check);
        check.Click+=async(s,e)=>{
            if(busy||target==null||key!=session||localRoom){
                progress.Text="学校连接已更改，请重新发送文件。";
                return;
            }
            check.Enabled=false;
            try{
                var result=await Api("filestatus",Utf(transferId),room:target);
                progress.Text=result=="saved"?"文件已保存到 "+target.Name+" 白板的「下载」文件夹。":
                    result=="failed"?"白板未能保存文件。请检查白板磁盘与下载文件夹权限。":
                    "文件已上传，等待 "+target.Name+" 白板保存。";
            }catch(ApiException ex){
                progress.Text=ex.Code==404?"服务器已没有这条送达记录，请到白板下载文件夹核对。":ex.Message;
            }catch(Exception ex){progress.Text=ex.Message;}
            finally{if(!check.IsDisposed)check.Enabled=true;}
        };
    }

    async Task<string> UploadClassroomFile(Item room,string path,Action<string> report){
        using(var file=new FileStream(path,FileMode.Open,FileAccess.Read,FileShare.Read,ClassroomFileChunk,true)){
            var length=file.Length;
            if(length<1||length>ClassroomFileLimit)throw new IOException("请选择 1 字节至 256 MB 的文件。");
            string id;
            try{
                id=await Api("filebegin",Utf(length.ToString(CultureInfo.InvariantCulture)+"\n"+Path.GetFileName(path)),room:room);
            }catch(ApiException ex){
                if(ex.Reason=="file-busy")throw new IOException("这个教室还有文件等待保存，请稍后重试。");
                if(ex.Reason=="file-name")throw new IOException("文件名不适用于 Windows，请重命名后再发送。");
                if(ex.Code==404)throw new IOException("学校服务器需要更新后才能发送文件。");
                throw;
            }
            if(!Regex.IsMatch(id,"^[0-9a-f]{32}$"))throw new IOException("学校服务器未返回有效的文件编号。");
            long offset=0;
            try{
                var data=new byte[ClassroomFileChunk+32];
                Buffer.BlockCopy(Utf(id),0,data,0,32);
                while(offset<length){
                    int count=await file.ReadAsync(data,32,(int)Math.Min(ClassroomFileChunk,length-offset));
                    if(count==0)throw new IOException("文件已更改，请重新选择。");
                    var packet=count==ClassroomFileChunk?data:new ArraySegment<byte>(data,0,count+32).ToArray();
                    await Api("filechunk",packet,offset.ToString(CultureInfo.InvariantCulture),room);
                    offset+=count;
                    report("正在上传 "+(offset*100/length)+"%");
                }
                await Api("filefinish",Utf(id),room:room);
                return id;
            }catch{
                try{await Api("filecancel",Utf(id),room:room);}catch(Exception){}
                throw;
            }
        }
    }
}
