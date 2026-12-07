package school.classboard.teacher;

import android.Manifest;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.*;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.WindowManager;
import android.widget.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** A foreground-only teacher endpoint for an attended classroom session. */
public final class CallActivity extends Activity {
    private final Object devices = new Object();
    private volatile boolean running, micEnabled = false;
    private boolean foreground, pendingVideo, working, landscape;
    private AudioRecord recorder;
    private AudioTrack speaker;
    private BoardApi api;
    private String room;
    private ImageView screen;
    private TextView status;
    private CheckBox micToggle;
    private Button video,audio,end,rotateBtn;
    private boolean previewOnly,autoStart;

    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private android.graphics.drawable.GradientDrawable pill(int color,int rad){
        android.graphics.drawable.GradientDrawable d=new android.graphics.drawable.GradientDrawable();
        d.setColor(color);d.setCornerRadius(dp(rad));return d;
    }
    @Override public void onCreate(Bundle saved){
        super.onCreate(saved);
        previewOnly=getIntent().getBooleanExtra("previewOnly",false); autoStart=previewOnly;
        landscape=previewOnly;
        if(previewOnly)setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        room=getIntent().getStringExtra("room");
        SharedPreferences p=getSharedPreferences("teacher",MODE_PRIVATE);
        api=new BoardApi(p.getString("origin",""),p.getString("session",""));
        getWindow().setStatusBarColor(0xff000000);getWindow().setNavigationBarColor(0xff000000);
        LinearLayout layout=new LinearLayout(this);layout.setBackgroundColor(0xff000000);
        layout.setPadding(dp(6),dp(4),dp(6),dp(6));layout.setOrientation(LinearLayout.VERTICAL);setContentView(layout);
        LinearLayout topBar=new LinearLayout(this);topBar.setOrientation(LinearLayout.HORIZONTAL);topBar.setPadding(dp(6),dp(2),dp(6),dp(4));
        TextView title=new TextView(this); title.setTextSize(15);title.setTextColor(0xfff5f5f7);title.setTypeface(android.graphics.Typeface.DEFAULT,android.graphics.Typeface.BOLD);
        title.setSingleLine(true);title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setText(getIntent().getStringExtra("label")+(previewOnly?" · 白板画面":" · 实时通话"));
        topBar.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        status=new TextView(this);status.setTextColor(0xffaeaeb2);status.setTextSize(12);status.setSingleLine(true);status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        status.setText(previewOnly?"正在连接白板画面…":"默认关闭麦克风");
        topBar.addView(status);
        layout.addView(topBar,new LinearLayout.LayoutParams(-1,-2));
        screen=new ImageView(this);screen.setScaleType(ImageView.ScaleType.FIT_CENTER);screen.setBackgroundColor(0xff000000);
        if(previewOnly)new PhotoDrag(screen,api,room,cmd->new Thread(cmd,"PhotoDrag").start(),msg->status.setText(msg));
        screen.setContentDescription("白板现场共享画面");
        layout.addView(screen,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout bottom=new LinearLayout(this);bottom.setOrientation(LinearLayout.VERTICAL);bottom.setPadding(dp(4),dp(4),dp(4),0);
        if(!previewOnly){
            LinearLayout optRow=new LinearLayout(this);optRow.setOrientation(LinearLayout.HORIZONTAL);
            micToggle=new CheckBox(this);micToggle.setText("开启手机麦克风");micToggle.setTextColor(0xfff5f5f7);micToggle.setTextSize(13);micToggle.setChecked(false);
            micToggle.setOnCheckedChangeListener((v,checked)->onMicToggle(checked));
            optRow.addView(micToggle,new LinearLayout.LayoutParams(0,-2,1));
            rotateBtn=new Button(this);rotateBtn.setText("横屏观看");rotateBtn.setTextColor(0xfff5f5f7);rotateBtn.setTextSize(12);rotateBtn.setAllCaps(false);
            rotateBtn.setStateListAnimator(null);rotateBtn.setBackground(pill(0xff2c2c2e,10));
            rotateBtn.setPadding(dp(12),dp(4),dp(12),dp(4));rotateBtn.setMinHeight(dp(32));rotateBtn.setMinimumHeight(dp(32));
            rotateBtn.setOnClickListener(v->{
                landscape=!landscape;
                setRequestedOrientation(landscape?android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                rotateBtn.setText(landscape?"竖屏观看":"横屏观看");
            });
            optRow.addView(rotateBtn);
            bottom.addView(optRow,new LinearLayout.LayoutParams(-1,-2));
        }
        LinearLayout bar=new LinearLayout(this);bar.setOrientation(LinearLayout.HORIZONTAL);bottom.addView(bar,new LinearLayout.LayoutParams(-1,-2));
        video=button(bar,previewOnly?"重新连接":"高清视频通话",0xff007aff,()->{if(previewOnly)start(true);else ask(true);});
        audio=button(bar,"仅语音",0xff34c759,()->ask(false));
        if(previewOnly)audio.setVisibility(android.view.View.GONE);
        end=button(bar,previewOnly?"结束预览":"挂断",0xffff3b30,()->{hangup();if(previewOnly)finish();});end.setEnabled(false);
        layout.addView(bottom,new LinearLayout.LayoutParams(-1,-2));
    }
    private Button button(LinearLayout layout,String label,int bg,Runnable action){
        Button b=new Button(this);b.setText(label);b.setTextColor(0xffffffff);b.setTextSize(14);b.setAllCaps(false);
        b.setTypeface(android.graphics.Typeface.DEFAULT,android.graphics.Typeface.BOLD);b.setStateListAnimator(null);
        b.setBackground(pill(bg,10));b.setMinHeight(dp(40));b.setMinimumHeight(dp(40));
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,-2,1);lp.setMargins(dp(4),dp(4),dp(4),0);
        layout.addView(b,lp);b.setOnClickListener(v->action.run());return b;
    }
    private void ask(boolean wantVideo){
        if(working)return;
        boolean wantMic=micToggle!=null&&micToggle.isChecked();
        micEnabled=wantMic;
        if(wantMic&&checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
            pendingVideo=wantVideo;requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},13);return;
        }
        start(wantVideo);
    }
    private void onMicToggle(boolean checked){
        micEnabled=checked;
        if(!working||!running||previewOnly)return;
        if(!checked){
            new Thread(this::stopRecorder,"ClassBoard-mic-off").start();
            status.setText("已关闭手机麦克风（仍可收听白板声音）");
            return;
        }
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},14);
            return;
        }
        new Thread(()->{
            try{openRecorder();}
            catch(IOException ex){
                micEnabled=false;
                runOnUiThread(()->{if(!isDestroyed()){micToggle.setChecked(false);status.setText("无法开启手机麦克风："+ex.getMessage());}});
            }
        },"ClassBoard-mic-on").start();
    }
    @Override public void onRequestPermissionsResult(int request,String[] names,int[] grant){
        super.onRequestPermissionsResult(request,names,grant);
        boolean granted=grant.length>0&&grant[0]==PackageManager.PERMISSION_GRANTED;
        if(request==13){
            if(granted&&foreground)start(pendingVideo);
            else status.setText("需要手机麦克风权限，或先取消勾选“开启手机麦克风”仅收听/观看。");
        }else if(request==14){
            if(granted&&foreground&&working&&running){
                new Thread(()->{
                    try{openRecorder();}
                    catch(IOException ex){
                        micEnabled=false;
                        runOnUiThread(()->{if(!isDestroyed()){micToggle.setChecked(false);status.setText("无法开启手机麦克风："+ex.getMessage());}});
                    }
                },"ClassBoard-mic-on").start();
            }else{
                micEnabled=false;
                if(micToggle!=null)micToggle.setChecked(false);
                if(working&&running)status.setText("未授予麦克风权限，继续仅收听/观看。");
            }
        }
    }
    private void start(boolean withVideo){
        if(!foreground||working)return;
        working=true;running=true;video.setEnabled(false);audio.setEnabled(false);end.setEnabled(true);
        status.setText("正在连接教室…");getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        new Thread(()->runCall(withVideo),"ClassBoard-call").start();
    }
    private void openRecorder()throws IOException{
        synchronized(devices){
            if(!running||!micEnabled||recorder!=null)return;
            int rate=16000,format=AudioFormat.ENCODING_PCM_16BIT;
            int in=AudioRecord.getMinBufferSize(rate,AudioFormat.CHANNEL_IN_MONO,format);
            if(in<=0)throw new IOException("手机不支持通话录音格式。");
            AudioRecord rec=new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,rate,AudioFormat.CHANNEL_IN_MONO,format,Math.max(16000,in));
            if(rec.getState()!=AudioRecord.STATE_INITIALIZED){rec.release();throw new IOException("手机麦克风未就绪。");}
            rec.startRecording();
            if(rec.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING){rec.release();throw new IOException("无法开始通话录音。");}
            recorder=rec;
        }
    }
    private void stopRecorder(){
        synchronized(devices){
            if(recorder!=null){try{recorder.stop();}catch(IllegalStateException ignored){}recorder.release();recorder=null;}
        }
    }
    private void openDevices()throws IOException{
        synchronized(devices){
            if(!running)return;
            int rate=16000,format=AudioFormat.ENCODING_PCM_16BIT;
            int out=AudioTrack.getMinBufferSize(rate,AudioFormat.CHANNEL_OUT_MONO,format);
            if(out<=0)throw new IOException("手机不支持通话音频格式。");
            speaker=new AudioTrack(AudioManager.STREAM_MUSIC,rate,AudioFormat.CHANNEL_OUT_MONO,format,Math.max(out,16000),AudioTrack.MODE_STREAM);
            if(speaker.getState()!=AudioTrack.STATE_INITIALIZED)throw new IOException("手机扬声器未就绪。");
            speaker.play();
        }
        if(micEnabled)openRecorder();
    }
    private void closeDevices(){
        synchronized(devices){
            if(recorder!=null){try{recorder.stop();}catch(IllegalStateException ignored){}recorder.release();recorder=null;}
            if(speaker!=null){try{speaker.pause();speaker.flush();}catch(IllegalStateException ignored){}speaker.release();speaker=null;}
        }
    }
    private void hangup(){
        running=false;closeDevices();screen.setImageDrawable(null);end.setEnabled(false);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if(working)status.setText("正在结束通话…");
    }
    @Override public void onStart(){super.onStart();foreground=true;if(autoStart){autoStart=false;start(true);}}
    @Override public void onStop(){foreground=false;hangup();super.onStop();}
    private void runCall(boolean withVideo){
        String sid=null,message="通话已结束。";
        try{
            if(!running)return;
            if(previewOnly){
                while(running){
                    final Bitmap frame=api.desktop(room);
                    runOnUiThread(()->{if(foreground&&running){screen.setImageBitmap(frame);status.setText("白板主屏幕");}});
                    Thread.sleep(1000);
                }
                return;
            }
            String assigned=new String(api.call(room,"start",BoardApi.bytes(withVideo?"V":"A"),null),StandardCharsets.US_ASCII);
            if(!assigned.matches("[0-9a-f]{32}"))throw new IOException("服务器返回的会话无效。");
            sid=assigned;if(!previewOnly)openDevices();
            byte[] pcm=new byte[16002];
            long lastFrame=0;
            while(running){
                int n=0;
                if(!previewOnly&&micEnabled)synchronized(devices){
                    if(!running)break;
                    if(recorder!=null)n=recorder.read(pcm,2,16000,AudioRecord.READ_NON_BLOCKING);
                }
                if(n<0)throw new IOException("手机麦克风已断开。");
                pcm[0]=(byte)(n>>8);pcm[1]=(byte)n;
                byte[] result=api.call(room,"media",Arrays.copyOf(pcm,n+2),sid);
                if(!running)break;
                if(result.length<3||result[0]!=(withVideo?'V':'A'))throw new IOException("通话响应无效。");
                int size=((result[1]&255)<<8)|(result[2]&255),offset=size+3;
                if((size&1)!=0||size>16000||offset>result.length||result.length-offset>360000)throw new IOException("通话数据无效。");
                synchronized(devices){if(running&&speaker!=null&&size>0&&speaker.write(result,3,size,AudioTrack.WRITE_NON_BLOCKING)<0)throw new IOException("扬声器输出失败。");}
                Bitmap image=null;
                if(withVideo&&result.length>offset){
                    BitmapFactory.Options bounds=new BitmapFactory.Options();bounds.inJustDecodeBounds=true;
                    BitmapFactory.decodeByteArray(result,offset,result.length-offset,bounds);
                    if(bounds.outWidth<1||bounds.outHeight<1||bounds.outWidth>2048||bounds.outHeight>2048)throw new IOException("共享画面无效。");
                    image=BitmapFactory.decodeByteArray(result,offset,result.length-offset);
                    if(image==null)throw new IOException("共享画面解码失败。");
                    lastFrame=SystemClock.elapsedRealtime();
                }
                final Bitmap frame=image;final boolean stale=lastFrame==0||SystemClock.elapsedRealtime()-lastFrame>2500;
                final String micTag=micEnabled?"":"（手机静音）";
                runOnUiThread(()->{if(!running||!foreground)return;
                    if(frame!=null)screen.setImageBitmap(frame);else if(stale)screen.setImageDrawable(null);
                    status.setText((!withVideo?"语音通话中":stale?"等待白板共享画面…":previewOnly?"正在预览现场共享画面":"视频通话中")+micTag);
                });
                Thread.sleep(90);
            }
        }catch(Exception ex){if(running)message=ex.getMessage()==null?"通话中断。":ex.getMessage();}
        finally{
            running=false;closeDevices();
            final String reason=message;
            runOnUiThread(()->{if(!isDestroyed()){screen.setImageDrawable(null);status.setText(reason);end.setEnabled(false);}});
            if(sid!=null)try{api.call(room,"end",new byte[0],sid);}catch(Exception ignored){}
            runOnUiThread(()->{working=false;if(!isDestroyed()){
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);video.setEnabled(true);audio.setEnabled(true);
            }});
        }
    }
}
