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
        // 查询保存回执（优先 fileinfo 获取实际文件名或失败原因，旧版退回 filestatus）；返回 true 表示已有最终结果。
        Func<Item,bool,string,string,Task<bool>> queryReceipt=async(room,direct,id,sess)=>{
            string state="",detail="";
            try{
                var info=await ClassroomFile(room,direct,"fileinfo",Utf(id));
                int nl=info.IndexOf('\n');
                state=nl>=0?info.Substring(0,nl):info;
                detail=nl>=0?info.Substring(nl+1):"";
            }catch(ApiException ex){
                if(ex.Code!=404&&ex.Code!=400)throw;
                state=await ClassroomFile(room,direct,"filestatus",Utf(id));
            }
            if(progress.IsDisposed||transferId!=id||key!=sess)return true;
            if(state=="saved"){
                var text=detail!=""?"已保存到 "+room.Name+" 白板：下载\\"+detail:"文件已保存到 "+room.Name+" 白板的「下载」文件夹。";
                SetNotice(progress,text,NoticeTone.Success);SetNotice(status,text,NoticeTone.Success);
                return true;
            }
            if(state=="failed"){
                string reason=detail=="disk-full"?"白板磁盘空间不足。":
                    detail=="denied"?"白板没有下载文件夹的写入权限，或同名文件被占用。":
                    detail=="name"?"文件名无效，Windows 不允许保存。":
                    detail=="write"?"写入文件时出错。":"请检查白板磁盘与下载文件夹权限。";
                var text="白板未能保存文件："+reason;
                SetNotice(progress,text,NoticeTone.Error);SetNotice(status,text,NoticeTone.Error);
                return true;
            }
            var wait="文件已上传，等待 "+room.Name+" 白板保存。";
            SetNotice(progress,wait,NoticeTone.Progress);
            return false;
        };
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
                    string doneId=transferId;bool doneLocal=deliveredLocally;
                    bool settled=false;
                    try{settled=await queryReceipt(room,doneLocal,doneId,sendingSession);}
                    catch{
                        var text=doneLocal?"文件已保存到白板的「下载」文件夹。":"文件已上传。白板保存后可在这里查看结果。";
                        var tone=doneLocal?NoticeTone.Success:NoticeTone.Progress;
                        SetNotice(progress,text,tone);SetNotice(status,text,tone);
                    }
                    // 学校中转由白板后台领取，自动轮询约 2 分钟以便及时收到落盘回执。
                    if(!doneLocal&&!settled){
                        Task.Run(async()=>{
                            for(int i=0;i<40;i++){
                                await Task.Delay(3000);
                                if(IsDisposed||transferId!=doneId||key!=sendingSession)return;
                                try{
                                    var tcs=new TaskCompletionSource<bool>();
                                    BeginInvoke((Action)(async()=>{
                                        try{tcs.TrySetResult(await queryReceipt(room,false,doneId,sendingSession));}
                                        catch{tcs.TrySetResult(false);}
                                    }));
                                    if(await tcs.Task)return;
                                }catch{return;}
                            }
                        });
                    }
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
                await queryReceipt(target,deliveredLocally,transferId,session);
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
