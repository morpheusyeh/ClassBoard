package school.classboard.teacher;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.provider.MediaStore;
import android.speech.RecognizerIntent;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.text.DateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends AppearanceActivity {
    int surface=Color.WHITE;
    int INK=0xff1c1c1e, BLUE=0xff007aff, BLUE_SOFT=0xffe8f2ff, GREEN=0xff34c759, GREEN_SOFT=0xffeaf9ee, RED=0xffff3b30, RED_SOFT=0xffffeceb, BG=0xfff2f2f7, LINE=0xffe5e5ea, MUTED=0xff6c6c70, SUBTLE=0xff8e8e93, FIELD=0xfff2f2f7;
    final ExecutorService executor=Executors.newSingleThreadExecutor();
    final Handler handler=new Handler();final AtomicBoolean recording=new AtomicBoolean();
    final ArrayList<String> ids=new ArrayList<>(),names=new ArrayList<>();
    SharedPreferences pref;BoardApi api;LinearLayout page; TextView notice;ScrollView scroll;
    String room="",tab="文字",draft="";boolean busy,active;int count;
    byte[] photo,clip; MediaPlayer player;EditText editor;
    final BoardAudioMonitor boardAudio=new BoardAudioMonitor();
    LinearLayout root, heading;
    TextView feedback;
    Spinner holdControl;
    CheckBox speakControl, askControl;
    EditText firstControl, secondControl;
    int holdIndex;
    boolean readChecked=true, askChecked;
    String firstChoice="已收到", secondChoice="需要讲解";
    String stagedOrigin="",stagedUser="";
    private static final String SHORTCUT_PREFIX="school.classboard.teacher.shortcut.";
    private static final int DICTATE_CLASS=51, DICTATE_TEXT=52;
    private String pendingShortcut;
    private EditText shortcutEditor;
    interface Job<T>{T run()throws Exception;}
    interface Done<T>{void show(T t);}
    @Override public void onCreate(Bundle saved){
        super.onCreate(saved);
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        if(night()){
            surface=0xff242426;INK=0xfff2f2f7;BG=0xff131315;FIELD=0xff323235;LINE=0xff48484c;
            BLUE=0xff459aff;BLUE_SOFT=0xff20374c;GREEN_SOFT=0xff203e31;RED_SOFT=0xff46282b;
            MUTED=0xffc2c2c7;SUBTLE=0xffaeaeb2;
        }
        pref=getSharedPreferences("teacher",MODE_PRIVATE);
        pendingShortcut=saved==null?shortcutAction(getIntent()):saved.getString("pendingShortcut");
        if(saved!=null){
            draft=saved.getString("draft","");count=saved.getInt("count");
            holdIndex=saved.getInt("hold");readChecked=saved.getBoolean("read",true);
            askChecked=saved.getBoolean("ask");firstChoice=saved.getString("first",firstChoice);
            secondChoice=saved.getString("second",secondChoice);
        }
        stagedOrigin=pref.getString("origin","");stagedUser=pref.getString("user","");
        String key=pref.getString("session","");
        if(key.matches("[a-f0-9]{32}")&&!stagedOrigin.isEmpty()){
            api=new BoardApi(stagedOrigin,key);openLastRoom();
        }else login();
    }
    @Override protected void onSaveInstanceState(Bundle out){super.onSaveInstanceState(out);out.putString("pendingShortcut",pendingShortcut);out.putString("draft",message());saveComposer();out.putInt("count",count);out.putInt("hold",holdIndex);
        out.putBoolean("read",readChecked);out.putBoolean("ask",askChecked);
        out.putString("first",firstChoice);out.putString("second",secondChoice);}
    @Override protected void onResume(){super.onResume();active=true;handler.removeCallbacks(poll);handler.post(poll);if(api==null&&pendingShortcut!=null)note("登录学校教师账号后继续快捷操作。");runShortcut();}
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);
        setIntent(intent);
        String action=shortcutAction(intent);
        if(action==null)return;
        pendingShortcut=action;
        if(api==null)note("登录学校教师账号后继续快捷操作。");
        runShortcut();
    }
    @Override protected void onPause(){active=false;handler.removeCallbacks(poll);boardAudio.stop(true);super.onPause();}
    @Override protected void onStop(){recording.set(false);stopPlayer();boardAudio.stop(true);super.onStop();}
    @Override protected void onDestroy(){recording.set(false);stopPlayer();boardAudio.stop(true);inboxExecutor.shutdownNow();presenceExecutor.shutdownNow();executor.shutdownNow();super.onDestroy();}
    final ExecutorService presenceExecutor=Executors.newSingleThreadExecutor();
    boolean checkingPresence;
    final Runnable poll=new Runnable(){public void run(){
        if(!active)return;
        refreshState();
        pollInbox();
        handler.removeCallbacks(this);
        handler.postDelayed(this,5000);
    }};
    TextView statusView;
    private <T> void work(String progress,Job<T> job,Done<T> done){
        if(busy){if(progress!=null)toast("请等当前操作完成");return;}
        busy=true;if(progress!=null)note(progress);
        executor.execute(()->{try{
            final T result=job.run();runOnUiThread(()->{busy=false;if(isDestroyed()||isFinishing())return;done.show(result);runShortcut();});
        }catch(Exception e){runOnUiThread(()->{busy=false;if(isDestroyed()||isFinishing())return;
            if(progress==null){if(statusView!=null)statusView.setText("连接状态待确认");}
            else note(error(e));
            if(pendingShortcut!=null){pendingShortcut=null;toast("快捷操作未完成，请重试。");}
        });}});
    }
    String error(Exception e){
        if(e instanceof javax.net.ssl.SSLException)return "证书验证失败，请核对学校服务器地址和手机时间。";
        if(e instanceof java.net.SocketTimeoutException)return "请求超时，请先核对教室状态再重试。";
        return e.getMessage()==null?"操作失败，请检查网络和白板。":e.getMessage();
    }
    void toast(String s){Toast.makeText(this,s,Toast.LENGTH_SHORT).show();}
    void note(String s){if(notice!=null){notice.setText(s);notice.setVisibility(s.isEmpty()?View.GONE:View.VISIBLE);}}
    int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    GradientDrawable rounded(int color,int rad){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(rad));return d;}
    GradientDrawable outlined(int color,int stroke,int rad){GradientDrawable d=rounded(color,rad);d.setStroke(dp(1),stroke);return d;}
    void shell(String title){
        editor=null;holdControl=null;statusView=null;feedback=null;
        getWindow().setStatusBarColor(surface);getWindow().setNavigationBarColor(surface);
        if(android.os.Build.VERSION.SDK_INT>=23){
            getWindow().getDecorView().setSystemUiVisibility(night()?0:View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
        root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);root.setBackgroundColor(BG);
        heading=new LinearLayout(this);heading.setOrientation(LinearLayout.VERTICAL);
        heading.setPadding(dp(16),dp(12),dp(16),dp(10));heading.setBackgroundColor(surface);root.addView(heading);
        LinearLayout bar=row(heading);
        if(!title.isEmpty()){
            TextView name=text(bar,title,23,INK);name.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
            name.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
        }
        if(api!=null){
            Button web=new Button(this);web.setText("服务端网页");bar.addView(web);
            web.setOnClickListener(v->openServerPages(api.base));
        }
        Button appearance=new Button(this);appearance.setText("外观");bar.addView(appearance);
        appearance.setOnClickListener(v->{if(movable())appearanceSettings();});
        View sep=new View(this);sep.setBackgroundColor(LINE);root.addView(sep,new LinearLayout.LayoutParams(-1,dp(1)));
        notice=text(root,"",14,BLUE);notice.setBackgroundColor(BLUE_SOFT);notice.setPadding(dp(16),dp(8),dp(16),dp(8));notice.setMaxLines(3);
        notice.setOnClickListener(v->new AlertDialog.Builder(this).setMessage(notice.getText()).setPositiveButton("关闭",null).show());
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);note("");
        scroll=new ScrollView(this);scroll.setFillViewport(true);root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        page=new LinearLayout(this);page.setOrientation(LinearLayout.VERTICAL);page.setPadding(dp(14),dp(6),dp(14),dp(22));
        page.setFocusableInTouchMode(true);scroll.addView(page);setContentView(root);
    }
    TextView text(LinearLayout parent,String s,int size,int color){TextView t=new TextView(this);t.setText(s);t.setTextColor(color);t.setTextSize(size);t.setPadding(0,dp(4),0,dp(4));parent.addView(t);return t;}
    LinearLayout card(String title){
        LinearLayout box=new LinearLayout(this);box.setOrientation(1);box.setBackground(outlined(surface,LINE,16));
        box.setPadding(dp(16),dp(14),dp(16),dp(14));
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.topMargin=dp(12);page.addView(box,lp);
        if(!title.isEmpty()){TextView h=text(box,title,17,INK);h.setTypeface(Typeface.DEFAULT,Typeface.BOLD);h.setPadding(0,0,0,dp(8));}
        return box;
    }
    EditText input(LinearLayout box,String label,String initial,int type){
        text(box,label,13,MUTED);EditText e=new EditText(this);e.setSingleLine(true);e.setInputType(type);e.setText(initial);e.setTextSize(16);e.setTextColor(INK);e.setHintTextColor(SUBTLE);
        e.setBackground(rounded(FIELD,11));e.setPadding(dp(12),dp(10),dp(12),dp(10));
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.bottomMargin=dp(6);
        box.addView(e,lp);return e;
    }
    Button styledButton(LinearLayout box,String label,int bg,int fg,Runnable action){
        Button b=new Button(this);b.setText(label);b.setTextSize(15);b.setTextColor(fg);b.setAllCaps(false);
        b.setTypeface(Typeface.DEFAULT,Typeface.BOLD);b.setMinHeight(dp(44));b.setMinimumHeight(dp(44));
        b.setStateListAnimator(null);paintButton(b,bg,fg);pressable(b);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.topMargin=dp(8);
        if(box.getOrientation()==LinearLayout.HORIZONTAL){lp.width=0;lp.weight=1;lp.setMargins(dp(3),dp(6),dp(3),0);b.setMinWidth(0);b.setPadding(dp(6),dp(8),dp(6),dp(8));}
        else b.setPadding(dp(14),dp(10),dp(14),dp(10));
        box.addView(b,lp);b.setOnClickListener(v->action.run());return b;
    }
    void paintButton(Button b,int bg,int fg){b.setTextColor(fg);b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x26000000),rounded(bg,12),rounded(Color.BLACK,12)));}
    // 按压反馈：水波纹 + 轻微缩小，松手回弹
    @SuppressWarnings("ClickableViewAccessibility")
    static void pressable(View b){b.setOnTouchListener((v,e)->{int a=e.getActionMasked();
        if(a==MotionEvent.ACTION_DOWN)v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start();
        else if(a==MotionEvent.ACTION_UP||a==MotionEvent.ACTION_CANCEL)v.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
        return false;});}
    void button(LinearLayout box,String label,boolean primary,Runnable action){
        styledButton(box,label,primary?BLUE:BLUE_SOFT,primary?Color.WHITE:BLUE,action);
    }
    Spinner select(LinearLayout box,String label,String[] list,int index){
        text(box,label,13,MUTED);Spinner s=new Spinner(this);ArrayAdapter<String> a=new ArrayAdapter<>(this,android.R.layout.simple_spinner_item,list);a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);s.setAdapter(a);if(index>=0&&index<list.length)s.setSelection(index);s.setMinimumHeight(dp(44));s.setBackground(rounded(FIELD,11));s.setPadding(dp(8),dp(4),dp(8),dp(4));box.addView(s);return s;
    }
    boolean movable(){if(recording.get()||busy){toast(recording.get()?"请先结束录音":"请等当前操作完成");return false;}return true;}
    String message(){return editor!=null?editor.getText().toString():draft;}
    String validText()throws IOException{
        String s=message().trim();if(s.isEmpty()||s.length()>600||s.split("\\r\\n|[\\r\\n]",-1).length>16)throw new IOException("请填写 1 至 600 个字符，最多 16 行。");return s;
    }
    String appVer(){
        try{return "v"+getPackageManager().getPackageInfo(getPackageName(),0).versionName;}catch(Exception e){return "v3.6.10";}
    }
    String roomDisplay(String id,String label){
        if(label==null||label.isEmpty()||label.equals(id))return id;
        return label+"（"+id+"）";
    }
    void login(){
        api=null;room="";shell("教师登录 · "+appVer());LinearLayout box=card("登录学校服务器");
        EditText host=input(box,"HTTPS 地址",stagedOrigin,17);host.setHint("https://服务器IP:端口");
        button(box,"服务端网页",false,()->openServerPages(host.getText().toString()));
        EditText user=input(box,"教师账号",stagedUser,1),pw=input(box,"密码","",129);
        button(box,"登录",true,()->{
            String u=user.getText().toString().trim(),s=host.getText().toString(),p=pw.getText().toString();
            if(u.isEmpty()||p.isEmpty()){note("请输入账号和密码");return;}
            work("正在登录…",()->{String base=BoardApi.origin(s);String t=new BoardApi(base,"").post("/account/login",BoardApi.bytes("user="+BoardApi.form(u)+"&password="+BoardApi.form(p)),null);
                if(!t.matches("[a-f0-9]{32}"))throw new IOException("服务器登录响应无效");return new BoardApi(base,t);
            },agent->{api=agent;stagedOrigin=api.base;stagedUser=u;pref.edit().putString("origin",api.base).putString("user",u).putString("session",api.token).apply();pw.setText("");openLastRoom();});
        });
    }
    private void openServerPages(String address){
        final String origin;
        try{origin=BoardApi.origin(address);}
        catch(Exception e){note(error(e));return;}
        new AlertDialog.Builder(this).setTitle("服务端网页")
            .setItems(new String[]{"教师工作台","管理后台"},(dialog,index)->{
                Intent link=new Intent(Intent.ACTION_VIEW,Uri.parse(origin+(index==0?"/teacher":"/admin")));
                try{startActivity(link);}
                catch(ActivityNotFoundException e){note("手机没有可打开网页的浏览器。");}
            }).show();
    }
    private String shortcutAction(Intent intent){
        String action=intent.getAction();
        if(action==null||!action.startsWith(SHORTCUT_PREFIX))return null;
        String name=action.substring(SHORTCUT_PREFIX.length());
        switch(name){
            case "inbox": case "preview": case "switch_class": case "send_text": return name;
            default: return null;
        }
    }
    private void runShortcut(){
        if(!active||busy||recording.get()||api==null||pendingShortcut==null)return;
        String action=pendingShortcut;
        pendingShortcut=null;
        if(action.equals("inbox")){inbox();return;}
        if(ids.isEmpty()){note("此账号没有可操作的教室。");return;}
        if(action.equals("switch_class")){switchClass();return;}
        if(ids.indexOf(room)<0){
            String last=pref.getString(roomPref(),"");
            if(!ids.contains(last)){note("请先选择要操作的教室。");return;}
            enterRoom(last);
        }
        if(action.equals("preview"))openCall(true);
        else shortcutText();
    }
    private void dictate(int request,String prompt){
        Intent intent=new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT,prompt)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS,1);
        try{startActivityForResult(intent,request);}
        catch(ActivityNotFoundException e){toast("系统语音输入不可用，请手动输入或选择。");}
    }
    private void shortcutText(){
        final BoardApi client=api;
        final String target=room;
        final String label=roomDisplay(target,names.get(ids.indexOf(target)));
        LinearLayout fields=new LinearLayout(this);fields.setOrientation(1);fields.setPadding(dp(20),0,dp(20),0);
        final EditText text=new EditText(this);text.setHint("输入或口述文字");text.setMinLines(2);
        text.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        fields.addView(text,new LinearLayout.LayoutParams(-1,-2));
        final CheckBox read=new CheckBox(this);read.setText("同时朗读");read.setChecked(true);fields.addView(read);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("发给 "+label).setView(fields)
            .setNegativeButton("取消",null).setNeutralButton("语音输入",null).setPositiveButton("发送",null).create();
        dialog.setOnDismissListener(d->{if(shortcutEditor==text)shortcutEditor=null;});
        dialog.show();
        shortcutEditor=text;
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v->dictate(DICTATE_TEXT,"请口述要发送的文字"));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String value=text.getText().toString().trim();
            if(value.isEmpty()||value.length()>600||value.split("\r\n|[\r\n]",-1).length>16){
                text.setError("请输入 1 至 600 个字符，最多 16 行。");return;
            }
            if(client!=api||!target.equals(room)){dialog.dismiss();note("当前班级已变化，请重新发起快捷操作。");return;}
            if(!movable())return;
            String command=read.isChecked()?"read":"text";
            dialog.dismiss();
            work("正在发送…",()->client.send(target,command,BoardApi.bytes(value)),reply->{
                if(client==api&&target.equals(room)){if(statusView!=null)statusView.setText(stateLabel(reply));note("白板已确认接收");}
            });
        });
    }
    private void selectSpokenClass(String query){
        String value=query.trim();
        int match=-1;
        for(int i=0;i<ids.size();i++){
            if(!value.equalsIgnoreCase(ids.get(i))&&!value.equalsIgnoreCase(names.get(i))&&
               !value.equalsIgnoreCase(roomDisplay(ids.get(i),names.get(i))))continue;
            if(match>=0){toast("有多个班级匹配，请使用班级编号。");switchClass();return;}
            match=i;
        }
        if(match<0){toast("找不到这个班级，请从列表选择。");switchClass();return;}
        if(!ids.get(match).equals(room))enterRoom(ids.get(match));
    }

    String roomPref(){return "last|"+stagedOrigin+"|"+stagedUser;}
    void openLastRoom(){
        String id=pref.getString(roomPref(),"");
        String label=pref.getString(roomPref()+"|label","");
        ids.clear();names.clear();
        if(!id.isEmpty()&&!label.isEmpty()){ids.add(id);names.add(label);room=id;tab="文字";roomScreen();}
        else {shell("课堂白板 · "+appVer()); button(page,"重新读取班级",false,()->loadRooms(true));button(page,"返回登录",false,()->{if(movable())login();});}
        loadRooms(true);
    }
    void enterRoom(String id){
        room=id;tab="文字";pref.edit().putString(roomPref(),id).putString(roomPref()+"|label",names.get(ids.indexOf(id))).apply();
        roomScreen();
    }
    void roomsScreen(){
        room="";shell("我的教室 · "+appVer());
        for(int i=0;i<ids.size();i++){
            final String id=ids.get(i),label=names.get(i);
            LinearLayout c=card(roomDisplay(id,label));
            LinearLayout acts=row(c);
            button(acts,"进入控制",true,()->{if(!movable())return;enterRoom(id);});
            button(acts,"看白板画面",false,()->{if(!movable())return;room=id;openCall(true);});
            styledButton(acts,"实时通话",GREEN_SOFT,0xff1a7f37,()->{if(!movable())return;room=id;openCall(false);});
        }
        LinearLayout ops=card("");
        button(ops,"所有教室的白板消息",false,this::inbox);
        button(ops,"刷新教室列表",false,this::loadRooms);
        styledButton(ops,"退出账号",RED_SOFT,RED,()->{if(!movable())return;pref.edit().remove("session").apply();ids.clear();names.clear();api=null;draft="";photo=null;clip=null;gallery.clear();visiblePhotos.clear();login();});
    }
    void loadRooms(){loadRooms(false);}
    void loadRooms(boolean resume){work("正在读取教室…",()->api.post("/account/rooms",new byte[0],null),raw->{
        ids.clear();names.clear();for(String row:raw.split("\n")){String[] parts=row.split("\t",2);if(parts[0].matches("[a-z0-9][a-z0-9-]{0,30}")){ids.add(parts[0]);names.add(parts.length==2&&!parts[1].trim().isEmpty()?parts[1]:parts[0]);}}
        if(resume&&!ids.isEmpty()){String last=pref.getString(roomPref(),"");enterRoom(ids.contains(last)?last:ids.get(0));return;}
        roomsScreen();note(ids.isEmpty()?"该账号尚未分配教室":"请选择要控制的班级");});}
    String stateLabel(String s){
        String v=s.split("\\|")[0];
        switch(v){case "idle":return "● 白板在线 · 待机";case "offline":return "● 白板离线";case "read":return "● 白板在线 · 正在朗读";case "text":return "● 白板在线 · 展示文字";case "photo":return "● 白板在线 · 展示图片";case "audio":return "● 白板在线 · 播放音频";default:return "状态待确认";}
    }
    void refreshState(){
        if(!active||checkingPresence||statusView==null||room.isEmpty())return;
        final String id=room; final TextView dest=statusView; final BoardApi client=api;
        checkingPresence=true;
        presenceExecutor.execute(()->{
            String label, response="";
            try {label=stateLabel(client.status(id));if(!label.contains("离线"))try{String f=client.plan(id,"feedback");if(f.startsWith("B1|"))response=f.substring(3);}catch(Exception ignored){}}catch(Exception ex){label="状态未知 · 请检查连接或班级授权";}
            final String value=label, reply=response;
            runOnUiThread(()->{
                checkingPresence=false;
                if(!active||isDestroyed()||isFinishing())return;
                if(dest==statusView&&id.equals(room)&&client==api){
                    dest.setText(value);
                    dest.setTextColor(value.contains("在线")?0xff1a7f37:value.contains("离线")?RED:MUTED);
                    if(feedback!=null)feedback.setText(reply.isEmpty()?"暂时无法读取学生回应":reply);
                }
                else refreshState();
            });
        });
    }
    void saveComposer(){
        if(editor==null||holdControl==null)return;
        draft=message();holdIndex=holdControl.getSelectedItemPosition();
        readChecked=speakControl.isChecked();askChecked=askControl.isChecked();
        firstChoice=firstControl.getText().toString();secondChoice=secondControl.getText().toString();
    }
    LinearLayout row(LinearLayout parent){
        LinearLayout r=new LinearLayout(this);r.setOrientation(LinearLayout.HORIZONTAL);
        parent.addView(r,new LinearLayout.LayoutParams(-1,-2));return r;
    }
    void switchClass(){
        if(!movable())return;
        saveComposer();
        String[] choices=new String[ids.size()+1];
        for(int i=0;i<ids.size();i++)choices[i]=roomDisplay(ids.get(i),names.get(i));
        choices[ids.size()]="教室列表";
        new AlertDialog.Builder(this).setTitle("切换班级 · "+appVer())
            .setSingleChoiceItems(choices,ids.indexOf(room),(dialog,i)->{
                dialog.dismiss();
                if(i==ids.size())roomsScreen();
                else if(!room.equals(ids.get(i)))enterRoom(ids.get(i));
            }).setNeutralButton("语音选班",(d,w)->dictate(DICTATE_CLASS,"请说出班级名称或编号")).setNegativeButton("取消",null).show();
    }
    void roomScreen(){
        boardAudio.stop(true);
        saveComposer();shell("");
        LinearLayout header=row(heading);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView name=text(header,roomDisplay(room,names.get(ids.indexOf(room))),20,INK);
        name.setTypeface(Typeface.DEFAULT,Typeface.BOLD);name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));name.setOnClickListener(v->switchClass());
        Button change=new Button(this);change.setText("切换班级");change.setTextSize(13);change.setTextColor(BLUE);change.setAllCaps(false);
        change.setTypeface(Typeface.DEFAULT,Typeface.BOLD);change.setStateListAnimator(null);change.setMinimumHeight(dp(34));change.setMinHeight(dp(34));
        change.setPadding(dp(12),dp(4),dp(12),dp(4));change.setBackground(rounded(BLUE_SOFT,18));
        header.addView(change);change.setOnClickListener(v->switchClass());
        statusView=text(heading,"正在查询白板状态…",13,MUTED);refreshState();
        if(tab.equals("文字")){quickBar();textPanel();}
        else if(tab.equals("看白板"))boardPanel();
        else if(tab.equals("图片")){desktopPanel();photoPanel();}
        else if(tab.equals("语音")){quickBar();audioPanel();}
        else settings();
        View navSep=new View(this);navSep.setBackgroundColor(LINE);root.addView(navSep,new LinearLayout.LayoutParams(-1,dp(1)));
        LinearLayout nav=row(root);nav.setBackgroundColor(surface);nav.setPadding(dp(6),dp(4),dp(6),dp(8));
        for(String item:new String[]{"文字","看白板","图片","语音","设置"}){
            boolean selected=tab.equals(item);
            Button b=styledButton(nav,item,selected?BLUE_SOFT:Color.TRANSPARENT,selected?BLUE:SUBTLE,()->{if(!selected&&movable()){tab=item;roomScreen();}});
            b.setTextSize(13);b.setMinHeight(dp(40));b.setMinimumHeight(dp(40));
            b.setSelected(selected);
        }
    }
    void quickBar(){
        LinearLayout bar=card("");
        bar.setPadding(dp(12),dp(8),dp(12),dp(10));
        LinearLayout actions=row(bar);
        button(actions,"看白板画面",true,()->openCall(true));
        styledButton(actions,"实时通话",GREEN,Color.WHITE,()->openCall(false));
    }
    void boardPanel(){
        LinearLayout box=card("白板实时画面");
        box.setPadding(dp(8),dp(10),dp(8),dp(12));
        ImageView img=new ImageView(this);img.setScaleType(ImageView.ScaleType.FIT_CENTER);
        img.setBackground(rounded(0xff000000,12));img.setClipToOutline(true);
        int stageH=Math.max(dp(280),(int)(getResources().getDisplayMetrics().heightPixels*0.44f));
        box.addView(img,-1,stageH);
        TextView hint=text(box,"正在连接白板画面…（拖动画面可移动白板图片）",13,MUTED);
        final BoardApi client=api;final String id=room;
        final boolean[] playing={true};final String[] frameHash={"00000000"};
        final Runnable refresh=new Runnable(){public void run(){
            if(!active||!playing[0]||!img.isShown()||api!=client||!room.equals(id))return;
            executor.execute(()->{try{Bitmap b=client.desktop(id,frameHash);runOnUiThread(()->{
                if(active&&playing[0]&&img.isShown()&&api==client&&room.equals(id)){
                    if(b!=null)img.setImageBitmap(b);hint.setText("实时高清主屏幕 · 拖动画面可移动白板图片");handler.postDelayed(this,650);
                }
            });}catch(Exception e){frameHash[0]="00000000";runOnUiThread(()->{if(img.isShown()){playing[0]=false;hint.setText(e.getMessage());}});}});
        }};
        img.setContentDescription("在预览上拖动以移动白板图片");
        new PhotoDrag(img,client,id,executor,this::note);
        LinearLayout acts=row(box);
        button(acts,"横屏全屏看白板",true,()->openCall(true));
        styledButton(acts,"实时通话",GREEN,Color.WHITE,()->openCall(false));
        LinearLayout acts2=row(box);
        button(acts2,"暂停 / 恢复预览",false,()->{
            playing[0]=!playing[0];handler.removeCallbacks(refresh);
            if(playing[0]){frameHash[0]="00000000";hint.setText("正在重新连接白板画面…");refresh.run();}
            else hint.setText("预览已暂停");
        });
        styledButton(acts2,"退出白板展示",RED_SOFT,RED,()->send("hide",new byte[0]));
        LinearLayout audRow=row(box);
        final Button[] audBtns=new Button[2];
        BoardAudioMonitor.Listener audListener=new BoardAudioMonitor.Listener(){
            @Override public void onState(int mask){runOnUiThread(()->{
                if(audBtns[0]!=null){boolean on=(mask&1)!=0;audBtns[0].setText(on?"电脑声音：开":"电脑声音：关");audBtns[0].setBackground(rounded(on?GREEN:FIELD,12));audBtns[0].setTextColor(on?Color.WHITE:INK);}
                if(audBtns[1]!=null){boolean on=(mask&2)!=0;audBtns[1].setText(on?"教室麦：开":"教室麦：关");audBtns[1].setBackground(rounded(on?GREEN:FIELD,12));audBtns[1].setTextColor(on?Color.WHITE:INK);}
            });}
            @Override public void onError(String message){runOnUiThread(()->{if(message!=null&&!message.isEmpty())note(message);});}
        };
        audBtns[0]=styledButton(audRow,"电脑声音：关",FIELD,INK,()->boardAudio.toggle(1,client,id,audListener));
        audBtns[1]=styledButton(audRow,"教室麦：关",FIELD,INK,()->boardAudio.toggle(2,client,id,audListener));
        LinearLayout fbBox=card("课堂状态与回应");
        feedback=text(fbBox,"正在读取学生回应…",15,INK);
        LinearLayout zoom=row(fbBox);
        button(zoom,"放大画面",false,()->send("scene",BoardApi.bytes("+")));
        button(zoom,"适应屏幕",false,()->send("scene",BoardApi.bytes("=")));
        button(zoom,"缩小画面",false,()->send("scene",BoardApi.bytes("-")));
        handler.post(refresh);
    }
    void desktopPanel(){
        LinearLayout box=card("白板实时画面");
        box.setPadding(dp(8),dp(10),dp(8),dp(12));
        ImageView img=new ImageView(this);img.setScaleType(ImageView.ScaleType.FIT_CENTER);
        img.setBackground(rounded(0xff000000,12));img.setClipToOutline(true);
        box.addView(img,-1,dp(260));img.setVisibility(View.GONE);
        final BoardApi client=api;final String id=room;final String[] frameHash={"00000000"};
        final Runnable refresh=new Runnable(){public void run(){
            if(!active||!img.isShown()||api!=client||!room.equals(id))return;
            executor.execute(()->{try{Bitmap b=client.desktop(id,frameHash);runOnUiThread(()->{
                if(active&&img.isShown()&&api==client&&room.equals(id)){if(b!=null)img.setImageBitmap(b);handler.postDelayed(this,700);}
            });}catch(Exception e){frameHash[0]="00000000";runOnUiThread(()->{if(img.isShown()){img.setVisibility(View.GONE);note(e.getMessage());}});}});
        }};
        LinearLayout actions=row(box);
        button(actions,"展开 / 收起",false,()->{boolean show=img.getVisibility()!=View.VISIBLE;
            frameHash[0]="00000000";img.setVisibility(show?View.VISIBLE:View.GONE);handler.removeCallbacks(refresh);if(show)refresh.run();});
        button(actions,"横屏看白板",true,()->openCall(true));
        styledButton(actions,"实时通话",GREEN,Color.WHITE,()->openCall(false));
        if(tab.equals("图片")){
            img.setContentDescription("在预览上拖动以移动白板图片");
            new PhotoDrag(img,client,id,executor,this::note);
        }
    }
    void openCall(boolean previewOnly){
        if(!movable())return;
        stopPlayer();boardAudio.stop(true);
        startActivity(new Intent(this,CallActivity.class).putExtra("room",room)
            .putExtra("label",roomDisplay(room,names.get(ids.indexOf(room)))).putExtra("previewOnly",previewOnly));
    }
    void send(String action,byte[] data){final String id=room;
        work("正在发送…",()->api.send(id,action,data),s->{statusView.setText(stateLabel(s));note("白板已确认接收");});}
    void textPanel(){
        LinearLayout box=card("文字通知");editor=new EditText(this);editor.setHint("请输入通知内容，支持换行");editor.setGravity(51);editor.setMinLines(3);editor.setText(draft);
        editor.setTextColor(INK);editor.setHintTextColor(SUBTLE);editor.setTextSize(16);editor.setBackground(rounded(FIELD,12));editor.setPadding(dp(12),dp(10),dp(12),dp(10));
        editor.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(600)});box.addView(editor);
        String[] counts=new String[11];counts[0]="使用教室默认";for(int i=1;i<=10;i++)counts[i]=i+" 遍";
        editor.setSingleLine(false);editor.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        Spinner hold=select(box,"展示时长",new String[]{"手动结束","10 秒","30 秒","1 分钟","3 分钟"},holdIndex);
        CheckBox speak=new CheckBox(this),ask=new CheckBox(this);speak.setText("同时朗读");ask.setText("请学生在白板上回应");speak.setTextColor(INK);ask.setTextColor(INK);speak.setChecked(readChecked);ask.setChecked(askChecked);LinearLayout toggles=row(box);toggles.setPadding(0,dp(6),0,dp(4));toggles.addView(speak);toggles.addView(ask);
        LinearLayout choices=new LinearLayout(this);choices.setOrientation(1);box.addView(choices);
        EditText first=input(choices,"选项一",firstChoice,1),second=input(choices,"选项二",secondChoice,1);
        firstControl=first;secondControl=second;holdControl=hold;speakControl=speak;askControl=ask;
        for(EditText option:new EditText[]{first,second})option.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(16)});
        choices.setVisibility(ask.isChecked()?View.VISIBLE:View.GONE);
        LinearLayout repeatBox=new LinearLayout(this);repeatBox.setOrientation(1);box.addView(repeatBox);
        final Spinner repeats=select(repeatBox,"本条朗读次数",counts,count);repeats.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){public void onNothingSelected(AdapterView<?> p){}public void onItemSelected(AdapterView<?> p,View v,int i,long l){count=i;}});
        Runnable repeatVisibility=()->repeatBox.setVisibility(speak.isChecked()&&!ask.isChecked()&&hold.getSelectedItemPosition()==0?View.VISIBLE:View.GONE);
        hold.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){
            public void onNothingSelected(AdapterView<?> parent){}
            public void onItemSelected(AdapterView<?> parent,View view,int index,long id){repeatVisibility.run();}
        });
        speak.setOnCheckedChangeListener((v,on)->repeatVisibility.run());
        ask.setOnCheckedChangeListener((v,on)->{choices.setVisibility(on?View.VISIBLE:View.GONE);repeatVisibility.run();});
        repeatVisibility.run();
        button(box,"发送到当前班级",true,()->{try{String a=first.getText().toString().trim(),b=second.getText().toString().trim();
            if(ask.isChecked()&&(a.isEmpty()||b.isEmpty()||a.equals(b)||a.length()>16||b.length()>16||(a+b).matches("(?s).*\\p{Cc}.*")))throw new IOException("请填写两个不同的单行选项，每项最多 16 字");
            if(speak.isChecked()&&!ask.isChecked()&&hold.getSelectedItemPosition()==0&&repeats.getSelectedItemPosition()>0){
                send("readn",BoardApi.bytes((repeats.getSelectedItemPosition()-1)+validText()));return;
            }
            send("scene",BoardApi.bytes("Q"+hold.getSelectedItemPosition()+(ask.isChecked()?"2":"0")+(speak.isChecked()?"1":"0")+(ask.isChecked()?a+"\n"+b+"\n":"")+validText()));}catch(Exception e){note(error(e));}});
        LinearLayout classroom=card("课堂状态");
        feedback=text(classroom,"正在读取学生回应…",15,INK);
        LinearLayout controls=row(classroom);
        button(controls,"看白板画面",false,()->{tab="看白板";roomScreen();});styledButton(controls,"结束展示",RED_SOFT,RED,()->send("hide",new byte[0]));
        LinearLayout extra=card("文字工具");
        shelf(extra,false);

        button(extra,"文字样式与朗读设置",false,()->work("正在读取…",()->api.plan(room,"list4"),this::prefsDialog));
        button(extra,"朗读音色",false,()->work("正在读取…",()->api.plan(room,"voices"),this::voices));
        button(extra,"插播朗读，结束后恢复",false,this::interrupt);button(extra,"多班级播报",false,this::groupRead);
        button(extra,"添加定时朗读",false,this::schedule);
        button(extra,"白板消息与任务反馈",false,this::inbox);
    }
    void interrupt(){try{send("scene",BoardApi.bytes("I"+validText()));
    }catch(IOException e){note(e.getMessage());}}
    void groupRead(){
        final String s;try{s=validText();}catch(Exception e){note(error(e));return;}
        boolean[] marked=new boolean[ids.size()];marked[ids.indexOf(room)]=true;
        new AlertDialog.Builder(this).setTitle("选择播报班级").setMultiChoiceItems(names.toArray(new String[0]),marked,(d,i,v)->marked[i]=v).setNegativeButton("取消",null).setPositiveButton("发送",(d,w)->{
            final int c=count;ArrayList<Integer> targets=new ArrayList<>();for(int i=0;i<marked.length;i++)if(marked[i])targets.add(i);
            if(targets.isEmpty()){note("请至少选择一个班级");return;}
            work("正在逐班发送…",()->{StringBuilder result=new StringBuilder();for(int i:targets){result.append(names.get(i)).append(" · ");try{api.send(ids.get(i),c==0?"read":"readn",BoardApi.bytes(c==0?s:(c-1)+s));result.append("已确认");}catch(Exception e){result.append(error(e));}result.append("\n");}return result.toString().trim();},this::note);
        }).show();
    }
    final ExecutorService inboxExecutor=Executors.newSingleThreadExecutor();
    boolean checkingInbox;
    void pollInbox(){
        if(checkingInbox||api==null||ids.isEmpty()||!hasWindowFocus())return;
        final BoardApi client=api;
        final String account=roomPref();
        final ArrayList<String> rooms=new ArrayList<>(ids);
        checkingInbox=true;
        inboxExecutor.execute(()->{
            final LinkedHashMap<String,Long> cursors=new LinkedHashMap<>();
            final LinkedHashMap<String,String> notifications=new LinkedHashMap<>();
            for(String id:rooms){
                if(Thread.currentThread().isInterrupted())break;
                try{
                    String raw=client.room(id,"inbox",new byte[0],null);
                    long previous=pref.getLong(account+"|inbox|"+id,-1),latest=0;
                    StringBuilder body=new StringBuilder();
                    String[] rows=raw.split("\n");
                    for(int i=rows.length-1;i>=0;i--){
                        String[] fields=rows[i].split("\t",3);
                        if(fields.length!=3)continue;
                        long seq=Long.parseLong(fields[0]);
                        latest=Math.max(latest,seq);
                        if(previous>=0&&seq>previous){
                            if(body.length()>0)body.append("\n\n");
                            body.append(fields[2]);
                        }
                    }
                    if(previous!=latest)cursors.put(id,latest);
                    if(body.length()>0)notifications.put(id,body.toString());
                }catch(Exception ignored){/* Retry on the next foreground poll. */}
            }
            runOnUiThread(()->{
                checkingInbox=false;
                if(!active||client!=api||isFinishing()||isDestroyed()||!hasWindowFocus())return;
                SharedPreferences.Editor changes=pref.edit();
                ArrayList<String> lines=new ArrayList<>();
                for(Map.Entry<String,Long> entry:cursors.entrySet()){
                    String id=entry.getKey();int index=ids.indexOf(id);
                    if(index<0)continue;
                    if(notifications.containsKey(id))lines.add(roomDisplay(id,names.get(index))+"\n"+notifications.get(id));
                    changes.putLong(account+"|inbox|"+id,entry.getValue());
                }
                if(!lines.isEmpty())messageDialog("新白板消息",android.text.TextUtils.join("\n\n",lines));
                changes.apply();
            });
        });
    }
    void appearanceSettings(){
        LinearLayout box=new LinearLayout(this);box.setOrientation(1);box.setPadding(dp(20),0,dp(20),0);
        Spinner theme=select(box,"主题",new String[]{"跟随系统","浅色","夜间"},pref.getInt("appearanceTheme",0));
        Spinner size=select(box,"界面字号",new String[]{"标准","大","更大"},pref.getInt("appearanceFont",0));
        new AlertDialog.Builder(this).setTitle("外观").setView(box).setNegativeButton("取消",null)
            .setPositiveButton("应用",(d,w)->{
                pref.edit().putInt("appearanceTheme",theme.getSelectedItemPosition())
                    .putInt("appearanceFont",size.getSelectedItemPosition()).apply();
                recreate();
            }).show();
    }
    void messageDialog(String title,String content){
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(title).setMessage(content)
            .setPositiveButton("知道了",null).show();
        dialog.getWindow().setLayout(Math.min(dp(640),(int)(getResources().getDisplayMetrics().widthPixels*.94)), -2);
        TextView body=dialog.findViewById(android.R.id.message);
        if(body!=null)body.setTextSize(18);
    }
    static final int SAVE_INBOX_IMAGE=19;
    byte[] inboxImageDraft;
    static final class InboxPhoto {
        final String room,title;
        final long seq;
        InboxPhoto(String room,String title,long seq){this.room=room;this.title=title;this.seq=seq;}
    }
    void inbox(){
        final BoardApi client=api;
        final TreeMap<Long,InboxPhoto> photos=new TreeMap<>(Collections.reverseOrder());
        work("正在读取各班消息…",()->{
            TreeMap<Long,String> items=new TreeMap<>(Collections.reverseOrder());
            ArrayList<String> failed=new ArrayList<>();
            for(String line:client.post("/account/rooms",new byte[0],null).split("\n")){
                String[] r=line.split("\t",2);
                if(r.length!=2)continue;
                String label=roomDisplay(r[0],r[1]);
                try{
                    for(String row:client.room(r[0],"inbox",BoardApi.bytes("images"),null).split("\n")){
                        String[] f=row.split("\t",4);
                        if(f.length<3)continue;
                        long id=Long.parseLong(f[0]);
                        String title=label+" · "+DateFormat.getDateTimeInstance().format(new Date(Long.parseLong(f[1])*1000));
                        items.put(id,title+"\n"+f[2]);
                        if(f.length==4&&f[3].equals("image"))photos.put(id,new InboxPhoto(r[0],title,id));
                    }
                }catch(Exception e){failed.add(label);}
            }
            String text=android.text.TextUtils.join("\n\n",items.values());
            if(!failed.isEmpty())text+="\n未能读取："+android.text.TextUtils.join("、",failed);
            return text.isEmpty()?"暂无消息":text.trim();
        },content->{
            if(!active||api!=client)return;
            if(photos.isEmpty()){messageDialog("所有教室 · 白板消息",content);return;}
            new AlertDialog.Builder(this).setTitle("所有教室 · 白板消息").setMessage(content)
                .setPositiveButton("关闭",null).setNeutralButton("保存原图",(dialog,index)->chooseInboxPhoto(client,new ArrayList<>(photos.values()))).show();
        });
    }
    void chooseInboxPhoto(BoardApi client,ArrayList<InboxPhoto> photos){
        String[] titles=new String[photos.size()];
        for(int i=0;i<titles.length;i++)titles[i]=photos.get(i).title;
        new AlertDialog.Builder(this).setTitle("选择原图").setItems(titles,(dialog,index)->{
            if(api!=client)return;
            InboxPhoto photo=photos.get(index);
            work("正在下载原图…",()->client.inboxImage(photo.room,photo.seq),bytes->{
                if(api!=client||bytes.length==0)return;
                inboxImageDraft=bytes;
                boolean png=(bytes[0]&255)==137;
                try{startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(png?"image/png":"image/jpeg").putExtra(Intent.EXTRA_TITLE,"ClassBoard-"+photo.seq+(png?".png":".jpg")),SAVE_INBOX_IMAGE);}
                catch(ActivityNotFoundException ex){inboxImageDraft=null;note("没有可用的文件保存器");}
            });
        }).show();
    }
    void schedule(){
        new AlertDialog.Builder(this).setTitle("定时朗读")
            .setItems(new String[]{"直接朗读","朗读并请学生反馈"},(dialog,index)->schedule(index==1)).show();
    }
    void schedule(boolean feedback){
        final String s;try{s=validText();}catch(Exception e){note(error(e));return;}
        Calendar time=Calendar.getInstance();time.add(Calendar.MINUTE,2);
        new DatePickerDialog(this,(d,y,m,day)->{time.set(y,m,day);new TimePickerDialog(this,(t,h,min)->{
            time.set(Calendar.HOUR_OF_DAY,h);time.set(Calendar.MINUTE,min);time.set(Calendar.SECOND,0);
            long due=time.getTimeInMillis()/1000;
            work("正在保存定时朗读…",()->{String[] h1=planHead(api.plan(room,"list4"));if(due<=Long.parseLong(h1[4]))throw new IOException("请选择晚于白板当前时间的时刻");
                String id=UUID.randomUUID().toString().replace("-","").substring(0,16);
                return api.room(room,"addtask",BoardApi.bytes(h1[1]+"|"+id+"|"+due+"|"+(feedback?"30|readfeedback":"10|read")+"\n"+s),null);
            },ok->note("白板已保存定时朗读 · "+DateFormat.getDateTimeInstance().format(time.getTime())));
        },time.get(Calendar.HOUR_OF_DAY),time.get(Calendar.MINUTE),true).show();},time.get(Calendar.YEAR),time.get(Calendar.MONTH),time.get(Calendar.DAY_OF_MONTH)).show();
    }
    final ArrayList<byte[]> gallery=new ArrayList<>();
    final BitSet visiblePhotos=new BitSet();
    void galleryControls(LinearLayout box){
        button(box,"把当前图片加入展示组",false,()->{
            if(!movable())return;
            if(photo==null||gallery.size()==9){note("请先选图，每组最多 9 张");return;}
            visiblePhotos.set(gallery.size());gallery.add(photo);roomScreen();
        });
        for(int i=0;i<gallery.size();i++){
            final int index=i;
            CheckBox check=new CheckBox(this);check.setText("图片 "+(i+1));check.setChecked(visiblePhotos.get(i));box.addView(check);
            BitmapFactory.Options opt=new BitmapFactory.Options();opt.inSampleSize=8;
            Bitmap thumb=BitmapFactory.decodeByteArray(gallery.get(i),0,gallery.get(i).length,opt);
            if(thumb!=null){android.graphics.drawable.BitmapDrawable d=new android.graphics.drawable.BitmapDrawable(getResources(),thumb);
                d.setBounds(0,0,dp(52),dp(40));check.setCompoundDrawables(null,null,d,null);}
            check.setOnCheckedChangeListener((v,on)->visiblePhotos.set(index,on));
        }
        if(gallery.isEmpty())return;
        button(box,"逐张发送，白板可点编号选图",false,()->{
            ArrayList<byte[]> items=new ArrayList<>();for(int i=0;i<gallery.size();i++)if(visiblePhotos.get(i))items.add(gallery.get(i));
            if(items.isEmpty()){note("请先勾选图片");return;}final String id=room;final BoardApi client=api;
            work("正在逐张发送…",()->{for(byte[] img:items)client.send(id,"photo",img);return "图片已发送";},this::note);
        });
        button(box,"拼图展示",true,()->{
            if(!movable())return;
            ArrayList<byte[]> items=new ArrayList<>();
            for(int i=0;i<gallery.size();i++)if(visiblePhotos.get(i))items.add(gallery.get(i));
            if(items.isEmpty()){send("hide",new byte[0]);return;}
            work("正在准备图片…",()->{
                int cols=(int)Math.ceil(Math.sqrt(items.size())),rows=(items.size()+cols-1)/cols;
                float w=1920f/cols,h=1080f/rows;
                Bitmap result=Bitmap.createBitmap(1920,1080,Bitmap.Config.ARGB_8888);
                try{
                    Canvas canvas=new Canvas(result);canvas.drawColor(Color.BLACK);
                    Paint paint=new Paint(Paint.FILTER_BITMAP_FLAG);
                    for(int i=0;i<items.size();i++){
                        byte[] bytes=items.get(i);Bitmap img=BitmapFactory.decodeByteArray(bytes,0,bytes.length);
                        if(img==null)throw new IOException("图片解码失败");
                        try{
                            float f=Math.min((w-8)/img.getWidth(),(h-8)/img.getHeight());
                            float dw=img.getWidth()*f,dh=img.getHeight()*f,x=(i%cols)*w+(w-dw)/2,y=(i/cols)*h+(h-dh)/2;
                            canvas.drawBitmap(img,null,new RectF(x,y,x+dw,y+dh),paint);
                        }finally{img.recycle();}
                    }
                    return BoardMedia.jpeg(result);
                }finally{result.recycle();}
            },bytes->send("photo",bytes));
        });
        button(box,"清空本机图片组",false,()->{gallery.clear();visiblePhotos.clear();roomScreen();});
    }
    void shelf(LinearLayout box,boolean voice){
        String kind=voice?"语音":"文字";
        File dir=new File(getFilesDir(),"shelf-"+UUID.nameUUIDFromBytes(BoardApi.bytes(stagedOrigin+"|"+stagedUser))+"/"+kind);
        button(box,"保存常用"+kind,false,()->{
            if(!movable())return;
            final byte[] bytes;
            try{bytes=voice?clip:BoardApi.bytes(validText());if(bytes==null)throw new IOException("请先准备语音");}
            catch(Exception ex){note(error(ex));return;}
            EditText name=new EditText(this);name.setSingleLine();
            new AlertDialog.Builder(this).setTitle("素材名称").setView(name).setNegativeButton("取消",null).setPositiveButton("保存",(dlg,id)->{
                String n=name.getText().toString().trim();
                if(n.isEmpty()||n.length()>40||n.contains("/")||n.startsWith(".")){note("名称无效，最长 40 字");return;}
                work("正在保存…",()->{
                    if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("无法创建素材库");
                    File dest=new File(dir,n);if(dest.exists())throw new IOException("名称已存在");
                    File tmp=File.createTempFile(".saving",null,dir);
                    try{try(FileOutputStream out=new FileOutputStream(tmp)){out.write(bytes);}if(!tmp.renameTo(dest))throw new IOException("保存失败");}finally{tmp.delete();}
                    return n;
                },saved->note("已保存："+saved));
            }).show();
        });
        button(box,"载入常用"+kind,false,()->{
            if(!movable())return;String[] list=dir.list((d,n)->!n.startsWith("."));
            if(list==null||list.length==0){note("尚未保存"+kind);return;}Arrays.sort(list);
            new AlertDialog.Builder(this).setTitle("选择"+kind).setItems(list,(dialog,i)->work("正在载入…",()->{
                File file=new File(dir,list[i]);if(file.length()>6000000)throw new IOException("素材过大");
                byte[] bytes=new byte[(int)file.length()];try(DataInputStream in=new DataInputStream(new FileInputStream(file))){in.readFully(bytes);}return bytes;
            },bytes->{if(voice){stopPlayer();clip=bytes;}else editor.setText(new String(bytes,java.nio.charset.StandardCharsets.UTF_8));note("已载入："+list[i]);})).show();
        });
    }
    Intent cameraShot()throws ActivityNotFoundException{
        File f=new File(getCacheDir(),"classboard-capture.jpg");if(f.exists()&&!f.delete())throw new ActivityNotFoundException("无法准备拍照");
        Uri uri=Uri.parse("content://"+getPackageName()+".capture/photo");
        Intent intent=new Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT,uri);
        intent.setClipData(ClipData.newRawUri("photo",uri));intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION|Intent.FLAG_GRANT_READ_URI_PERMISSION);return intent;
    }
    void photoPanel(){
        LinearLayout box=card("发送图片");
        if(photo!=null){ImageView image=new ImageView(this);BitmapFactory.Options opt=new BitmapFactory.Options();opt.inSampleSize=2;image.setImageBitmap(BitmapFactory.decodeByteArray(photo,0,photo.length,opt));image.setScaleType(ImageView.ScaleType.FIT_CENTER);box.addView(image,-1,dp(180));}
        LinearLayout sources=row(box);button(sources,"相册或文件",false,()->pick("image/*",1));button(sources,"拍照",false,()->{if(!movable())return;try{startActivityForResult(cameraShot(),2);}catch(ActivityNotFoundException e){note("此设备没有可用相机");}});
        button(box,"发送到白板",true,()->{if(photo==null)note("请先选择图片");else send("photo",photo);});
        galleryControls(card("多图展示"));
        LinearLayout screen=card("画面控制");LinearLayout zoom=row(screen);button(zoom,"放大",false,()->send("scene",BoardApi.bytes("+")));button(zoom,"缩小",false,()->send("scene",BoardApi.bytes("-")));
        button(zoom,"适应",false,()->send("scene",BoardApi.bytes("=")));button(screen,"结束展示",false,()->send("hide",new byte[0]));
    }
    void pick(String type,int code){if(!movable())return;Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(type);
        try{startActivityForResult(intent,code);}catch(ActivityNotFoundException e){note("没有可用的文件选择器");}}
    void audioPanel(){
        LinearLayout box=card("课堂语音");if(clip!=null)text(box,String.format(Locale.CHINA,"已准备 %.1f 秒语音",(clip.length-44)/48000.0),15,MUTED);
        boolean on=recording.get();
        Button recBtn=styledButton(box,on?"■ 结束录音":"● 开始录音",on?RED:BLUE_SOFT,on?Color.WHITE:BLUE,()->{
            if(recording.get()){recording.set(false);note("正在生成录音…");return;}
            beginRecord();});
        if(on)recBanner(box,recBtn);
        button(box,"选择本地音频",false,()->pick("audio/*",3));button(box,"手机试听 / 停止",false,this::preview);
        button(box,"保存为 WAV 文件",false,()->{if(!movable()||clip==null){note("请先录音或选择音频");return;}
            try{startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("audio/wav").putExtra(Intent.EXTRA_TITLE,"课堂语音-"+System.currentTimeMillis()+".wav"),4);}catch(ActivityNotFoundException e){note("没有可用的文件保存器");}});
        button(box,"发送语音",true,()->{if(clip==null)note("请先录音或选择音频");else send("audio",clip);});
        button(box,"保留图片并播放语音",false,()->{if(clip==null)note("请先录音或选择音频");else send("scene",BoardApi.join("V0",clip));});
        button(box,"只停止语音",false,()->send("scene",BoardApi.bytes("S")));
        shelf(card("常用语音"),true);
    }
    void beginRecord(){
        if(!movable())return;
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},12);return;}
        stopPlayer();recording.set(true);recStart=android.os.SystemClock.elapsedRealtime();
        work("正在录音，点“结束录音”后可试听或发送。",()->{try{return BoardMedia.record(recording);}finally{recording.set(false);}},data->{clip=data;roomScreen();note("录音已准备，可先试听");});
        roomScreen();
    }
    long recStart;
    // 录音中横幅：闪烁红点 + 计时 + 实时音量条；录音结束后自动收起并恢复按钮
    void recBanner(LinearLayout box,Button btn){
        LinearLayout bar=new LinearLayout(this);bar.setOrientation(LinearLayout.HORIZONTAL);bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(rounded(RED_SOFT,12));bar.setPadding(dp(12),dp(10),dp(12),dp(10));
        TextView dot=new TextView(this);dot.setText("●");dot.setTextColor(RED);dot.setTextSize(16);
        TextView label=new TextView(this);label.setTextColor(RED);label.setTextSize(15);label.setTypeface(Typeface.DEFAULT,Typeface.BOLD);label.setPadding(dp(8),0,dp(8),0);label.setText("正在录音 00:00 / 02:00");
        final int[] hist=new int[12];
        View meter=new View(this){final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c){p.setColor(RED);float w=getWidth()/(float)hist.length,h=getHeight();
                for(int i=0;i<hist.length;i++){float bh=Math.max(dp(3),h*hist[i]/100f),x=i*w+w*0.2f;c.drawRoundRect(new RectF(x,(h-bh)/2,x+w*0.6f,(h+bh)/2),dp(2),dp(2),p);}}};
        bar.addView(dot);bar.addView(label);bar.addView(meter,new LinearLayout.LayoutParams(0,dp(24),1));
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.topMargin=dp(8);
        box.addView(bar,box.indexOfChild(btn),lp);
        handler.post(new Runnable(){int n;public void run(){
            if(n++>2&&!bar.isAttachedToWindow())return;
            if(!recording.get()){bar.setVisibility(View.GONE);btn.setText("● 开始录音");paintButton(btn,BLUE_SOFT,BLUE);return;}
            long sec=Math.max(0,(android.os.SystemClock.elapsedRealtime()-recStart)/1000);
            String t=String.format(Locale.US,"%02d:%02d",sec/60,sec%60);
            label.setText("正在录音 "+t+" / 02:00");btn.setText("■ 结束录音 "+t);
            dot.setAlpha(n%6<3?1f:0.25f);
            System.arraycopy(hist,1,hist,0,hist.length-1);hist[hist.length-1]=Math.max(4,BoardMedia.recordPeak);meter.invalidate();
            handler.postDelayed(this,150);}});
    }
    @Override public void onRequestPermissionsResult(int req,String[] permissions,int[] result){super.onRequestPermissionsResult(req,permissions,result);if(req==12){if(result.length>0&&result[0]==PackageManager.PERMISSION_GRANTED)beginRecord();else note("录音需要麦克风权限");}}
    void stopPlayer(){if(player!=null){player.release();player=null;}}
    void preview(){if(!movable())return;if(player!=null){stopPlayer();note("试听已停止");return;}if(clip==null){note("请先录音或选择音频");return;}
        try{File f=new File(getCacheDir(),"preview.wav");try(FileOutputStream out=new FileOutputStream(f)){out.write(clip);}
            player=new MediaPlayer();player.setDataSource(f.getAbsolutePath());player.setOnCompletionListener(p->{stopPlayer();note("试听结束");});player.setOnErrorListener((p,w,x)->{stopPlayer();note("试听失败");return true;});player.prepare();player.start();note("正在手机上试听");
        }catch(Exception e){stopPlayer();note(error(e));}}
    @Override protected void onActivityResult(int req,int result,Intent data){
        super.onActivityResult(req,result,data);
        if(req==SAVE_INBOX_IMAGE){
            byte[] bytes=inboxImageDraft;inboxImageDraft=null;
            if(result==RESULT_OK&&data!=null&&data.getData()!=null&&bytes!=null){
                Uri destination=data.getData();
                work("正在保存原图…",()->{
                    try(OutputStream out=getContentResolver().openOutputStream(destination,"wt")){
                        if(out==null)throw new IOException("无法写入文件");
                        out.write(bytes);
                    }
                    return "原图已保存";
                },this::note);
            }
            return;
        }
        if(req==DICTATE_CLASS||req==DICTATE_TEXT){
            if(result==RESULT_OK&&data!=null&&api!=null){
                ArrayList<String> phrases=data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if(phrases!=null&&!phrases.isEmpty()){
                    if(req==DICTATE_CLASS)selectSpokenClass(phrases.get(0));
                    else if(shortcutEditor!=null)shortcutEditor.setText(phrases.get(0));
                }
            }else if(req==DICTATE_CLASS&&api!=null)switchClass();
            return;
        }
        if(req==2){
            Uri uri=Uri.parse("content://"+getPackageName()+".capture/photo");revokeUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            File f=new File(getCacheDir(),"classboard-capture.jpg");
            if(result==RESULT_OK&&!room.isEmpty())work("正在读取拍照原图…",()->{try{return BoardMedia.jpeg(this,uri);}finally{f.delete();}},v->{photo=v;roomScreen();});
            else f.delete();return;
        }if(result!=RESULT_OK||data==null||room.isEmpty())return;
        Uri uri=data.getData();
        if(req==1&&uri!=null)work("正在读取图片…",()->BoardMedia.jpeg(this,uri),v->{photo=v;roomScreen();note("图片已准备，可预览后发送");});
        if(req==3&&uri!=null)work("正在转换音频…",()->BoardMedia.decode(this,uri),v->{clip=v;roomScreen();note("音频已准备");});
        if(req==4&&uri!=null&&clip!=null)work("正在保存…",()->{try(OutputStream out=getContentResolver().openOutputStream(uri,"wt")){if(out==null)throw new IOException("无法写入文件");out.write(clip);}return "已保存 WAV 文件";},this::note);
    }
    static String[] planHead(String s)throws IOException{String[] h=s.split("\n",2)[0].split("\\|",-1);if(h.length!=11||!h[0].equals("B1"))throw new IOException("请更新白板接收端以使用此设置");return h;}
    void settings(){
        LinearLayout box=card("教室播放设置");button(box,"字号、字体、颜色、音量和语速",false,()->work("正在读取…",()->api.plan(room,"list4"),this::prefsDialog));
        button(box,"选择白板音色",false,()->work("正在读取可用音色…",()->api.plan(room,"voices"),this::voices));
        button(box,"最近播放记录",false,()->work("正在读取…",()->api.plan(room,"receipts"),this::receipts));
        button(box,"定时任务列表",false,()->work("正在读取…",()->api.plan(room,"list4"),this::tasks));
        LinearLayout classroom=card("课堂控制");
        button(classroom,"看白板画面（横屏）",true,()->openCall(true));
        styledButton(classroom,"教室实时通话",GREEN_SOFT,0xff1a7f37,()->openCall(false));
        styledButton(classroom,"结束展示并停止播放",RED_SOFT,RED,()->send("hide",new byte[0]));
    }
    void voices(String raw){
        String[] rows=raw.trim().split("\n"),head=rows[0].split("\\|");
        if(head.length!=3||!head[1].equals("voices")||rows.length<2){note("此白板未提供音色列表");return;}
        String[] keys=new String[rows.length-1],labels=new String[keys.length];int current=-1;
        for(int i=0;i<keys.length;i++){String[] f=rows[i+1].split("\\|",2);if(f.length!=2){note("音色列表无效");return;}keys[i]=f[0];labels[i]=f[1];if(keys[i].equals(head[2]))current=i;}
        note("");new AlertDialog.Builder(this).setTitle("本教室中文音色").setSingleChoiceItems(labels,current,(d,i)->{d.dismiss();work("正在保存音色…",()->api.plan(room,"voice|"+keys[i]),s->note("已保存音色 · "+labels[i]));}).setNegativeButton("取消",null).show();
    }
    void prefsDialog(String raw){try{
        String[] h=planHead(raw);LinearLayout box=new LinearLayout(this);box.setOrientation(1);box.setPadding(dp(20),0,dp(20),0);ScrollView wrap=new ScrollView(this);wrap.addView(box);
        EditText size=input(box,"字号（0 自动，或 24–192）",h[2],2);EditText vol=input(box,"音量（0–100）",h[3],2);
        Spinner face=select(box,"字体",new String[]{"微软雅黑","宋体","楷体","黑体","Arial"},Integer.parseInt(h[7]));
        EditText color=input(box,"文字颜色（六位十六进制）",String.format(Locale.US,"%06X",Integer.parseInt(h[8])),1);
        EditText repeat=input(box,"默认朗读次数（1–10）",h[9],2);
        Spinner speed=select(box,"语速",new String[]{"很慢","较慢","标准","较快","很快"},Integer.parseInt(h[10]));
        note("");new AlertDialog.Builder(this).setTitle("播放设置").setView(wrap).setNegativeButton("取消",null).setPositiveButton("保存",(d,w)->{try{
            int font=Integer.parseInt(size.getText().toString()),v=Integer.parseInt(vol.getText().toString()),r=Integer.parseInt(repeat.getText().toString());
            String rgb=color.getText().toString().trim();if((font!=0&&(font<24||font>192))||v<0||v>100||r<1||r>10||!rgb.matches("[0-9a-fA-F]{6}"))throw new IllegalArgumentException();
            String cmd="prefs4|"+h[1]+"|"+font+"|"+v+"|"+face.getSelectedItemPosition()+"|"+Integer.parseInt(rgb,16)+"|"+r+"|"+speed.getSelectedItemPosition();
            work("正在保存…",()->api.plan(room,cmd),s->note("白板已保存播放设置"));
        }catch(IllegalArgumentException e){note("请核对字号、颜色、音量和次数的范围");}}).show();
    }catch(Exception e){note(error(e));}}
    void receipts(String raw){
        if(!raw.startsWith("H1|")){note("白板返回的记录无效");return;}
        String[] statuses={"","播放中","已完整播放","已中断","结束情况未知","播放失败"};StringBuilder out=new StringBuilder();String[] rows=raw.trim().split("\n");
        for(int i=1;i<rows.length;i++){String[] f=rows[i].split("\\|",7);if(f.length!=7)continue;
            try{int st=Integer.parseInt(f[3]);if(st<1||st>=statuses.length)continue;out.append(DateFormat.getDateTimeInstance().format(new Date(1000L*Long.parseLong(f[1])))).append(" · ").append(statuses[st]).append("\n").append(f[6]).append("\n\n");}catch(NumberFormatException ignored){}}
        note("");new AlertDialog.Builder(this).setTitle("最近播放记录").setMessage(out.length()==0?"暂无记录":out).setPositiveButton("完成",null).show();
    }
    void tasks(String raw){try{
        String[] h=planHead(raw),rows=raw.trim().split("\n");note("");if(rows.length<2){note("暂无待执行任务");return;}
        ArrayList<String> titles=new ArrayList<>(),keys=new ArrayList<>();for(int i=1;i<rows.length;i++){String[] f=rows[i].split("\\|",5);if(f.length!=5)continue;keys.add(f[0]);titles.add(DateFormat.getDateTimeInstance().format(new Date(Long.parseLong(f[1])*1000L))+" · "+f[4]);}
        new AlertDialog.Builder(this).setTitle("定时任务").setItems(titles.toArray(new String[0]),(d,i)->new AlertDialog.Builder(this).setTitle("取消这项定时任务？").setMessage(titles.get(i)).setNegativeButton("保留",null).setPositiveButton("取消任务",(a,b)->work("正在取消…",()->api.plan(room,"drop|"+h[1]+"|"+keys.get(i)),v->note("任务已取消"))).show()).setNegativeButton("关闭",null).show();
    }catch(Exception e){note(error(e));}}
    @Override public void onBackPressed(){if(!movable())return;if(!room.isEmpty()){saveComposer();roomsScreen();return;}super.onBackPressed();}
}
