// 内嵌视频铺满播放区域并保留工作台导航。通话连接状态与视频窗口布局分别维护。
using System;
using System.IO;
using System.Linq;
using System.Drawing;
using System.Drawing.Imaging;
using System.Net;
using System.Net.Http;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using NAudio.Wave;
using AForge.Video;
using AForge.Video.DirectShow;

sealed partial class Teacher {
    bool streaming,rtcActive,closeAfterCall,askedWebView2Install;
    CancellationTokenSource streamStop;
    readonly PictureBox classroom=new PictureBox{Dock=DockStyle.Fill,SizeMode=PictureBoxSizeMode.Zoom,BackColor=Color.Black};
    readonly Label connectionNote=new Label{Dock=DockStyle.Bottom,Height=30,ForeColor=Color.FromArgb(108,108,112),TextAlign=ContentAlignment.MiddleLeft};
    readonly CheckBox callMic=new CheckBox{Text="开启教师端麦克风（默认关闭）",Checked=false,AutoSize=true,Margin=new Padding(6,8,8,4)};
    readonly Label callTxBadge=new Label{Text="通道：未连接",AutoSize=true,Padding=new Padding(10,6,10,6),Margin=new Padding(6,5,6,4),BackColor=Color.FromArgb(238,238,242),ForeColor=Color.FromArgb(108,108,112),Font=new Font(WorkspaceTypography.Family,9f,FontStyle.Bold)};
    readonly Label callStateBadge=new Label{Text="通话未连接",AutoSize=true,Padding=new Padding(10,6,10,6),Margin=new Padding(6,5,6,4),Font=new Font(WorkspaceTypography.Family,9f,FontStyle.Bold)};
    void SetCallState(string text,NoticeTone tone){
        callStateBadge.BackColor=tone==NoticeTone.Success?Color.FromArgb(229,246,237):IosBlueSoft;
        SetNotice(callStateBadge,text,tone);
        if(originalStyles.TryGetValue(callStateBadge,out var style)){
            originalStyles[callStateBadge]=Tuple.Create(callStateBadge.BackColor,style.Item2,style.Item3);
            ApplyControlAppearance(callStateBadge);
        }
    }
    Label popTxBadge;
    Panel callStageHost;
    TableLayoutPanel workspaceLayout;
    Panel workspaceSidebar;
    TabPage callPage;
    Button callFocusButton;
    bool callFocused;
    Form callPopout;
    Control poppedStageView;
    Action resetCallUi=()=>{};
    void SetCallFocus(bool full){
        callFocused=full;
        if(callStageHost==null||callStageHost.IsDisposed)return;
        callStageHost.Padding=full?Padding.Empty:new Padding(0,10,0,4);
        callFocusButton.Text=full?"退出全屏":"全屏画面";
    }
    protected override bool ProcessCmdKey(ref Message msg,Keys keyData){
        if(callFocused&&keyData==Keys.Escape){SetCallFocus(false);return true;}
        return base.ProcessCmdKey(ref msg,keyData);
    }
    void SetCallTx(string text,int kind){
        Color bg=kind==1?Color.FromArgb(255,243,224):kind==2?IosBlueSoft:Color.FromArgb(238,238,242);
        Color fg=kind==1?Color.FromArgb(178,80,0):kind==2?IosBlue:IosMuted;
        callTxBadge.Text=text;callTxBadge.BackColor=bg;callTxBadge.ForeColor=fg;RefreshControlAppearance(callTxBadge);
        if(popTxBadge!=null&&!popTxBadge.IsDisposed){popTxBadge.Text=text;popTxBadge.ForeColor=kind==1?Color.FromArgb(255,179,64):Color.FromArgb(180,210,255);}
    }
    void StopEmbeddedWebRtc(){
        if(!rtcActive)return;
        rtcActive=false;
        SetCallFocus(false);
        if(callPopout!=null&&!callPopout.IsDisposed)callPopout.Close();
        StopEmbeddedWebRtcCore();
        SetCallTx("通道：未连接",0);
        SetCallState("通话已结束",NoticeTone.Progress);
        rooms.Enabled=true;
        resetCallUi();
        connectionNote.Text="内置 WebRTC 通话已结束。";
    }
    void AddCalls(){
        var tab=callPage=new TabPage("实时通话"){BackColor=IosBg,Padding=new Padding(16,12,16,12)};
        tabs.TabPages.Add(tab);
        var bar=new FlowLayoutPanel{Dock=DockStyle.Top,AutoSize=true,WrapContents=true,BackColor=IosCard,Padding=new Padding(12,8,12,8),Margin=Padding.Empty};
        bar.Paint+=PaintSurface;
        var rtcBtn=new PressButton{Text="WebRTC 视频通话",AutoSize=true};StylePrimary(rtcBtn);bar.Controls.Add(rtcBtn);
        var camBtn=new PressButton{Text="HTTPS 视频 + 语音",AutoSize=true};StyleTint(camBtn);bar.Controls.Add(camBtn);
        var voiceBtn=new PressButton{Text="双向语音通话",AutoSize=true};StyleGreen(voiceBtn);bar.Controls.Add(voiceBtn);
        var speakBtn=new PressButton{Text="单向实时讲话",AutoSize=true};StyleNeutral(speakBtn);bar.Controls.Add(speakBtn);
        var popBtn=new PressButton{Text="独立大窗",AutoSize=true};StyleTint(popBtn);popBtn.Click+=(s,e)=>ToggleCallPopout();bar.Controls.Add(popBtn);
        callFocusButton=new PressButton{Text="全屏画面",AutoSize=true};StyleNeutral(callFocusButton);
        callFocusButton.Click+=(s,e)=>SetCallFocus(!callFocused);

        Action resetCallBtns=()=>{
            rtcBtn.Text="WebRTC 视频通话";StylePrimary(rtcBtn);rtcBtn.Enabled=true;
            camBtn.Text="HTTPS 视频 + 语音";StyleTint(camBtn);camBtn.Enabled=true;
            voiceBtn.Text="双向语音通话";StyleGreen(voiceBtn);voiceBtn.Enabled=true;
            speakBtn.Text="单向实时讲话";StyleNeutral(speakBtn);speakBtn.Enabled=true;
        };
        resetCallUi=resetCallBtns;
        Func<Button,int,string,Func<Task>> bindToggle=(btn,mode,stopText)=>async()=>{
            if(streaming){CancelStream();return;}
            if(rtcActive){StopEmbeddedWebRtc();return;}
            if(busy||mic!=null){status.Text="请先结束录音或等待当前操作完成。";return;}
            btn.Text=stopText;StyleSolidDanger(btn);
            foreach(var other in new[]{rtcBtn,camBtn,voiceBtn,speakBtn})if(other!=btn)other.Enabled=false;
            rooms.Enabled=false;
            SetCallState("正在接通…",NoticeTone.Progress);
            try{await Live(mode);}
            catch(Exception ex){status.Text=ex.GetBaseException().Message;connectionNote.Text=status.Text;SetCallState("通话未连接",NoticeTone.Error);}
            finally{rooms.Enabled=true;resetCallBtns();}
        };
        var onCam=bindToggle(camBtn,2,"■ 结束视频通话");camBtn.Click+=async(s,e)=>await onCam();
        var onVoice=bindToggle(voiceBtn,1,"■ 结束语音通话");voiceBtn.Click+=async(s,e)=>await onVoice();
        var onSpeak=bindToggle(speakBtn,0,"■ 结束实时讲话");speakBtn.Click+=async(s,e)=>await onSpeak();
        rtcBtn.Click+=async(s,e)=>{
            if(rtcActive){StopEmbeddedWebRtc();return;}
            if(streaming){CancelStream();return;}
            if(busy||mic!=null){status.Text="请先结束录音或等待当前操作完成。";return;}
            try{
                EnsureRoom();
                if(localRoom||origin==null||string.IsNullOrEmpty(key))throw new Exception("内置 WebRTC 通话需要先登录学校 HTTPS 服务器。");
                var room=Selected(rooms);
                StopPreview();
                rtcActive=true;
                SetCallState("正在接通…",NoticeTone.Progress);
                rtcBtn.Text="■ 结束 WebRTC 通话";StyleSolidDanger(rtcBtn);
                foreach(var other in new[]{camBtn,voiceBtn,speakBtn})other.Enabled=false;
                rooms.Enabled=false;
                SetCallTx("通道：内置 WebRTC（P2P / TURN / HTTPS 保底）",2);
                connectionNote.Text="正在窗口内启动 "+room.Name+" 的 WebRTC 实时音视频…";
                await StartEmbeddedWebRtcAsync(room,true);
            }catch(Exception ex){
                rtcActive=false;
                SetCallFocus(false);
                StopEmbeddedWebRtcCore();
                SetCallTx("通道：未连接",0);
                rooms.Enabled=true;
                resetCallBtns();
                string msg=ex.GetBaseException().Message;
                if(msg.Contains("WebView2")&&!askedWebView2Install){
                    askedWebView2Install=true;
                    if(MessageBox.Show(this,"当前电脑未安装 Microsoft Edge WebView2 运行时，暂时无法在窗口内使用 WebRTC 视频通话。\n\n本程序已内置官方安装器，是否立即自动安装？（约 20–60 秒，装好后直接进入 WebRTC；点「否」则使用内置 HTTPS 视频）","自动安装 Edge WebView2 运行时",MessageBoxButtons.YesNo,MessageBoxIcon.Information)==DialogResult.Yes){
                        foreach(var b in new[]{rtcBtn,camBtn,voiceBtn,speakBtn})b.Enabled=false;
                        rooms.Enabled=false;
                        status.Text="正在后台安装内置 Edge WebView2 运行时，请稍候…";
                        connectionNote.Text=status.Text;
                        bool ok=await InstallEmbeddedWebView2Async();
                        if(ok&&!IsDisposed&&!localRoom&&origin!=null&&!string.IsNullOrEmpty(key)&&rooms.SelectedItem!=null){
                            try{
                                var r2=Selected(rooms);
                                rtcActive=true;
                                                rtcBtn.Text="■ 结束 WebRTC 通话";StyleSolidDanger(rtcBtn);rtcBtn.Enabled=true;
                                SetCallTx("通道：内置 WebRTC（P2P / TURN / HTTPS 保底）",2);
                                connectionNote.Text="正在窗口内启动 "+r2.Name+" 的 WebRTC 实时音视频…";
                                await StartEmbeddedWebRtcAsync(r2,true);
                                return;
                            }catch(Exception ex2){
                                rtcActive=false;SetCallFocus(false);StopEmbeddedWebRtcCore();SetCallTx("通道：未连接",0);
                                msg=ex2.GetBaseException().Message;
                            }
                        }else if(!ok){
                            msg="Edge WebView2 自动安装未完成";
                        }
                        rooms.Enabled=true;resetCallBtns();
                    }
                }
                status.Text="内置 WebRTC 未就绪（"+msg+"），自动切换内置 HTTPS 视频…";
                connectionNote.Text=status.Text;
                if(!localRoom&&origin!=null&&!string.IsNullOrEmpty(key)&&rooms.SelectedItem!=null){
                    await onCam();
                }
            }
        };
        // 内嵌 WebRTC 模式下同步外层工具栏的麦克风复选框（HTTPS 模式由 Live() 单独监听）。
        callMic.CheckedChanged+=(s,e)=>{if(rtcActive)SyncEmbeddedWebRtcMic(callMic.Checked);};
        bar.Controls.Add(callMic);
        bar.Controls.Add(callTxBadge);
        bar.Controls.Add(callStateBadge);
        SetCallState("通话未连接",NoticeTone.Progress);
        callStageHost=new Panel{Dock=DockStyle.Fill,Padding=new Padding(0,10,0,4),BackColor=IosBg};
        callStageHost.Controls.Add(classroom);
        callFocusButton.Anchor=AnchorStyles.Top|AnchorStyles.Right;
        callFocusButton.Visible=false;
        callStageHost.Controls.Add(callFocusButton);
        callStageHost.Resize+=(s,e)=>callFocusButton.Location=new Point(Math.Max(0,callStageHost.ClientSize.Width-callFocusButton.Width-12),12);
        callFocusButton.SizeChanged+=(s,e)=>callFocusButton.Location=new Point(Math.Max(0,callStageHost.ClientSize.Width-callFocusButton.Width-12),12);
        connectionNote.BackColor=IosBg;
        connectionNote.Text="「WebRTC 视频通话」直接在窗口内播放（自动选择 P2P / TURN / HTTPS 保底）；也可使用「HTTPS 视频 + 语音」。";
        tab.Controls.Add(callStageHost);tab.Controls.Add(bar);tab.Controls.Add(connectionNote);
        tabs.SelectedIndexChanged+=(s,e)=>{if(tabs.SelectedTab!=callPage)SetCallFocus(false);};
        FormClosed+=(s,e)=>{if(callPopout!=null&&!callPopout.IsDisposed)callPopout.Close();DisposeWebRtcView();};
    }
    void ToggleCallPopout(){
        if(callPopout!=null&&!callPopout.IsDisposed){callPopout.Close();return;}
        SetCallFocus(false);
        Control activeView=(rtcActive&&rtcHost!=null&&!rtcHost.IsDisposed)?(Control)rtcHost:classroom;
        var pop=new Form{Text="实时通话画面 · 大窗预览",ClientSize=new Size(1280,740),StartPosition=FormStartPosition.CenterParent,BackColor=Color.Black};
        var bar=new Panel{Dock=DockStyle.Bottom,Height=42,BackColor=MediaToolbar,Padding=new Padding(12,6,12,6)};
        popTxBadge=new Label{Text=callTxBadge.Text,Dock=DockStyle.Left,AutoSize=true,ForeColor=Color.FromArgb(255,179,64),TextAlign=ContentAlignment.MiddleLeft,Padding=new Padding(4,6,8,0),Font=new Font(WorkspaceTypography.Family,9.5f,FontStyle.Bold)};
        var fs=new PressButton{Text="全屏切换",AutoSize=true,Dock=DockStyle.Right};StyleTint(fs);
        var back=new PressButton{Text="返回主窗口",AutoSize=true,Dock=DockStyle.Right};StyleNeutral(back);
        bool isFs=false;
        fs.Click+=(s,e)=>{isFs=!isFs;pop.FormBorderStyle=isFs?FormBorderStyle.None:FormBorderStyle.Sizable;pop.WindowState=isFs?FormWindowState.Maximized:FormWindowState.Normal;fs.Text=isFs?"退出全屏":"全屏切换";};
        back.Click+=(s,e)=>pop.Close();
        bar.Controls.Add(popTxBadge);bar.Controls.Add(back);bar.Controls.Add(fs);
        poppedStageView=activeView;
        callStageHost.Controls.Remove(activeView);
        pop.Controls.Add(bar);StyleOwnedWindow(pop);
        pop.Controls.Add(activeView);activeView.BringToFront();
        pop.FormClosed+=(s,e)=>{
            var v=poppedStageView;poppedStageView=null;
            if(v!=null&&!v.IsDisposed){
                pop.Controls.Remove(v);
                if(!IsDisposed&&!callStageHost.IsDisposed){callStageHost.Controls.Add(v);v.BringToFront();}
            }
            popTxBadge=null;
            callPopout=null;
        };
        callPopout=pop;pop.Show(this);
    }
    void CancelStream(){if(streamStop!=null)streamStop.Cancel();if(rtcActive)StopEmbeddedWebRtc();}
    async Task<byte[]> Call(Item room,string action,string id,byte[] data,CancellationToken token,bool allow404=false){
        using(var timeout=CancellationTokenSource.CreateLinkedTokenSource(token)){
            timeout.CancelAfter(5500);
            using(var req=new HttpRequestMessage(HttpMethod.Post,new Uri(origin,"/b/"+room.Id+"/call/"+action))){
                req.Content=new ByteArrayContent(data);req.Headers.Add("X-Board-Client","1");req.Headers.Add("X-Board-Key",key);
                if(id!=null)req.Headers.Add("X-Device-Session",id);
                using(var reply=await http.SendAsync(req,timeout.Token)){
                    if(allow404&&reply.StatusCode==System.Net.HttpStatusCode.NotFound)return null;
                    if(action=="video"&&reply.StatusCode==System.Net.HttpStatusCode.NoContent)return new byte[0];
                    if(!reply.IsSuccessStatusCode){var why=await reply.Content.ReadAsStringAsync();
                        throw new IOException(why=="camera-off"?"白板当前未启用摄像头。":why=="not-ready"?"白板未在线、通话组件未就绪，或通话已结束。":why=="busy"?"教室正在通话。":"通话失败，请核对教室权限或网络。");}
                    return await reply.Content.ReadAsByteArrayAsync();
                }
            }
        }
    }
    // 采集、接收与窗口生命周期共享本次通话的取消信号。重新接通后旧任务不能清掉新画面。
    async Task Live(int type){
        EnsureRoom();if(type!=0&&localRoom)throw new Exception("双向通话需要登录学校服务器。");
        if(type==0&&!callMic.Checked)throw new Exception("单向实时讲话需要勾选“开启教师端麦克风”。");
        var room=Selected(rooms);StopPreview();var stop=new CancellationTokenSource();streamStop=stop;streaming=true;
        if(type==2){SetCallFocus(true);callFocusButton.Visible=true;callFocusButton.BringToFront();}
        var lockAudio=new object();var pcm=new MemoryStream();string id=null;WaveInEvent input=null;WaveOutEvent output=null;
        var audioFormat=new WaveFormat(16000,16,1);
        var buffer=new BufferedWaveProvider(audioFormat){BufferDuration=TimeSpan.FromMilliseconds(1200),DiscardOnBufferOverflow=true};
        SetCallTx("通道：连接中…",2);
        connectionNote.Text="正在连接 "+room.Name+"…";bool opened=false,split=true;string turnHint="";Exception micFailure=null;
        Func<string> chName=()=>type==0?(localRoom?"局域网 HTTP 单向讲话":"HTTPS 单向讲话"):(split?"HTTPS 双通道":"HTTPS 兼容通道");
        Action refreshBadge=()=>SetCallTx("通道："+chName()+turnHint,1);
        Action stopMic=()=>{if(input!=null){try{input.StopRecording();}catch{}input.Dispose();input=null;}lock(lockAudio){pcm.SetLength(0);pcm.Position=0;}};
        Action startMic=()=>{if(input!=null||stop.IsCancellationRequested)return;
            var rec=new WaveInEvent{WaveFormat=audioFormat,BufferMilliseconds=50,NumberOfBuffers=3};
            rec.DataAvailable+=(s,e)=>{lock(lockAudio){if(stop.IsCancellationRequested||!callMic.Checked)return;
                if(pcm.Length+e.BytesRecorded>16000){pcm.SetLength(0);pcm.Position=0;}pcm.Write(e.Buffer,0,e.BytesRecorded);}};
            rec.RecordingStopped+=(s,e)=>{if(e.Exception!=null&&callMic.Checked){micFailure=e.Exception;stop.Cancel();}};
            rec.StartRecording();input=rec;};
        EventHandler onMicToggle=(s,e)=>{if(!opened||stop.IsCancellationRequested)return;
            if(callMic.Checked){try{startMic();connectionNote.Text="["+chName()+"] 已开启教师端麦克风 · "+room.Name;}catch(Exception ex){callMic.Checked=false;stopMic();connectionNote.Text="无法开启教师端麦克风："+ex.Message;}}
            else{stopMic();if(type==0)stop.Cancel();else connectionNote.Text="["+chName()+"] 已关闭教师端麦克风（仅接收白板声音"+(type==2?"/画面":"")+"）";}};
        callMic.CheckedChanged+=onMicToggle;
        try{
            if(type==0){id=Guid.NewGuid().ToString("N").Substring(0,16);await Send("scene",Utf("B"+(closeImage.Checked?"1":"0")+id),room);}
            else {id=System.Text.Encoding.ASCII.GetString(await Call(room,"start",null,Utf(type==2?"V":"A"),stop.Token));
                if(!System.Text.RegularExpressions.Regex.IsMatch(id,"^[a-f0-9]{32}$"))throw new IOException("会话标识无效。");}
            opened=true;stop.Token.ThrowIfCancellationRequested();
            refreshBadge();
            if(type!=0){
                var _=Task.Run(async()=>{
                    try{
                        var ice=await Call(room,"ice",id,new byte[0],stop.Token,true);
                        if(ice!=null&&ice.Length>0){
                            var txt=System.Text.Encoding.UTF8.GetString(ice);
                            turnHint=txt.Contains("\"turn:")||txt.Contains("\"turns:")?"（服务端 TURN 已启用）":"（服务端未配 TURN）";
                            if(!IsDisposed&&!stop.IsCancellationRequested)BeginInvoke((Action)refreshBadge);
                        }
                    }catch{}
                });
            }
            if(callMic.Checked)startMic();
            if(type!=0){output=new WaveOutEvent{DesiredLatency=140};output.Init(buffer);output.Play();}
            SetCallState(type==2?"视频通话已接通":type==1?"语音通话已接通":"实时讲话已启动",NoticeTone.Success);
            connectionNote.Text="["+chName()+"] "+(type==0?"正在向 "+room.Name+" 实时讲话":"已接入 "+room.Name+(type==2?" · 等待白板共享画面":callMic.Checked?" · 双向语音":" · 仅收听白板语音"));
            var frameTime=DateTime.UtcNow;bool videoStarted=false;
            Action<byte[],int,int> applyFrame=(raw,off,len)=>{
                using(var m=new MemoryStream(raw,off,len))using(var frame=Image.FromStream(m,true,true)){
                    if(frame.Width>2048||frame.Height>2048)throw new IOException("画面尺寸过大。");
                    var bmp=new Bitmap(frame);
                    if(!IsDisposed)BeginInvoke((Action)(()=>{if(stop.IsCancellationRequested){bmp.Dispose();return;}
                        var old=classroom.Image;classroom.Image=bmp;if(old!=null)old.Dispose();
                        connectionNote.Text="["+chName()+"] 视频通话中 · "+room.Name+(callMic.Checked?"":"（教师端静音）");}));
                    else bmp.Dispose();
                }
                frameTime=DateTime.UtcNow;
            };
            Func<Task> runVideo=async()=>{
                while(!stop.IsCancellationRequested&&split){
                    try{
                        var jpg=await Call(room,"video",id,new byte[0],stop.Token,true);
                        if(jpg==null){split=false;if(!IsDisposed)BeginInvoke((Action)refreshBadge);break;}
                        if(jpg.Length>0)applyFrame(jpg,0,jpg.Length);
                        else if((DateTime.UtcNow-frameTime).TotalSeconds>3&&!IsDisposed)
                            BeginInvoke((Action)(()=>{if(!stop.IsCancellationRequested){ClearFrame();connectionNote.Text="["+chName()+"] 正在等待白板共享画面。"+(callMic.Checked?"":"（教师端静音）");}}));
                        await Task.Delay(20,stop.Token);
                    }catch(OperationCanceledException){break;}
                    catch{try{await Task.Delay(400,stop.Token);}catch{break;}}
                }
            };
            var nextTick=DateTime.UtcNow;
            while(!stop.IsCancellationRequested){
                byte[] bytes;
                if(callMic.Checked){lock(lockAudio){bytes=pcm.ToArray();pcm.SetLength(0);pcm.Position=0;}}
                else bytes=new byte[0];
                if(type==0){
                    if(bytes.Length>0)await Api("scene",Utf("C"+id).Concat(bytes).ToArray(),room:room);
                    await Task.Delay(300,stop.Token);continue;
                }
                var packet=new byte[2+bytes.Length];packet[0]=(byte)(bytes.Length>>8);packet[1]=(byte)bytes.Length;Buffer.BlockCopy(bytes,0,packet,2,bytes.Length);
                var result=split?await Call(room,"audio",id,packet,stop.Token,true):await Call(room,"media",id,packet,stop.Token);
                if(result==null){split=false;refreshBadge();result=await Call(room,"media",id,packet,stop.Token);}
                stop.Token.ThrowIfCancellationRequested();
                if(result.Length<3||result[0]!=(type==2?'V':'A'))throw new IOException("收到无效的通话数据。");
                int n=result[1]*256+result[2],off=3+n;
                if(n>16000||(n&1)!=0||off>result.Length||result.Length-off>360000)throw new IOException("收到无效的媒体长度。");
                if(n>0)buffer.AddSamples(result,3,n);
                if(type==2&&split&&!videoStarted){videoStarted=true;var _=Task.Run(runVideo);}
                var micState=callMic.Checked?"":"（教师端静音）";
                if(!split&&type==2&&result.Length>off){applyFrame(result,off,result.Length-off);}
                else if(!split&&type==2&&(DateTime.UtcNow-frameTime).TotalSeconds>3){ClearFrame();connectionNote.Text="["+chName()+"] 正在等待白板共享画面。"+micState;}
                var nowT=DateTime.UtcNow;
                nextTick=nextTick.AddMilliseconds(80);if(nextTick<nowT)nextTick=nowT;
                var waitMs=(int)(nextTick-nowT).TotalMilliseconds;
                if(waitMs>4)await Task.Delay(waitMs,stop.Token);
            }
        }catch(OperationCanceledException){if(!stop.IsCancellationRequested)throw new IOException("教室连接超时。");}
        finally{
            callMic.CheckedChanged-=onMicToggle;
            stop.Cancel();stopMic();if(output!=null){output.Stop();output.Dispose();}
            SetCallFocus(false);
            callFocusButton.Visible=false;
            SetCallTx("通道：未连接",0);
            ClearFrame();connectionNote.Text="通话已结束。";
            SetCallState("通话已结束",NoticeTone.Progress);
            try{if(opened){if(type==0)await Api("scene",Utf("E"+id),room:room);else await Call(room,"end",id,new byte[0],CancellationToken.None);}}catch{connectionNote.Text+=" 白板结束确认未收到。";}
            pcm.Dispose();streamStop=null;streaming=false;stop.Dispose();if(closeAfterCall){closeAfterCall=false;BeginInvoke((Action)Close);}
        }
        if(micFailure!=null)throw new IOException("教师麦克风已断开。",micFailure);
    }
    void ClearFrame(){var old=classroom.Image;classroom.Image=null;if(old!=null)old.Dispose();}
    Task Camera(bool scan){
        var devices=new FilterInfoCollection(FilterCategory.VideoInputDevice);
        if(devices.Count==0)throw new Exception("未找到教师电脑摄像头。");
        using(var f=new Form{Text=scan?"扫码连接教室":"拍照发往白板",Width=580,Height=485,StartPosition=FormStartPosition.CenterParent,BackColor=IosBg,Padding=new Padding(12)})
        using(var screen=new PictureBox{Dock=DockStyle.Fill,SizeMode=PictureBoxSizeMode.Zoom,BackColor=Color.Black})
        using(var timer=new System.Windows.Forms.Timer{Interval=220}){
            var select=Choice();select.Dock=DockStyle.Top;foreach(FilterInfo d in devices)select.Items.Add(d.Name);select.SelectedIndex=0;
            var snap=new PressButton{Dock=DockStyle.Bottom,Text=scan?"识别当前二维码":"使用这张照片",Height=44};StylePrimary(snap);
            f.Controls.Add(screen);f.Controls.Add(select);f.Controls.Add(snap);StyleOwnedWindow(f);
            var sync=new object();Bitmap latest=null,chosen=null;VideoCaptureDevice device=null;string qr=null;
            Action close=()=>{if(device!=null){device.SignalToStop();device.WaitForStop();device=null;}lock(sync){if(latest!=null)latest.Dispose();latest=null;}};
            Action open=()=>{close();device=new VideoCaptureDevice(devices[select.SelectedIndex].MonikerString);
                device.NewFrame+=(s,e)=>{lock(sync){if(latest!=null)latest.Dispose();latest=(Bitmap)e.Frame.Clone();}};device.Start();};
            var reader=new ZXing.BarcodeReader{AutoRotate=true};
            Action<bool> capture=manual=>{if(screen.Image==null)return;if(scan){var hit=reader.Decode((Bitmap)screen.Image);if(hit==null){if(manual)f.Text="未识别，请对准白板二维码";return;}qr=hit.Text;}
                else chosen=new Bitmap(screen.Image);f.DialogResult=DialogResult.OK;};
            timer.Tick+=(s,e)=>{Bitmap next=null;lock(sync){if(latest!=null)next=new Bitmap(latest);}if(next==null)return;var old=screen.Image;screen.Image=next;if(old!=null)old.Dispose();if(scan)capture(false);};
            snap.Click+=(s,e)=>capture(true);select.SelectedIndexChanged+=(s,e)=>open();
            try{open();timer.Start();if(f.ShowDialog(this)==DialogResult.OK){
                if(scan)UseAddress(qr);else using(chosen){var factor=Math.Min(1,2304.0/Math.Max(chosen.Width,chosen.Height));using(var small=new Bitmap(chosen,(int)(chosen.Width*factor),(int)(chosen.Height*factor)))using(var stream=new MemoryStream()){
                    small.Save(stream,ImageFormat.Jpeg);photo=stream.ToArray();ResetImage();preview.Image=new Bitmap(small);}}
            }} finally{timer.Stop();close();if(screen.Image!=null)screen.Image.Dispose();}
        }return Task.CompletedTask;
    }
}
