// 向下载目录投递文件与在白板展示媒体是不同操作。上传结束后还需区分待领取和已保存。
using System;
using System.Globalization;
using System.Net.Http;
using System.Text;
using System.Threading;
using System.IO;
using System.Linq;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Windows.Forms;

sealed partial class Teacher {
    const int ClassroomFileChunk=1048576;
    const int ClassroomLocalFileMiB=2048,ClassroomRelayFileMiB=512;

    void AddFilePage(){
        var page=Page("发送文件","把视频、课件或其他文件发送到当前教室白板的 Windows「下载」文件夹");
        var card=Card(page,"文件送达");
        var progress=new Label{AutoSize=true,ForeColor=IosMuted,Text="每次选择一个文件。局域网直传最多 2048 MiB，学校服务器中转最多 512 MiB。"};
        var actions=Row();
        card.Controls.Add(actions);card.Controls.Add(progress);
        Item target=null;
        string transferId="",session="";
        bool deliveredLocally=false;
        var check=new PressButton{Text="查看保存状态",AutoSize=true,Enabled=false};
        StyleTint(check);
        var choose=ActionButton(actions,"选择并发送文件",async()=>{
            EnsureRoom();
            var room=Selected(rooms);
            using(var picker=new OpenFileDialog{Title="发送文件到 "+room.Name,Filter="所有文件|*.*"}){
                if(picker.ShowDialog(this)!=DialogResult.OK)return;
                SetNotice(progress,"正在准备文件…",NoticeTone.Progress);
                check.Enabled=false;
                transferId="";
                try{
                    string sendingSession=key;
                    deliveredLocally=await SupportsLocalFiles(room);
                    if(key!=sendingSession)throw new OperationCanceledException();
                    transferId=await UploadClassroomFile(room,picker.FileName,deliveredLocally,value=>SetNotice(progress,value,NoticeTone.Progress));
                    target=room;session=key;check.Enabled=true;
                    var text=deliveredLocally?"文件已保存到白板的「下载」文件夹。":"文件已上传。白板保存后可在这里查看结果。";
                    var tone=deliveredLocally?NoticeTone.Success:NoticeTone.Progress;
                    SetNotice(progress,text,tone);SetNotice(status,text,tone);
                }catch(Exception ex){SetNotice(progress,ex.Message,NoticeTone.Error);throw;}
            }
        });
        StylePrimary(choose);
        actions.Controls.Add(check);
        check.Click+=async(s,e)=>{
            if(busy||target==null||key!=session){
                SetNotice(progress,"连接已更改，请重新发送文件。",NoticeTone.Error);
                return;
            }
            check.Enabled=false;
            try{
                var result=await ClassroomFile(target,deliveredLocally,"filestatus",Utf(transferId));
                SetNotice(progress,result=="saved"?"文件已保存到 "+target.Name+" 白板的「下载」文件夹。":
                    result=="failed"?"白板未能保存文件。请检查白板磁盘与下载文件夹权限。":
                    "文件已上传，等待 "+target.Name+" 白板保存。",
                    result=="saved"?NoticeTone.Success:result=="failed"?NoticeTone.Error:NoticeTone.Progress);
            }catch(ApiException ex){
                SetNotice(progress,ex.Code==404?"送达记录已过期，请到白板下载文件夹核对。":ex.Message,NoticeTone.Error);
            }catch(Exception ex){SetNotice(progress,ex.Message,NoticeTone.Error);}
            finally{if(!check.IsDisposed)check.Enabled=true;}
        };
    }

    // 仅发现同网地址还不足以发送文件，需要确认白板实现直传协议。
    async Task<bool> SupportsLocalFiles(Item room){
        if(localRoom)return true;
        try{return await ClassroomFile(room,true,"filefeatures",EmptyRequest)=="file1";}
        catch(IOException){return false;}catch(HttpRequestException){return false;}
        catch(ApiException){return false;}catch(OperationCanceledException){return false;}
    }

    async Task<string> ClassroomFile(Item room,bool direct,string action,byte[] body,int? offset=null){
        if(!direct||localRoom)return await Api(action,body,offset?.ToString(CultureInfo.InvariantCulture),room);
        var server=origin;var account=key;
        var route=await BoardLan("/b/"+room.Id+"/api/");
        if(origin!=server||account!=key)throw new OperationCanceledException();
        if(route==null)throw new IOException("局域网连接已失效。请重试。");
        using(var deadline=new CancellationTokenSource(TimeSpan.FromSeconds(15))){
            var reply=await route.Exchange(lanHttp,action,body,offset,deadline.Token);
            string value=Encoding.UTF8.GetString(reply.Body);
            if(reply.Code!=200)throw new ApiException(reply.Code,value,
                value=="storage"?"白板未能保存文件。请检查白板磁盘与下载文件夹权限。":"白板未能完成文件操作。");
            return value;
        }
    }

    // 先按选定路径核对大小。正在发送的文件属于该次传输，不能把局域网编号直接用于学校中转。
    async Task<string> UploadClassroomFile(Item room,string path,bool direct,Action<string> report){
        using(var file=new FileStream(path,FileMode.Open,FileAccess.Read,FileShare.Read,ClassroomFileChunk,true)){
            var length=file.Length;
            int limitMiB=direct?ClassroomLocalFileMiB:ClassroomRelayFileMiB;
            if(length<1||length>(long)limitMiB*ClassroomFileChunk)
                throw new IOException(direct?"局域网直传每个文件最多 2048 MiB，文件不能为空。":
                                             "学校服务器中转每个文件最多 512 MiB。大文件请连接白板所在的局域网。");
            string id,account=key;
            try{
                id=await ClassroomFile(room,direct,"filebegin",Utf(length.ToString(CultureInfo.InvariantCulture)+"\n"+Path.GetFileName(path)));
            }catch(ApiException ex){
                if(ex.Reason=="file-busy")throw new IOException("这个教室还有文件等待保存，请稍后重试。");
                if(ex.Reason=="file-name")throw new IOException("文件名不适用于 Windows，请重命名后再发送。");
                if(ex.Code==404)throw new IOException(direct?"请更新白板程序后再走局域网发送文件。":"学校服务器需要更新后才能发送文件。");
                throw;
            }
            if(!Regex.IsMatch(id,"^[0-9a-f]{32}$"))throw new IOException("未收到有效的文件编号。");
            long offset=0;
            try{
                var data=new byte[ClassroomFileChunk+32];
                Buffer.BlockCopy(Utf(id),0,data,0,32);
                while(offset<length){
                    if(key!=account)throw new OperationCanceledException();
                    int count=await file.ReadAsync(data,32,(int)Math.Min(ClassroomFileChunk,length-offset));
                    if(count==0)throw new IOException("文件已更改，请重新选择。");
                    var packet=count==ClassroomFileChunk?data:new ArraySegment<byte>(data,0,count+32).ToArray();
                    await ClassroomFile(room,direct,"filechunk",packet,(int)offset);
                    offset+=count;
                    report("正在上传 "+(offset*100/length)+"%");
                }
                if(key!=account)throw new OperationCanceledException();
                await ClassroomFile(room,direct,"filefinish",Utf(id));
                return id;
            }catch{
                if(key==account){try{await ClassroomFile(room,direct,"filecancel",Utf(id));}catch(Exception){}}
                throw;
            }
        }
    }
}
