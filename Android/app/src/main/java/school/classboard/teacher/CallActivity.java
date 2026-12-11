package school.classboard.teacher;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Drawable;
import android.media.*;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** A foreground-only teacher endpoint for an attended classroom session. */
public final class CallActivity extends AppearanceActivity {
    private final Object devices = new Object();
    private volatile boolean running, micEnabled = false, remoteCtrl = false;
    private volatile Thread pollThread;
    private boolean foreground, pendingVideo, working, landscape, pendingRtc;
    private AudioRecord recorder;
    private AudioTrack speaker;
    private BoardApi api;
    private String room;
    private FrameLayout stageBox;
    private WebView webCall;
    private ImageView screen;
    private TextView status, txBadge;
    private CheckBox micToggle;
    private Button video,audio,rtcBtn,end,rotateBtn,ctrlBtn,sysAudBtn,micAudBtn;
    private final BoardAudioMonitor boardAudio = new BoardAudioMonitor();
    private LinearLayout remoteDeck;
    private LinearLayout zoomDeck;
    private android.view.ScaleGestureDetector zoomGesture;
    private float zoom=1,panX,panY,browseX,browseY;
    private volatile int inputGeneration;
    private String remoteError="";
    private boolean previewReady;
    private final Button[] modeBtns = new Button[4];
    private final int[] modeVals = new int[]{76,68,82,71};
    private int clickMode = 76;
    private int[] downPt;
    private float downX, downY;
    private boolean dragMoved;
    private final java.util.concurrent.ThreadPoolExecutor inputExec=new java.util.concurrent.ThreadPoolExecutor(
        1,1,0,java.util.concurrent.TimeUnit.SECONDS,new java.util.concurrent.ArrayBlockingQueue<>(4));
    private boolean previewOnly,autoStart;

    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    // 按钮背景：圆角色块 + 按压水波纹
    private android.graphics.drawable.Drawable skin(int color,int rad){
        return new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x40ffffff),pill(color,rad),pill(0xff000000,rad));
    }
    private android.graphics.drawable.GradientDrawable pill(int color,int rad){
        android.graphics.drawable.GradientDrawable d=new android.graphics.drawable.GradientDrawable();
        d.setColor(color);d.setCornerRadius(dp(rad));return d;
    }
    private static byte[] mousePkt(int op,int x,int y){
        return new byte[]{77,(byte)op,(byte)(x&255),(byte)(x>>8),(byte)(y&255),(byte)(y>>8)};
    }
    private static byte[] dragPkt(int x1,int y1,int x2,int y2){
        return new byte[]{77,71,(byte)(x1&255),(byte)(x1>>8),(byte)(y1&255),(byte)(y1>>8),(byte)(x2&255),(byte)(x2>>8),(byte)(y2&255),(byte)(y2>>8)};
    }
    private static byte[] wheelPkt(int x,int y,int delta){
        int d=Math.max(-1200,Math.min(1200,delta));
        return new byte[]{77,87,(byte)(x&255),(byte)(x>>8),(byte)(y&255),(byte)(y>>8),(byte)(d&255),(byte)((d>>8)&255)};
    }
    private static byte[] keyPkt(int vk,int mods){
        return new byte[]{77,75,(byte)vk,(byte)(mods&7)};
    }
    private static byte[] textPkt(String s){
        if(s==null||s.isEmpty())return null;
        String clean=s.replace("\r\n","\n").replace("\r","\n");
        StringBuilder sb=new StringBuilder();
        int used=0;
        for(int i=0;i<clean.length();){
            int cp=clean.codePointAt(i);
            i+=Character.charCount(cp);
            if(cp<32&&cp!='\n')continue;
            String piece=new String(Character.toChars(cp));
            int len=piece.getBytes(StandardCharsets.UTF_8).length;
            if(used+len>400)break;
            sb.append(piece);used+=len;
        }
        if(used==0)return null;
        byte[] utf=sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] out=new byte[2+utf.length];out[0]=77;out[1]=84;System.arraycopy(utf,0,out,2,utf.length);return out;
    }
    private final Object pollWake=new Object();
    private void wakePoll(){
        synchronized(pollWake){pollWake.notifyAll();}
    }
    private void updateModeButtons(){
        for(int i=0;i<modeBtns.length;i++){
            if(modeBtns[i]!=null)modeBtns[i].setBackground(skin(modeVals[i]==clickMode?0xff007aff:0xff2c2c2e,9));
        }
    }
    private void setRemoteCtrl(boolean on){
        if(on&&!previewReady){status.setText("请等待白板画面连接");return;}
        remoteCtrl=on;
        inputGeneration++;
        inputExec.getQueue().clear();
        remoteError="";
        downPt=null;
        if(ctrlBtn!=null){
            ctrlBtn.setText(on?"切回浏览":"操控白板");
            ctrlBtn.setBackground(skin(on?0xff34c759:0xff3a3a3c,10));
        }
        if(remoteDeck!=null)remoteDeck.setVisibility(on?View.VISIBLE:View.GONE);
        if(zoomDeck!=null)zoomDeck.setVisibility(on?View.GONE:View.VISIBLE);
        if(on){status.setText("桌面操控已开启 · 点击画面操作白板");wakePoll();}
        else if(running)status.setText("白板主屏幕");
    }
    private void updateBoardAudioButtons(int mask){
        if(sysAudBtn!=null){
            boolean on=(mask&1)!=0;
            sysAudBtn.setText(on?"电脑声音：开":"电脑声音：关");
            sysAudBtn.setBackground(skin(on?0xff34c759:0xff3a3a3c,10));
        }
        if(micAudBtn!=null){
            boolean on=(mask&2)!=0;
            micAudBtn.setText(on?"教室麦：开":"教室麦：关");
            micAudBtn.setBackground(skin(on?0xff34c759:0xff3a3a3c,10));
        }
    }
    private void toggleBoardAudio(int bit){
        boardAudio.toggle(bit,api,room,new BoardAudioMonitor.Listener(){
            @Override public void onState(int mask){runOnUiThread(()->{if(!isDestroyed())updateBoardAudioButtons(mask);});}
            @Override public void onError(String message){runOnUiThread(()->{if(!isDestroyed()&&status!=null&&message!=null)status.setText(message);});}
        });
    }
    private void sendRemoteInput(byte[] pkt){
        if(pkt==null||!running||!remoteCtrl||!previewReady)return;
        int requestGeneration=inputGeneration;
        long queuedAt=SystemClock.elapsedRealtime();
        try{
            inputExec.execute(()->{
                if(!running||requestGeneration!=inputGeneration||SystemClock.elapsedRealtime()-queuedAt>3000)return;
                try{
                    api.remoteInput(room,pkt);
                    wakePoll();
                    runOnUiThread(()->{
                        if(!isDestroyed()&&requestGeneration==inputGeneration){
                            remoteError="";
                            status.setText("桌面操控中 · 点击画面操作白板");
                        }
                    });
                }catch(Exception ex){
                    final String msg=ex.getMessage()==null?"发送操作失败。":ex.getMessage();
                    runOnUiThread(()->{
                        if(isDestroyed()||requestGeneration!=inputGeneration)return;
                        if(msg.contains("已停止远程桌面操控")||ex instanceof BoardApi.Failure&&((BoardApi.Failure)ex).code==403)setRemoteCtrl(false);
                        else {inputGeneration++;inputExec.getQueue().clear();}
                        remoteError=msg;
                        status.setText(msg);
                    });
                }
            });
        }catch(java.util.concurrent.RejectedExecutionException ex){
            if(!isDestroyed())status.setText("操作较多，请稍候。");
        }
    }

    private android.graphics.RectF pictureRect(){
        Drawable picture=screen.getDrawable();
        int width=screen.getWidth(),height=screen.getHeight();
        if(picture==null||width<1||height<1||picture.getIntrinsicWidth()<1||picture.getIntrinsicHeight()<1)return null;
        float scale=Math.min((float)width/picture.getIntrinsicWidth(),(float)height/picture.getIntrinsicHeight())*zoom;
        float dw=picture.getIntrinsicWidth()*scale,dh=picture.getIntrinsicHeight()*scale;
        float maxX=Math.max(0,(dw-width)/2),maxY=Math.max(0,(dh-height)/2);
        panX=Math.min(maxX,Math.max(-maxX,panX));panY=Math.min(maxY,Math.max(-maxY,panY));
        float x=(width-dw)/2+panX,y=(height-dh)/2+panY;
        return new android.graphics.RectF(x,y,x+dw,y+dh);
    }
    private void refreshPictureMatrix(){
        android.graphics.RectF picture=pictureRect();
        if(picture==null)return;
        Drawable image=screen.getDrawable();
        android.graphics.Matrix transform=new android.graphics.Matrix();
        transform.setScale(picture.width()/image.getIntrinsicWidth(),picture.height()/image.getIntrinsicHeight());
        transform.postTranslate(picture.left,picture.top);
        screen.setImageMatrix(transform);
    }
    private void changeZoom(float next){
        zoom=Math.min(4f,Math.max(1f,next));refreshPictureMatrix();
    }
    private boolean browsePicture(MotionEvent event){
        zoomGesture.onTouchEvent(event);
        switch(event.getActionMasked()){
            case MotionEvent.ACTION_DOWN:
                browseX=event.getX();browseY=event.getY();break;
            case MotionEvent.ACTION_POINTER_UP:
                int remaining=event.getActionIndex()==0?1:0;
                browseX=event.getX(remaining);browseY=event.getY(remaining);break;
            case MotionEvent.ACTION_MOVE:
                if(!zoomGesture.isInProgress()&&event.getPointerCount()==1&&zoom>1f){
                    panX+=event.getX()-browseX;panY+=event.getY()-browseY;
                    refreshPictureMatrix();
                }
                browseX=event.getX();browseY=event.getY();break;
            default: break;
        }
        return true;
    }
    private int[] mapScreenPoint(float x,float y,boolean clamp){
        android.graphics.RectF picture=pictureRect();
        if(picture==null)return null;
        float nx=(x-picture.left)/picture.width(),ny=(y-picture.top)/picture.height();
        if(!clamp&&(nx<0||nx>1||ny<0||ny>1))return null;
        return new int[]{Math.round(Math.max(0,Math.min(1,nx))*65535),
                         Math.round(Math.max(0,Math.min(1,ny))*65535)};
    }
    private boolean handleRemoteTouch(MotionEvent e){
        int act=e.getActionMasked();
        if(act==MotionEvent.ACTION_DOWN){
            downPt=mapScreenPoint(e.getX(),e.getY(),false);
            downX=e.getX();downY=e.getY();dragMoved=false;
            if(downPt!=null&&screen.getParent()!=null)screen.getParent().requestDisallowInterceptTouchEvent(true);
            return downPt!=null;
        }
        if(act==MotionEvent.ACTION_MOVE){
            if(downPt!=null&&Math.hypot(e.getX()-downX,e.getY()-downY)>dp(10))dragMoved=true;
            return downPt!=null;
        }
        if(act==MotionEvent.ACTION_CANCEL||act==MotionEvent.ACTION_POINTER_DOWN){
            downPt=null;
            if(screen.getParent()!=null)screen.getParent().requestDisallowInterceptTouchEvent(false);
            return true;
        }
        if(act==MotionEvent.ACTION_UP){
            if(screen.getParent()!=null)screen.getParent().requestDisallowInterceptTouchEvent(false);
            if(downPt==null)return false;
            int[] start=downPt;downPt=null;
            int[] end=mapScreenPoint(e.getX(),e.getY(),true);
            if(end==null)end=start;
            if(clickMode==71||(clickMode==76&&dragMoved)){
                sendRemoteInput(dragPkt(start[0],start[1],end[0],end[1]));
                return true;
            }
            sendRemoteInput(mousePkt(clickMode,end[0],end[1]));
            return true;
        }
        return false;
    }
    private void remoteKeys(){
        String[] labels={"上一页","下一页","向上滚动","向下滚动","输入文字","空格","回车","Esc","F5"};
        int[] keys={37,39,0,0,0,32,13,27,116};
        new AlertDialog.Builder(this).setTitle("键盘和滚动").setItems(labels,(dialog,index)->{
            if(index==4)promptRemoteText();
            else if(index==2||index==3)sendRemoteInput(wheelPkt(32768,32768,index==2?240:-240));
            else sendRemoteInput(keyPkt(keys[index],0));
        }).show();
    }
    private void promptRemoteText(){
        EditText input=new EditText(this);
        input.setHint("输入要发送到白板的文字");
        input.setMaxLines(4);
        new AlertDialog.Builder(this)
            .setTitle("发送到白板输入框")
            .setView(input)
            .setPositiveButton("发送",(d,w)->{
                byte[] pkt=textPkt(input.getText().toString());
                if(pkt!=null)sendRemoteInput(pkt);
            })
            .setNegativeButton("取消",null)
            .show();
    }
    private Button deckPill(LinearLayout row,String label,int bg,Runnable action){
        Button b=new Button(this);b.setText(label);b.setTextColor(0xffffffff);b.setTextSize(12);b.setAllCaps(false);
        b.setStateListAnimator(null);b.setBackground(skin(bg,9));MainActivity.pressable(b);
        b.setPadding(dp(11),dp(4),dp(11),dp(4));b.setMinHeight(dp(32));b.setMinimumHeight(dp(32));b.setMinWidth(0);b.setMinimumWidth(0);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,-2);lp.setMargins(dp(3),dp(2),dp(3),dp(2));
        row.addView(b,lp);b.setOnClickListener(v->action.run());return b;
    }
    @Override public void onCreate(Bundle saved){
        super.onCreate(saved);
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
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
        txBadge=new TextView(this);txBadge.setTextSize(11);txBadge.setSingleLine(true);
        txBadge.setTypeface(android.graphics.Typeface.DEFAULT,android.graphics.Typeface.BOLD);
        txBadge.setPadding(dp(8),dp(2),dp(8),dp(2));
        LinearLayout.LayoutParams blp=new LinearLayout.LayoutParams(-2,-2);blp.setMargins(dp(4),0,dp(6),0);
        txBadge.setVisibility(View.GONE);
        topBar.addView(txBadge,blp);
        status=new TextView(this);status.setTextColor(0xffaeaeb2);status.setTextSize(12);status.setSingleLine(true);status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        status.setText(previewOnly?"正在连接白板画面…":"默认关闭麦克风");
        topBar.addView(status);
        layout.addView(topBar,new LinearLayout.LayoutParams(-1,-2));
        stageBox=new FrameLayout(this);stageBox.setBackgroundColor(0xff000000);
        screen=new ImageView(this);screen.setScaleType(ImageView.ScaleType.FIT_CENTER);screen.setBackgroundColor(0xff000000);
        if(previewOnly){
            screen.setScaleType(ImageView.ScaleType.MATRIX);
            zoomGesture=new android.view.ScaleGestureDetector(this,new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener(){
                @Override public boolean onScale(android.view.ScaleGestureDetector gesture){
                    changeZoom(zoom*gesture.getScaleFactor());return true;
                }
            });
            screen.addOnLayoutChangeListener((view,l,t,r,bottom,oldL,oldT,oldR,oldBottom)->refreshPictureMatrix());
            screen.setOnTouchListener((v,e)->remoteCtrl?handleRemoteTouch(e):browsePicture(e));
        }
        screen.setContentDescription("白板现场共享画面");
        stageBox.addView(screen,new FrameLayout.LayoutParams(-1,-1));
        layout.addView(stageBox,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout bottom=new LinearLayout(this);bottom.setOrientation(LinearLayout.VERTICAL);bottom.setPadding(dp(4),dp(4),dp(4),0);
        if(previewOnly){
            zoomDeck=new LinearLayout(this);
            deckPill(zoomDeck,"缩小",0xff2c2c2e,()->changeZoom(zoom/1.25f));
            deckPill(zoomDeck,"适应",0xff2c2c2e,()->changeZoom(1f));
            deckPill(zoomDeck,"放大",0xff2c2c2e,()->changeZoom(zoom*1.25f));
            bottom.addView(zoomDeck,new LinearLayout.LayoutParams(-1,-2));
            remoteDeck=new LinearLayout(this);remoteDeck.setVisibility(View.GONE);
            String[] modeLabels={"左键","双击","右键","拖拽"};
            for(int i=0;i<modeVals.length;i++){
                final int mode=modeVals[i];
                modeBtns[i]=deckPill(remoteDeck,modeLabels[i],mode==clickMode?0xff007aff:0xff2c2c2e,
                    ()->{clickMode=mode;updateModeButtons();});
            }
            deckPill(remoteDeck,"键盘和滚动",0xff2c2c2e,this::remoteKeys);
            bottom.addView(remoteDeck,new LinearLayout.LayoutParams(-1,-2));
        }
        if(!previewOnly){
            LinearLayout optRow=new LinearLayout(this);optRow.setOrientation(LinearLayout.HORIZONTAL);
            micToggle=new CheckBox(this);micToggle.setText("开启手机麦克风");micToggle.setTextColor(0xfff5f5f7);micToggle.setTextSize(13);micToggle.setChecked(false);
            micToggle.setOnCheckedChangeListener((v,checked)->onMicToggle(checked));
            optRow.addView(micToggle,new LinearLayout.LayoutParams(0,-2,1));
            rotateBtn=new Button(this);rotateBtn.setText("横屏观看");rotateBtn.setTextColor(0xfff5f5f7);rotateBtn.setTextSize(12);rotateBtn.setAllCaps(false);
            rotateBtn.setStateListAnimator(null);rotateBtn.setBackground(skin(0xff2c2c2e,10));MainActivity.pressable(rotateBtn);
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
        // 实时通话：三个模式按钮即开始键，接通后当前按钮变成红色“结束通话”，不再单独放挂断键
        if(!previewOnly)rtcBtn=button(bar,"WebRTC通话",0xff5856d6,()->{if(working)hangup();else askWebRtc();});
        video=button(bar,previewOnly?"重新连接":"HTTPS视频",0xff007aff,()->{if(previewOnly)start(true);else if(working)hangup();else ask(true);});
        if(previewOnly){
            ctrlBtn=button(bar,"操控白板",0xff3a3a3c,()->setRemoteCtrl(!remoteCtrl));
            sysAudBtn=button(bar,"电脑声音：关",0xff3a3a3c,()->toggleBoardAudio(1));
            micAudBtn=button(bar,"教室麦：关",0xff3a3a3c,()->toggleBoardAudio(2));
        }
        audio=button(bar,"HTTPS语音",0xff34c759,()->{if(working)hangup();else ask(false);});
        if(previewOnly){
            audio.setVisibility(View.GONE);
            end=button(bar,"结束预览",0xffff3b30,()->{hangup();finish();});end.setEnabled(false);
            for(Button b:new Button[]{video,ctrlBtn,sysAudBtn,micAudBtn,end}){
                if(b!=null){b.setTextSize(12);b.setSingleLine(true);b.setPadding(dp(4),0,dp(4),0);}
            }
        }
        layout.addView(bottom,new LinearLayout.LayoutParams(-1,-2));
    }
    private void lockModeButtons(Button active){
        if(previewOnly){video.setEnabled(false);audio.setEnabled(false);if(end!=null)end.setEnabled(true);return;}
        for(Button b:new Button[]{rtcBtn,video,audio}){
            if(b==null)continue;
            if(b==active){b.setText("结束通话");b.setBackground(skin(0xffff3b30,10));b.setEnabled(true);b.setVisibility(View.VISIBLE);}
            else b.setVisibility(View.GONE);
        }
    }
    private void restoreModeButtons(){
        if(end!=null)end.setEnabled(false);
        if(previewOnly){video.setEnabled(true);return;}
        String[] labels={"WebRTC通话","HTTPS视频","HTTPS语音"};int[] colors={0xff5856d6,0xff007aff,0xff34c759};Button[] all={rtcBtn,video,audio};
        for(int i=0;i<all.length;i++){Button b=all[i];if(b==null)continue;b.setText(labels[i]);b.setBackground(skin(colors[i],10));b.setEnabled(true);b.setVisibility(View.VISIBLE);}
    }
    private void setTxBadge(String text,int bg,int fg){
        if(txBadge==null)return;
        if(text==null||text.isEmpty()){txBadge.setVisibility(View.GONE);return;}
        txBadge.setText(text);txBadge.setTextColor(fg);txBadge.setBackground(pill(bg,10));txBadge.setVisibility(View.VISIBLE);
    }
    private void closeWebCall(){
        if(webCall!=null){
            try{webCall.loadUrl("about:blank");stageBox.removeView(webCall);webCall.destroy();}catch(Exception ignored){}
            webCall=null;
        }
    }
    @Override protected void onDestroy(){
        boardAudio.stop(true);
        closeWebCall();
        inputExec.shutdownNow();
        super.onDestroy();
    }
    private Button button(LinearLayout layout,String label,int bg,Runnable action){
        Button b=new Button(this);b.setText(label);b.setTextColor(0xffffffff);b.setTextSize(14);b.setAllCaps(false);
        b.setTypeface(android.graphics.Typeface.DEFAULT,android.graphics.Typeface.BOLD);b.setStateListAnimator(null);
        b.setBackground(skin(bg,10));b.setMinHeight(dp(40));b.setMinimumHeight(dp(40));
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,-2,1);lp.setMargins(dp(4),dp(4),dp(4),0);
        MainActivity.pressable(b);layout.addView(b,lp);b.setOnClickListener(v->action.run());return b;
    }
    private void askWebRtc(){
        if(working)return;
        boolean wantMic=micToggle!=null&&micToggle.isChecked();
        if(wantMic&&checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
            pendingRtc=true;requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},15);return;
        }
        startWebRtc();
    }
    private void startWebRtc(){
        if(!foreground||working)return;
        working=true;running=true;
        lockModeButtons(rtcBtn);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setTxBadge("WebRTC / TURN",0x44007aff,0xff64d2ff);
        status.setText("WebRTC 模式（页内显示 P2P 直连 / TURN 中继 / HTTPS）");
        closeWebCall();
        webCall=new WebView(this);
        WebSettings ws=webCall.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        webCall.setBackgroundColor(0xff000000);
        webCall.setWebViewClient(new WebViewClient());
        webCall.setWebChromeClient(new WebChromeClient(){
            @Override public void onPermissionRequest(final PermissionRequest request){
                runOnUiThread(()->{
                    if(isDestroyed()||webCall==null){request.deny();return;}
                    if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED){
                        request.grant(request.getResources());
                    }else{
                        request.deny();
                    }
                });
            }
        });
        stageBox.addView(webCall,new FrameLayout.LayoutParams(-1,-1));
        webCall.loadUrl(api.base+"/call#"+room+"/room/"+api.token);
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
        if(!working||!running||previewOnly||webCall!=null)return;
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
        if(request==15){
            pendingRtc=false;
            if(granted&&foreground)startWebRtc();
            else status.setText("需要麦克风权限，或先取消勾选“开启手机麦克风”再启动 WebRTC 通话。");
        }else if(request==13){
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
        working=true;running=true;
        lockModeButtons(withVideo?video:audio);
        if(!previewOnly)setTxBadge("连接中…",0xff2c2c2e,0xffaeaeb2);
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
            speaker=new AudioTrack(AudioManager.STREAM_MUSIC,rate,AudioFormat.CHANNEL_OUT_MONO,format,Math.max(out,32000),AudioTrack.MODE_STREAM);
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
        boolean wasWeb=(webCall!=null);
        boardAudio.stop(true);updateBoardAudioButtons(0);
        closeWebCall();
        running=false;previewReady=false;setRemoteCtrl(false);wakePoll();closeDevices();screen.setImageDrawable(null);if(end!=null)end.setEnabled(false);
        setTxBadge("",0,0);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if(wasWeb){
            working=false;
            restoreModeButtons();
            status.setText("WebRTC 通话已结束。");
        }else if(working){
            for(Button b:new Button[]{rtcBtn,video,audio})if(b!=null&&!previewOnly)b.setEnabled(false);
            status.setText("正在结束通话…");
        }
    }
    @Override public void onStart(){super.onStart();foreground=true;if(autoStart){autoStart=false;start(true);}}
    @Override public void onStop(){foreground=false;hangup();super.onStop();}
    private void runCall(boolean withVideo){
        String sid=null,message="通话已结束。";
        try{
            if(!running)return;
            if(previewOnly){
                pollThread=Thread.currentThread();
                runOnUiThread(()->{if(!isDestroyed()&&running)setTxBadge("HTTPS 画面",0x33007aff,0xff64d2ff);});
                final String[] frameHash={"00000000"};
                while(running){
                    try{
                        final Bitmap frame=api.desktop(room,frameHash);
                        runOnUiThread(()->{
                            if(isDestroyed()||!foreground||!running)return;
                            if(frame!=null){screen.setImageBitmap(frame);refreshPictureMatrix();}
                            previewReady=screen.getDrawable()!=null;
                            status.setText(!remoteError.isEmpty()?remoteError:remoteCtrl?"桌面操控中 · 点击画面操作白板":"浏览白板 · 可双指缩放");
                        });
                    }catch(Exception ex){
                        if(!running)break;
                        frameHash[0]="00000000";
                        final String em=ex.getMessage()==null?"画面获取重试中…":ex.getMessage();
                        if(em.contains("白板端已结束预览")||em.contains("白板端已停止共享")){message=em;break;}
                        runOnUiThread(()->{if(!isDestroyed()&&running){previewReady=false;status.setText(em+" · 重试中");}});
                    }
                    synchronized(pollWake){if(running)try{pollWake.wait(remoteCtrl?280:800);}catch(InterruptedException ignored){}}
                }
                return;
            }
            String assigned=new String(api.call(room,"start",BoardApi.bytes(withVideo?"V":"A"),null),StandardCharsets.US_ASCII);
            if(!assigned.matches("[0-9a-f]{32}"))throw new IOException("服务器返回的会话无效。");
            sid=assigned;if(!previewOnly)openDevices();
            final String callSid=sid;
            final boolean[] split={true};
            final String[] turnTag={""};
            runOnUiThread(()->{if(running)setTxBadge("HTTPS 双通道",0x33ff9500,0xffffb340);});
            new Thread(()->{
                try{
                    String ice=new String(api.call(room,"ice",new byte[0],callSid),StandardCharsets.UTF_8);
                    turnTag[0]=(ice.contains("\"turn:")||ice.contains("\"turns:"))?" (TURN已配)":"";
                    runOnUiThread(()->{if(running)setTxBadge((split[0]?"HTTPS 双通道":"HTTPS 通道")+turnTag[0],0x33ff9500,0xffffb340);});
                }catch(Exception ignored){}
            },"ClassBoard-ice-check").start();
            final long[] lastFrame={0};
            Thread videoThread=null;
            if(withVideo){
                videoThread=new Thread(()->{
                    while(running&&split[0]){
                        try{
                            byte[] jpg=api.call(room,"video",new byte[0],callSid);
                            if(!running||!split[0])break;
                            if(jpg.length>0){
                                BitmapFactory.Options bounds=new BitmapFactory.Options();bounds.inJustDecodeBounds=true;
                                BitmapFactory.decodeByteArray(jpg,0,jpg.length,bounds);
                                if(bounds.outWidth>0&&bounds.outHeight>0&&bounds.outWidth<=2048&&bounds.outHeight<=2048){
                                    BitmapFactory.Options dec=new BitmapFactory.Options();dec.inPreferredConfig=Bitmap.Config.RGB_565;
                                    final Bitmap frame=BitmapFactory.decodeByteArray(jpg,0,jpg.length,dec);
                                    if(frame!=null){
                                        lastFrame[0]=SystemClock.elapsedRealtime();
                                        runOnUiThread(()->{if(running&&foreground){screen.setImageBitmap(frame);status.setText("[HTTPS 双通道] 高清视频通话中"+(micEnabled?"":"（手机静音）"));}});
                                    }
                                }
                            }else if(lastFrame[0]>0&&SystemClock.elapsedRealtime()-lastFrame[0]>3000){
                                runOnUiThread(()->{if(running&&foreground){screen.setImageDrawable(null);status.setText("[HTTPS 双通道] 等待白板共享画面…"+(micEnabled?"":"（手机静音）"));}});
                            }
                            Thread.sleep(20);
                        }catch(BoardApi.Failure f){
                            if(f.code==404){split[0]=false;runOnUiThread(()->{if(running)setTxBadge("HTTPS 通道"+turnTag[0],0x33ff9500,0xffffb340);});break;}
                            if(!running)break;
                            try{Thread.sleep(350);}catch(InterruptedException ignored){break;}
                        }catch(InterruptedException ignored){break;}
                        catch(Exception ignored){
                            if(!running)break;
                            try{Thread.sleep(350);}catch(InterruptedException ignored2){break;}
                        }
                    }
                });
                videoThread.setDaemon(true);
                videoThread.start();
            }
            byte[] pcm=new byte[16002];
            long nextTick=SystemClock.elapsedRealtime();
            while(running){
                int n=0;
                if(!previewOnly&&micEnabled)synchronized(devices){
                    if(!running)break;
                    if(recorder!=null)n=recorder.read(pcm,2,16000,AudioRecord.READ_NON_BLOCKING);
                }
                if(n<0)throw new IOException("手机麦克风已断开。");
                pcm[0]=(byte)(n>>8);pcm[1]=(byte)n;
                byte[] payload=Arrays.copyOf(pcm,n+2);
                byte[] result;
                if(split[0]){
                    try{result=api.call(room,"audio",payload,callSid);}
                    catch(BoardApi.Failure f){
                        if(f.code==404){
                            split[0]=false;
                            runOnUiThread(()->{if(running)setTxBadge("HTTPS 通道"+turnTag[0],0x33ff9500,0xffffb340);});
                            result=api.call(room,"media",payload,callSid);
                        }
                        else throw f;
                    }
                }else{
                    result=api.call(room,"media",payload,callSid);
                }
                if(!running)break;
                if(result.length<3||result[0]!=(withVideo?'V':'A'))throw new IOException("通话响应无效。");
                int size=((result[1]&255)<<8)|(result[2]&255),offset=size+3;
                if((size&1)!=0||size>16000||offset>result.length||result.length-offset>360000)throw new IOException("通话数据无效。");
                synchronized(devices){if(running&&speaker!=null&&size>0&&speaker.write(result,3,size,AudioTrack.WRITE_NON_BLOCKING)<0)throw new IOException("扬声器输出失败。");}
                if(!split[0]){
                    Bitmap image=null;
                    if(withVideo&&result.length>offset){
                        BitmapFactory.Options bounds=new BitmapFactory.Options();bounds.inJustDecodeBounds=true;
                        BitmapFactory.decodeByteArray(result,offset,result.length-offset,bounds);
                        if(bounds.outWidth<1||bounds.outHeight<1||bounds.outWidth>2048||bounds.outHeight>2048)throw new IOException("共享画面无效。");
                        image=BitmapFactory.decodeByteArray(result,offset,result.length-offset);
                        if(image==null)throw new IOException("共享画面解码失败。");
                        lastFrame[0]=SystemClock.elapsedRealtime();
                    }
                    final Bitmap frame=image;final boolean stale=lastFrame[0]==0||SystemClock.elapsedRealtime()-lastFrame[0]>2500;
                    final String micTag=micEnabled?"":"（手机静音）";
                    runOnUiThread(()->{if(!running||!foreground)return;
                        if(frame!=null)screen.setImageBitmap(frame);else if(stale)screen.setImageDrawable(null);
                        status.setText("[HTTPS 通道] "+(!withVideo?"语音通话中":stale?"等待白板共享画面…":previewOnly?"正在预览现场共享画面":"视频通话中")+micTag);
                    });
                }else if(!withVideo||lastFrame[0]==0){
                    final String micTag=micEnabled?"":"（手机静音）";
                    runOnUiThread(()->{if(running&&foreground)status.setText("[HTTPS 双通道] "+(!withVideo?"语音通话中":"语音已接通 · 摄像头加载中")+micTag);});
                }
                long nowT=SystemClock.elapsedRealtime();
                nextTick=Math.max(nowT,nextTick+80);
                long wait=nextTick-nowT;
                if(wait>4)Thread.sleep(wait);
            }
            if(videoThread!=null)videoThread.interrupt();
        }catch(Exception ex){if(running)message=ex.getMessage()==null?"通话中断。":ex.getMessage();}
        finally{
            pollThread=null;running=false;closeDevices();
            final String reason=message;
            runOnUiThread(()->{if(!isDestroyed()){previewReady=false;setRemoteCtrl(false);setTxBadge("",0,0);screen.setImageDrawable(null);status.setText(reason);if(end!=null)end.setEnabled(false);}});
            if(sid!=null)try{api.call(room,"end",new byte[0],sid);}catch(Exception ignored){}
            runOnUiThread(()->{working=false;if(!isDestroyed()){
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                restoreModeButtons();
            }});
        }
    }
}
