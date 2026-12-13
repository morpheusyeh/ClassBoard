// 弹窗回复绑定收到消息的教室和序号。教师后来切换工作台班级时，不能改变这条回复的目标。
using System;
using System.Collections.Generic;
using System.Drawing;
using System.Globalization;
using System.Linq;
using System.Speech.Recognition;
using System.Threading.Tasks;
using System.Windows.Forms;

sealed partial class Teacher {
    sealed class InboxMessage {
        public Item Room;
        public long Seq;
        public string Body;
        public override string ToString(){
            return Room.Name+" · #"+Seq+" · "+(Body.Length>26?Body.Substring(0,26)+"…":Body);
        }
    }

    SpeechRecognitionEngine dictating;
    Button DictationButton(TextBox editor,Label notice,int maxLength,Form owner){
        return DictationButton(editor,notice,maxLength,owner,out _);
    }

    Button DictationButton(TextBox editor,Label notice,int maxLength,Form owner,out Action cancel){
        var button=new PressButton{Text="语音转文字",AutoSize=true};
        StyleTint(button);
        SpeechRecognitionEngine engine=null;
        Action release=()=>{
            var used=engine;
            if(used==null)return;
            engine=null;
            if(dictating==used)dictating=null;
            used.Dispose();
        };
        cancel=()=>{
            release();
            button.Text="语音转文字";
            button.Enabled=true;
        };
        owner.FormClosed+=(s,e)=>release();
        button.Click+=(s,e)=>{
            if(engine!=null){
                try{engine.RecognizeAsyncStop();button.Enabled=false;}
                catch(InvalidOperationException){release();button.Text="语音转文字";notice.Text="听写已结束，可以重试。";}
                return;
            }
            if(dictating!=null){notice.Text="另一个输入框正在听写，请先结束。";return;}
            try{
                var available=SpeechRecognitionEngine.InstalledRecognizers();
                var language=available.FirstOrDefault(x=>x.Culture.Name=="zh-CN")
                    ??available.FirstOrDefault(x=>x.Culture.TwoLetterISOLanguageName=="zh")
                    ??available.FirstOrDefault(x=>x.Culture.Equals(CultureInfo.CurrentUICulture));
                if(language==null){notice.Text="请在 Windows 语言设置中安装语音识别，或按 Win+H 使用系统语音输入。";return;}
                engine=new SpeechRecognitionEngine(language);
                dictating=engine;
                var current=engine;
                engine.LoadGrammar(new DictationGrammar());
                engine.SetInputToDefaultAudioDevice();
                engine.InitialSilenceTimeout=TimeSpan.FromSeconds(7);
                engine.RecognizeCompleted+=(sender,result)=>{
                    if(owner.IsDisposed||!owner.IsHandleCreated)return;
                    try{owner.BeginInvoke((Action)(()=>{
                        if(engine!=current||owner.IsDisposed)return;
                        release();
                        button.Enabled=true;button.Text="语音转文字";
                        var spoken=result.Result==null?"":result.Result.Text;
                        if(result.Error!=null){notice.Text="听写失败，请检查麦克风和语音组件。";return;}
                        if(spoken.Length==0){notice.Text="没有识别到文字，可以重试。";return;}
                        var merged=editor.Text.TrimEnd();
                        if(merged.Length>0)merged+=" ";
                        merged+=spoken;
                        if(merged.Length>maxLength){
                            int end=char.IsHighSurrogate(merged[maxLength-1])?maxLength-1:maxLength;
                            merged=merged.Substring(0,end);
                        }
                        editor.Text=merged;
                        editor.SelectionStart=editor.TextLength;
                        notice.Text="听写文字已加入草稿，可继续修改。";
                    }));}catch(InvalidOperationException){}
                };
                button.Text="结束听写";notice.Text="正在听写…";
                engine.RecognizeAsync(RecognizeMode.Single);
            }catch(Exception){
                release();button.Enabled=true;button.Text="语音转文字";
                notice.Text="无法启动语音识别，请检查麦克风和 Windows 语言设置，或按 Win+H。";
            }
        };
        return button;
    }

    async Task<string> ReadReplyWindow(Item room){
        var result=await Api("replywindow",room:room);
        return result=="open"?"白板发消息窗口已打开":result=="closed"?"白板发消息窗口已关闭":
            result=="offline"?"白板离线":"白板发消息窗口状态未知";
    }

    static string ReplyText(string draft){
        return new string(draft.Select(ch=>char.IsControl(ch)?' ':ch).ToArray()).Trim();
    }

    // 重试要沿用原请求的编号。普通窗口回复与全屏展示回复的确认含义不同。
    async Task SendReply(string session,Item room,long source,string nonce,string body,bool display){
        if(key!=session||localRoom)throw new InvalidOperationException("连接已更改，请重新打开消息。");
        var payload=Utf(source.ToString(CultureInfo.InvariantCulture)+"\n"+nonce+"\n"+body);
        string revision=null;
        if(display){
            var state=(await Post("/b/"+room.Id+"/api/status",new System.Net.Http.ByteArrayContent(EmptyRequest))).Split('|');
            if(key!=session||localRoom)throw new InvalidOperationException("连接已更改，请重新打开消息。");
            if(state.Length!=2||state[0]=="offline")throw new InvalidOperationException("白板离线或状态无效。");
            revision=state[1];
        }
        var result=await Api(display?"replydisplay":"reply",payload,revision,room);
        if(result!="reply-saved")throw new InvalidOperationException("未获回复确认。");
    }

    void ReplyPanel(string title,IReadOnlyList<InboxMessage> entries){
        var session=key;
        using(var dlg=new Form{Text=title,Size=new Size(570,480),MinimumSize=new Size(420,400),
            StartPosition=FormStartPosition.CenterParent,MinimizeBox=false,MaximizeBox=false,BackColor=IosBg,Padding=new Padding(14)}){
            var picker=Choice();picker.Dock=DockStyle.Top;picker.AccessibleName="要回复的白板消息";
            picker.Items.AddRange(entries.ToArray());
            var original=new RichTextBox{Dock=DockStyle.Fill,ReadOnly=true,DetectUrls=true,ScrollBars=RichTextBoxScrollBars.Vertical};
            original.LinkClicked+=(s,e)=>OpenMessageLink(e.LinkText);
            var draft=new TextBox{Dock=DockStyle.Bottom,Multiline=true,Height=82,MaxLength=300,
                Visible=false,AccessibleName="回复内容",ScrollBars=ScrollBars.Vertical};
            var line=new Label{Dock=DockStyle.Bottom,Height=44,ForeColor=IosMuted,AutoEllipsis=true};
            var destination=new FlowLayoutPanel{Dock=DockStyle.Bottom,AutoSize=true,Visible=false};
            var windowState=new Label{Text="正在读取白板窗口状态…",AutoSize=true,ForeColor=IosMuted,Margin=new Padding(0,6,12,6)};
            var fullScreen=new CheckBox{Text="全屏展示回复（全班可见）",AutoSize=true,Margin=new Padding(0,6,0,6)};
            destination.Controls.AddRange(new Control[]{windowState,fullScreen});
            var buttons=new FlowLayoutPanel{Dock=DockStyle.Bottom,AutoSize=true};
            var reply=new PressButton{Text="回复",AutoSize=true};StylePrimary(reply);
            fullScreen.CheckedChanged+=(s,e)=>{if(draft.Visible)reply.Text=fullScreen.Checked?"发送全屏回复":"发送回复";};
            var close=new PressButton{Text="关闭",AutoSize=true,DialogResult=DialogResult.Cancel};StyleNeutral(close);
            var dictate=DictationButton(draft,line,300,dlg);dictate.Visible=false;
            buttons.Controls.AddRange(new Control[]{reply,dictate,close});
            dlg.Controls.Add(original);dlg.Controls.Add(picker);dlg.Controls.Add(draft);dlg.Controls.Add(destination);dlg.Controls.Add(line);dlg.Controls.Add(buttons);
            dlg.CancelButton=close;
            picker.SelectedIndexChanged+=(s,e)=>{original.Text=((InboxMessage)picker.SelectedItem).Body;};
            picker.SelectedIndex=0;
            var retryText="";var nonce="";bool retryDisplay=false;
            bool checkingWindow=false;
            using(var windowPoll=new Timer{Interval=2500}){
                Func<Task> refreshWindow=async()=>{
                    if(checkingWindow||!destination.Visible||key!=session)return;
                    var entry=(InboxMessage)picker.SelectedItem;
                    checkingWindow=true;
                    try{
                        var result=await ReadReplyWindow(entry.Room);
                        if(dlg.IsDisposed||!destination.Visible||key!=session||picker.SelectedItem!=entry)return;
                        windowState.Text=result;
                    }catch(Exception){
                        if(!dlg.IsDisposed&&destination.Visible&&picker.SelectedItem==entry)windowState.Text="白板发消息窗口状态未知";
                    }finally{checkingWindow=false;}
                };
                windowPoll.Tick+=async(s,e)=>await refreshWindow();
                reply.Click+=async(s,e)=>{
                    if(!draft.Visible){
                        draft.Visible=dictate.Visible=destination.Visible=true;reply.Text="发送回复";picker.Enabled=false;draft.Focus();
                        fullScreen.Checked=false;
                        line.Text="默认回复到白板发消息窗口。";
                        windowState.Text="正在读取白板窗口状态…";
                        windowPoll.Start();
                        await refreshWindow();
                        return;
                    }
                    if(dictating!=null&&dictate.Text=="结束听写"){line.Text="请先结束听写。";return;}
                    var text=ReplyText(draft.Text);
                    if(text.Length==0){line.Text="请输入回复。";return;}
                    if(key!=session||localRoom){line.Text="连接已更改，请重新打开消息。";return;}
                    var entry=(InboxMessage)picker.SelectedItem;
                    bool display=fullScreen.Checked;
                    if(retryText!=text||retryDisplay!=display){
                        retryText=text;retryDisplay=display;nonce=Guid.NewGuid().ToString("N");
                    }
                    draft.Enabled=reply.Enabled=dictate.Enabled=fullScreen.Enabled=false;
                    line.Text="正在发送…";
                    try{
                        await SendReply(session,entry.Room,entry.Seq,nonce,text,display);
                        if(dlg.IsDisposed)return;
                        windowPoll.Stop();
                        draft.Clear();draft.Visible=dictate.Visible=destination.Visible=false;
                        retryText="";reply.Text="回复";picker.Enabled=true;
                        line.Text=display?"白板已确认全屏展示。":"回复已保存，白板联网后可在发件窗口查看。";
                    }catch(Exception ex){
                        if(!dlg.IsDisposed)line.Text=display?ex.Message:"回复未获确认，请检查连接、教室权限或服务端版本后重试。";
                    }finally{if(!dlg.IsDisposed)draft.Enabled=reply.Enabled=dictate.Enabled=fullScreen.Enabled=true;}
                };
                StyleOwnedWindow(dlg);
                dlg.ShowDialog(this);
            }
        }
    }
}
