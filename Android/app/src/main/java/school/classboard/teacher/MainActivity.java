// 课堂白板教师端主界面：对齐 iOS 端全部功能（不含 iOS 推送）并接入安卓原生消息推送。
// 支持多来源连接（学校 HTTPS / 局域网 HTTP / 扫码）、文字通知与多班群发、高清差分预览与远程操控、
// 双路音频监听、实时讲话、图片拼图/旋转/白板调整、录音/试听/配图讲解、大文件分块投递、
// 播放设置、定时任务队列、详细播放记录、倒计时/免打扰/诊断、分享接收与桌面快捷方式。
package school.classboard.teacher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.speech.RecognizerIntent;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.NumberPicker;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends AppearanceActivity implements LiveSpeechSession.Listener {
    private static final String SHORTCUT_PREFIX = "school.classboard.teacher.shortcut.";
    private static final int REQ_PICK_PHOTO = 1;
    private static final int REQ_CAMERA = 2;
    private static final int REQ_PICK_AUDIO = 3;
    private static final int REQ_SAVE_WAV = 4;
    private static final int REQ_PICK_FILE = 5;
    private static final int REQ_PICK_GALLERY_MEDIA = 6;
    private static final int REQ_ADD_COLLAGE = 7;
    private static final int REQ_QR = 20;
    private static final int REQ_SETTINGS = 21;
    private static final int REQ_DICTATE_CLASS = 51;
    private static final int REQ_DICTATE_SHORTCUT = 52;
    private static final int REQ_DICTATE_DRAFT = 53;
    private static final int REQ_DICTATE_QUICK_REPLY = 54;
    private static final int PERM_REC_AUDIO = 12;
    private static final int PERM_LIVE_SPEECH = 13;
    private static final int PERM_NOTIFICATIONS = 14;
    private static final int PERM_DICTATE = 15;
    private int pendingDictateRequest;
    private String pendingDictatePrompt = "";

    interface Job<T> { T run() throws Exception; }
    interface Done<T> { void show(T result); }

    private static final class RecordedClip {
        final String label;
        final byte[] wav;
        RecordedClip(String label, byte[] wav) { this.label = label; this.wav = wav; }
    }

    private static final class ScheduledTaskItem {
        final String id, kind, preview;
        final long dueSec;
        final int holdSec;
        ScheduledTaskItem(String id, long dueSec, int holdSec, String kind, String preview) {
            this.id = id; this.dueSec = dueSec; this.holdSec = holdSec; this.kind = kind; this.preview = preview;
        }
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ExecutorService presenceExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService inboxExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService previewExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService fileExecutor = Executors.newSingleThreadExecutor();
    private final ThreadPoolExecutor remoteInputExec = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4));
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean recording = new AtomicBoolean();
    private final BoardAudioMonitor boardAudio = new BoardAudioMonitor();

    private SharedPreferences pref;
    private BoardSession.RoomStore store;
    private volatile BoardSession.Connection activeRoom;
    private boolean showingConnectScreen;
    private int activeTab = 0;      // 0=文字 1=白板画面 2=媒体 3=课堂
    private int mediaSubTab = 0;    // 0=图片 1=语音 2=文件
    private int classSubTab = 0;    // 0=播放设置 1=任务队列 2=课堂工具
    private boolean busy, checkingPresence, checkingInbox;
    private volatile boolean active;
    private String pendingShortcut;

    // 连接页输入缓存
    private String stagedOrigin = "", stagedUser = "", stagedLanAddr = "", stagedLanPin = "", stagedLanName = "";
    private EditText connectHostField, connectLanAddrField, connectLanPinField;

    // 文字页状态
    private String draft = "";
    private int holdIndex = 0, readCount = 0;
    private boolean readChecked = true, askChecked = false;
    private String firstChoice = "已收到", secondChoice = "需要讲解";
    private String latestStatusText = "", latestFeedback = "", dismissedFeedback = "";
    private boolean inlinePreviewExpanded = false;

    // 媒体页状态（图片 / 语音 / 文件）
    private byte[] photo, clip;
    private final ArrayList<byte[]> collage = new ArrayList<>();
    private final ArrayList<RecordedClip> recentClips = new ArrayList<>();
    private MediaPlayer player;
    private long recStart;
    private File stagedFile;
    private String stagedFileName = "";
    private long stagedFileSize = 0L;
    private volatile boolean fileUploading, fileCancelRequested, activeFileLocal;
    private volatile String activeFileId;
    private String fileStatusText = "";
    private int fileProgressPct = 0;
    private TextView fileStatusView;
    private ProgressBar fileProgressBar;
    private Button fileSendBtn, fileCancelBtn;

    // 内嵌白板预览与远程操控状态
    private boolean boardPreviewPlaying = true, boardPreviewReady;
    private volatile boolean boardOriginalQuality, boardSupportsOriginal, boardRemoteCtrl;
    private int boardClickMode = 76;
    private float boardZoom = 1f, boardPanX = 0f, boardPanY = 0f, boardBrowseX, boardBrowseY;
    private float boardMultiPrevX, boardMultiPrevY;
    private boolean boardMultiTouch;
    private int[] boardDownPt;
    private int[] boardLastRemotePt;
    private RectF boardVisibleViewport = new RectF(0f, 0f, 1f, 1f);
    private float boardDownX, boardDownY;
    private boolean boardDragMoved;
    private final Object previewWake = new Object();
    private volatile int remoteInputGen;
    private volatile int previewSessionToken;
    private ImageView activePreviewImage;
    private TextView activePreviewMeta;
    private Button boardQualityBtn;
    private Button boardPauseBtn;
    private Button boardCtrlBtn;
    private HorizontalScrollView boardRemoteDeckScroll;
    private final Button[] boardModeBtns = new Button[3];
    private Button liveSpeechBtnRef;
    private TextView liveSpeechNoteRef;

    // 课堂页状态（播放设置 / 任务队列 / 历史与工具）
    private int planVersion = 0;
    private int prefSize = 0, prefVol = 80, prefFace = 0, prefRgb = 0xFFFFFF, prefRepeats = 1, prefSpeed = 2;
    private boolean planLoaded = false;
    private String[] voiceKeys = new String[0], voiceLabels = new String[0];
    private String currentVoiceKey = "";
    private final ArrayList<ScheduledTaskItem> scheduledTasks = new ArrayList<>();
    private final ArrayList<BoardApi.PlaybackEntry> playbackHistory = new ArrayList<>();
    private boolean hasOlderHistory = false, historyExpanded = false;
    private String historyWarning = "";
    private int timerHours = 0;
    private int timerMinutes = 3;
    private int timerSeconds = 0;
    private boolean timerBell = true;
    private boolean timerExpanded = false;
    private int pendingPageSlideDir = 0;
    private boolean animateNextRender = false;
    private int quietStartMin = 22 * 60, quietEndMin = 7 * 60;
    private String taskDraftText = "";
    private int taskKindIdx = 0, taskHoldSec = 0, taskCycle = 0;
    private long taskDueMillis = 0L, taskEndMillis = 0L;
    private final boolean[] taskWeekdays = new boolean[]{false, true, true, true, true, true, false}; // 0=日..6=六
    private String taskSkipDates = "";

    // 页面核心控件引用
    private LinearLayout root, page, bottomActionBar;
    private View bottomActionBarSep;
    private ScrollView scroll;
    private TextView notice, headerStatusView, feedbackTextView;
    private LinearLayout feedbackCardBox;
    private EditText editor, firstControl, secondControl, shortcutEditor, quickReplyEditor;
    private Spinner holdControl;
    private CheckBox speakControl, askControl;
    private AlertDialog activeInboxDialog;

    // 定时轮询：刷新教室在线状态、学生反馈以及前台白板消息弹窗
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!active) return;
            refreshState();
            pollInboxForeground();
            handler.removeCallbacks(this);
            handler.postDelayed(this, 5000);
        }
    };

    private int dp(int n) { return BoardAppearance.dp(this, n); }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        pref = BoardSession.prefs(this);
        InboxPushManager.ensureChannels(this);
        stagedOrigin = pref.getString("origin", "");
        stagedUser = pref.getString("user", "");
        timerHours = Math.max(0, Math.min(24, pref.getInt("timer_hours", 0)));
        int savedMin = pref.getInt("timer_minutes", 3);
        if (timerHours == 0 && savedMin == 60) { timerHours = 1; savedMin = 0; }
        timerMinutes = timerHours >= 24 ? 0 : Math.max(0, Math.min(59, savedMin));
        timerSeconds = timerHours >= 24 ? 0 : Math.max(0, Math.min(59, pref.getInt("timer_seconds", 0)));
        timerBell = pref.getBoolean("timer_bell", true);
        if (saved != null) {
            pendingShortcut = saved.getString("pendingShortcut");
            activeTab = saved.getInt("activeTab", 0);
            mediaSubTab = saved.getInt("mediaSubTab", 0);
            classSubTab = saved.getInt("classSubTab", 0);
            timerExpanded = saved.getBoolean("timerExpanded", false);
            draft = saved.getString("draft", "");
            holdIndex = saved.getInt("holdIndex", 0);
            readCount = saved.getInt("readCount", 0);
            readChecked = saved.getBoolean("readChecked", true);
            askChecked = saved.getBoolean("askChecked", false);
            firstChoice = saved.getString("firstChoice", firstChoice);
            secondChoice = saved.getString("secondChoice", secondChoice);
            showingConnectScreen = saved.getBoolean("showingConnect", false);
        } else {
            pendingShortcut = shortcutAction(getIntent());
        }
        reloadStore();
        handleIncomingShare(getIntent());
        if (activeRoom == null || showingConnectScreen) {
            renderConnectScreen();
        } else {
            renderClassroomShell();
        }
        requestNotificationPermissionIfNeeded();
        InboxPushManager.syncPushState(this);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        saveComposer();
        out.putString("pendingShortcut", pendingShortcut);
        out.putInt("activeTab", activeTab);
        out.putInt("mediaSubTab", mediaSubTab);
        out.putInt("classSubTab", classSubTab);
        out.putBoolean("timerExpanded", timerExpanded);
        out.putString("draft", draft);
        out.putInt("holdIndex", holdIndex);
        out.putInt("readCount", readCount);
        out.putBoolean("readChecked", readChecked);
        out.putBoolean("askChecked", askChecked);
        out.putString("firstChoice", firstChoice);
        out.putString("secondChoice", secondChoice);
        out.putBoolean("showingConnect", showingConnectScreen);
    }

    @Override protected void onResume() {
        super.onResume();
        active = true;
        InboxPushManager.appInForeground = true;
        // 在前台恢复时确保实时推送前台服务与后台唤醒已就绪，避免退后台后再启动 FGS 触发 Android 12+ 限制。
        InboxPushManager.syncPushState(this);
        LiveSpeechSession.get().addListener(this);
        updateLiveSpeechUi(LiveSpeechSession.get().isActive(), LiveSpeechSession.get().getNote());
        handler.removeCallbacks(poll);
        handler.post(poll);
        if (activeRoom == null && pendingShortcut != null) {
            note(tr("登录或添加教室后继续快捷操作。"), ui.noticeProgress);
        }
        runShortcut();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && active) {
            pollInboxForeground();
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (handleIncomingShare(intent)) {
            if (activeRoom != null) {
                showingConnectScreen = false;
                renderClassroomShell();
            }
            return;
        }
        String action = shortcutAction(intent);
        if (action != null) {
            pendingShortcut = action;
            if (activeRoom == null) note(tr("登录或添加教室后继续快捷操作。"), ui.noticeProgress);
            runShortcut();
        }
    }

    @Override protected void onPause() {
        active = false;
        InboxPushManager.appInForeground = false;
        LiveSpeechSession.get().removeListener(this);
        handler.removeCallbacks(poll);
        previewSessionToken++;
        boardAudio.stop(true);
        super.onPause();
    }

    @Override protected void onStop() {
        recording.set(false);
        stopPlayer();
        boardAudio.stop(true);
        // 退到后台时仅刷新低功耗唤醒与定时任务兜底，避免在后台态调用 startForegroundService。
        InboxPushManager.ensureBackgroundSchedule(this);
        super.onStop();
    }

    @Override protected void onDestroy() {
        recording.set(false);
        stopPlayer();
        boardAudio.stop(true);
        previewSessionToken++;
        remoteInputExec.shutdownNow();
        inboxExecutor.shutdownNow();
        presenceExecutor.shutdownNow();
        previewExecutor.shutdownNow();
        fileExecutor.shutdownNow();
        executor.shutdownNow();
        super.onDestroy();
    }

    @Override public void onSpeechStateChanged(boolean speechActive, String speechNote) {
        runOnUiThread(() -> {
            if (isDestroyed() || isFinishing()) return;
            updateLiveSpeechUi(speechActive, speechNote);
        });
    }

    private void updateLiveSpeechUi(boolean speechActive, String speechNote) {
        if (liveSpeechBtnRef != null) {
            liveSpeechBtnRef.setText(tr(speechActive ? "结束讲话" : "开始实时讲话"));
            liveSpeechBtnRef.setTextColor(speechActive ? Color.WHITE : ui.accent);
            liveSpeechBtnRef.setBackground(ui.buttonSkin(this, speechActive ? ui.stopRed : ui.accentSoft, 14,
                    speechActive ? ui.stopRedPressed : ui.line));
        }
        if (liveSpeechNoteRef != null) {
            boolean show = speechNote != null && !speechNote.isEmpty();
            liveSpeechNoteRef.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) liveSpeechNoteRef.setText(speechNote);
        }
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 && !InboxPushManager.hasNotificationPermission(this)
                && BoardSession.isPushEnabled(this) && !BoardSession.schoolRooms(this).isEmpty()
                && !pref.getBoolean("asked_notif_perm", false)) {
            pref.edit().putBoolean("asked_notif_perm", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, PERM_NOTIFICATIONS);
        }
    }

    private void reloadStore() {
        store = BoardSession.load(this);
        activeRoom = BoardSession.activeConnection(this);
        if (activeRoom != null) {
            BoardSession.setActiveConnection(this, activeRoom);
        }
    }

    private boolean movable() {
        if (recording.get() || busy) {
            toast(tr(recording.get() ? "请先结束录音" : "请等当前操作完成"));
            return false;
        }
        return true;
    }

    private <T> void work(String progress, Job<T> job, Done<T> done) {
        if (busy) {
            if (progress != null) toast(tr("请等当前操作完成"));
            return;
        }
        busy = true;
        if (progress != null) note(progress, ui.noticeProgress);
        executor.execute(() -> {
            try {
                final T result = job.run();
                runOnUiThread(() -> {
                    busy = false;
                    if (isDestroyed() || isFinishing()) return;
                    done.show(result);
                    runShortcut();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    busy = false;
                    if (isDestroyed() || isFinishing()) return;
                    if (progress != null) note(error(e), ui.noticeError);
                    if (pendingShortcut != null) {
                        pendingShortcut = null;
                        toast(tr("快捷操作未完成，请重试。"));
                    }
                });
            }
        });
    }

    private String error(Exception e) {
        if (e instanceof javax.net.ssl.SSLException) return tr("证书验证失败，请核对学校服务器地址和手机时间。");
        if (e instanceof java.net.SocketTimeoutException) return tr("请求超时，请先核对教室状态再重试。");
        return (e.getMessage() == null || e.getMessage().isEmpty()) ? tr("操作失败，请检查网络和白板。") : e.getMessage();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void note(String s) {
        note(s, ui.noticeProgress);
    }

    private void note(String s, int color) {
        if (notice == null) return;
        boolean empty = (s == null || s.isEmpty());
        int targetVis = empty ? View.GONE : View.VISIBLE;
        if (notice.getVisibility() != targetVis) BoardAppearance.beginLayoutTransition(root);
        notice.setText(empty ? "" : s);
        notice.setTextColor(color);
        notice.setBackground(ui.rounded(this, BoardAppearance.withAlpha(color, ui.dark ? 0x2a : 0x18), 12));
        notice.setVisibility(targetVis);
    }

    private String appVer() {
        try {
            return "v" + getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "v3.6.15";
        }
    }

    private String message() {
        return editor != null ? editor.getText().toString() : draft;
    }

    private void saveComposer() {
        if (editor != null) draft = editor.getText().toString();
        if (holdControl != null) holdIndex = holdControl.getSelectedItemPosition();
        if (speakControl != null) readChecked = speakControl.isChecked();
        if (askControl != null) askChecked = askControl.isChecked();
        if (firstControl != null) firstChoice = firstControl.getText().toString();
        if (secondControl != null) secondChoice = secondControl.getText().toString();
    }

    private String validText() throws IOException {
        String s = message().trim();
        if (s.isEmpty() || s.length() > 600 || s.split("\r\n|[\r\n]", -1).length > 16) {
            throw new IOException(tr("请填写 1 至 600 个字符，最多 16 行。"));
        }
        return s;
    }

    private String stateLabel(String s) {
        if (s == null) return tr("状态待确认");
        String v = s.split("\\|")[0];
        switch (v) {
            case "idle": return tr("● 白板在线 · 待机");
            case "offline": return tr("● 白板离线");
            case "read": return tr("● 白板在线 · 正在朗读");
            case "text": return tr("● 白板在线 · 展示文字");
            case "photo": return tr("● 白板在线 · 展示图片");
            case "audio": return tr("● 白板在线 · 播放音频");
            default: return tr("状态待确认");
        }
    }

    // ==================== 通用 UI 工厂（App Craft Pro 风格）====================

    private void initPageFrame(boolean withNavAndBottomBar) {
        editor = null;
        holdControl = null;
        speakControl = null;
        askControl = null;
        firstControl = null;
        secondControl = null;
        headerStatusView = null;
        feedbackTextView = null;
        feedbackCardBox = null;
        activePreviewImage = null;
        activePreviewMeta = null;
        boardQualityBtn = null;
        boardPauseBtn = null;
        boardCtrlBtn = null;
        boardRemoteDeckScroll = null;
        Arrays.fill(boardModeBtns, null);
        liveSpeechBtnRef = null;
        liveSpeechNoteRef = null;
        fileStatusView = null;
        fileProgressBar = null;
        fileSendBtn = null;
        fileCancelBtn = null;
        previewSessionToken++;

        getWindow().setStatusBarColor(ui.bg);
        getWindow().setNavigationBarColor(ui.surface);
        getWindow().getDecorView().setSystemUiVisibility(ui.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(ui.backdropDrawable());

        notice = new TextView(this);
        notice.setTextSize(13);
        ui.styleText(notice, false);
        notice.setPadding(dp(12), dp(8), dp(12), dp(8));
        notice.setMaxLines(3);
        notice.setEllipsize(TextUtils.TruncateAt.END);
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        notice.setOnClickListener(v -> {
            if (notice.getText().length() > 0) {
                new AlertDialog.Builder(this).setMessage(notice.getText()).setPositiveButton(tr("关闭"), null).show();
            }
        });
        notice.setVisibility(View.GONE);

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(10), dp(4), dp(10), dp(14));
        page.setFocusableInTouchMode(true);
        scroll.addView(page);

        bottomActionBar = withNavAndBottomBar ? new LinearLayout(this) : null;
        if (bottomActionBar != null) {
            bottomActionBar.setOrientation(LinearLayout.HORIZONTAL);
            bottomActionBar.setGravity(Gravity.CENTER_VERTICAL);
            bottomActionBar.setBackgroundColor(BoardAppearance.withAlpha(ui.surface, 0xf2));
            bottomActionBar.setPadding(dp(10), dp(5), dp(10), dp(5));
            bottomActionBar.setVisibility(View.GONE);
        }
        setContentView(root);
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        parent.addView(r, new LinearLayout.LayoutParams(-1, -2));
        return r;
    }

    private TextView text(LinearLayout parent, String s, int size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(size);
        ui.styleText(t, bold);
        t.setPadding(0, dp(3), 0, dp(3));
        parent.addView(t);
        return t;
    }

    private LinearLayout card(String title, boolean accented) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(ui.glassCard(this, 14, accented));
        ui.applyCardElevation(this, box, accented);
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        page.addView(box, lp);
        if (title != null && !title.isEmpty()) {
            TextView h = text(box, title, 14, ui.ink, true);
            h.setPadding(0, 0, 0, dp(4));
        }
        return box;
    }

    private EditText input(LinearLayout box, String label, String initial, int type) {
        if (label != null && !label.isEmpty()) text(box, label, 12, ui.muted, false);
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setInputType(type);
        e.setText(initial == null ? "" : initial);
        e.setTextSize(14);
        e.setTextColor(ui.ink);
        e.setHintTextColor(ui.subtle);
        ui.styleText(e, false);
        e.setBackground(ui.rounded(this, ui.field, 10));
        e.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(4);
        box.addView(e, lp);
        return e;
    }

    private Button styledButton(LinearLayout box, String label, int bg, int fg, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(13);
        b.setTextColor(fg);
        b.setAllCaps(false);
        ui.styleText(b, true);
        b.setMinHeight(dp(36));
        b.setMinimumHeight(dp(36));
        b.setStateListAnimator(null);
        b.setBackground(ui.buttonSkin(this, bg, 10, bg == ui.surface ? ui.line : 0));
        BoardAppearance.attachPressFeedback(b);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(5);
        if (box.getOrientation() == LinearLayout.HORIZONTAL) {
            lp.width = 0;
            lp.weight = 1;
            lp.setMargins(dp(3), dp(2), dp(3), 0);
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setPadding(dp(6), dp(5), dp(6), dp(5));
        } else {
            b.setPadding(dp(12), dp(7), dp(12), dp(7));
        }
        box.addView(b, lp);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private Button button(LinearLayout box, String label, boolean primary, Runnable action) {
        return styledButton(box, label, primary ? ui.accent : ui.accentSoft, primary ? Color.WHITE : ui.accent, action);
    }

    private Button stopButton(LinearLayout box, String label, Runnable action) {
        Button b = styledButton(box, label, ui.stopRed, Color.WHITE, action);
        ui.styleStopButton(this, b);
        return b;
    }

    private Button chipButton(LinearLayout box, String label, boolean selected, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(12);
        b.setTextColor(selected ? Color.WHITE : ui.ink);
        b.setAllCaps(false);
        ui.styleText(b, true);
        b.setStateListAnimator(null);
        b.setMinHeight(dp(29));
        b.setMinimumHeight(dp(29));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(10), dp(3), dp(10), dp(3));
        b.setBackground(ui.buttonSkin(this, selected ? ui.accent : ui.field, 14, selected ? 0 : ui.line));
        BoardAppearance.attachPressFeedback(b);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        box.addView(b, lp);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private Spinner select(LinearLayout box, String label, String[] list, int index) {
        if (label != null && !label.isEmpty()) text(box, label, 12, ui.muted, false);
        Spinner s = new Spinner(this);
        ArrayAdapter<String> a = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, list);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        s.setAdapter(a);
        if (index >= 0 && index < list.length) s.setSelection(index);
        s.setMinimumHeight(dp(36));
        s.setBackground(ui.rounded(this, ui.field, 10));
        s.setPadding(dp(8), dp(2), dp(8), dp(2));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(4);
        box.addView(s, lp);
        return s;
    }

    // ==================== 连接与登录页（学校 HTTPS + 局域网直连 + 扫码）====================

    private void renderConnectScreen() {
        showingConnectScreen = true;
        boardAudio.stop(true);
        initPageFrame(false);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(16), dp(12), dp(16), dp(10));
        if (activeRoom != null) {
            chipButton(top, tr("返回教室"), false, () -> {
                showingConnectScreen = false;
                animateNextRender = true;
                pendingPageSlideDir = -1;
                renderClassroomShell();
            });
        }
        TextView title = new TextView(this);
        title.setText(String.format(Locale.getDefault(), "%s · %s", tr("连接教室"), appVer()));
        title.setTextSize(20);
        title.setTextColor(ui.ink);
        ui.styleText(title, true);
        title.setPadding(dp(6), 0, dp(6), 0);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        chipButton(top, tr("扫码"), false, this::openQrScanner);
        chipButton(top, tr("设置"), false, this::openSettings);
        root.addView(top, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(-1, -2);
        nlp.setMargins(dp(14), 0, dp(14), dp(6));
        root.addView(notice, nlp);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout schoolCard = card(tr("登录学校服务器（HTTPS）"), true);
        connectHostField = input(schoolCard, tr("服务器或教室地址"), stagedOrigin, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        connectHostField.setHint("https://server:port");
        EditText userField = input(schoolCard, tr("教师账号"), stagedUser, InputType.TYPE_CLASS_TEXT);
        EditText pwField = input(schoolCard, tr("密码"), "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        LinearLayout schoolBtns = row(schoolCard);
        button(schoolBtns, tr("登录学校账号"), true, () -> {
            final String rawHost = connectHostField.getText().toString().trim();
            final String u = userField.getText().toString().trim();
            final String p = pwField.getText().toString();
            if (rawHost.isEmpty() || u.isEmpty() || p.isEmpty()) {
                note(tr("请输入服务器地址、教师账号和密码。"), ui.noticeError);
                return;
            }
            work(tr("正在登录并获取授权教室…"), () -> {
                String origin = BoardApi.origin(rawHost);
                String token = BoardApi.login(origin, u, p);
                BoardSession.RoomStore st = BoardSession.load(this);
                ArrayList<BoardSession.Connection> rooms = BoardApi.fetchRooms(origin, token, st.aliases);
                // 空列表也是有效登录，清除同校旧授权后进入账户管理。
                // 合并同学校账号的教室，同时保留已有局域网教室。
                ArrayList<BoardSession.Connection> kept = new ArrayList<>();
                for (BoardSession.Connection c : st.rooms) {
                    if (!c.isSchool() || !origin.equals(c.serverOrigin())) kept.add(c);
                }
                kept.addAll(rooms);
                st.rooms.clear();
                st.rooms.addAll(kept);
                for (BoardSession.Connection r : rooms) st.removed.remove(r.base);
                BoardSession.save(this, st);
                pref.edit().putString("origin", origin).putString("user", u).putString("session", token).apply();
                // 如果输入的是 /b/<room> 深链则优先切入该教室；否则优先恢复上次退出前选中的班级，默认选中第一个班级。
                if (rooms.isEmpty()) return null;
                BoardSession.Connection preferred = rooms.get(0);
                String targetId = extractDeepRoomId(rawHost);
                if (targetId != null) {
                    for (BoardSession.Connection r : rooms) {
                        if (targetId.equals(r.roomId())) { preferred = r; break; }
                    }
                } else {
                    String lastBase = pref.getString(BoardSession.KEY_ACTIVE_BASE, "");
                    if (!lastBase.isEmpty()) {
                        for (BoardSession.Connection r : rooms) {
                            if (lastBase.equals(r.base)) { preferred = r; break; }
                        }
                    }
                }
                BoardSession.setActiveConnection(this, preferred);
                return preferred;
            }, room -> {
                pwField.setText("");
                stagedOrigin = pref.getString("origin", "");
                stagedUser = u;
                if (room == null) {
                    store = BoardSession.load(this);
                    activeRoom = BoardSession.activeConnection(this);
                    InboxPushManager.syncPushState(this);
                    renderConnectScreen();
                    openSettings();
                    return;
                }
                reloadStore();
                showingConnectScreen = false;
                activeTab = 0;
                planLoaded = false;
                InboxPushManager.seedCursorsAsync(this);
                InboxPushManager.syncPushState(this);
                requestNotificationPermissionIfNeeded();
                renderClassroomShell();
                note(tr("已登录并切换到 ") + room.label(), ui.noticeSuccess);
            });
        });
        button(schoolBtns, tr("注册教师账号"), false, () -> {
            final String rawHost = connectHostField.getText().toString().trim();
            final String u = userField.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);
            final String p = pwField.getText().toString();
            if (rawHost.isEmpty() || u.isEmpty() || p.isEmpty()) {
                note(tr("请先输入服务器地址、教师账号和密码（至少 10 位）。"), ui.noticeError);
                return;
            }
            EditText confirmField = new EditText(this);
            confirmField.setSingleLine(true);
            confirmField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            confirmField.setHint(tr("请再次输入密码"));
            new AlertDialog.Builder(this)
                    .setTitle(tr("确认注册教师账号：") + u)
                    .setMessage(tr("账号限 1–31 位小写字母、数字或连字符，密码至少 10 位。\n注册后可在「教师管理台」中注册并管理你的教室。"))
                    .setView(confirmField)
                    .setPositiveButton(tr("确认注册"), (dlg, w) -> {
                        if (!p.equals(confirmField.getText().toString())) {
                            note(tr("两次输入的密码不一致。"), ui.noticeError);
                            return;
                        }
                        work(tr("正在注册教师账号…"), () -> {
                            String origin = BoardApi.origin(rawHost);
                            String token = BoardApi.register(origin, u, p);
                            pref.edit().putString("origin", origin).putString("user", u).putString("session", token).apply();
                            return origin;
                        }, origin -> {
                            pwField.setText("");
                            stagedOrigin = origin;
                            stagedUser = u;
                            userField.setText(u);
                            openSettings();
                        });
                    })
                    .setNegativeButton(tr("取消"), null)
                    .show();
        });
        button(schoolBtns, tr("教师管理台"), false, () -> openServerPages(connectHostField.getText().toString()));

        LinearLayout lanCard = card(tr("局域网直连白板（HTTP :18765）"), false);
        connectLanAddrField = input(lanCard, tr("白板局域网 IPv4 地址"), stagedLanAddr, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        connectLanAddrField.setHint("192.168.1.100 或 http://192.168.1.100:18765");
        connectLanPinField = input(lanCard, tr("8 位配对码"), stagedLanPin, InputType.TYPE_CLASS_NUMBER);
        connectLanPinField.setFilters(new InputFilter[]{new InputFilter.LengthFilter(8)});
        EditText lanNameField = input(lanCard, tr("教室备注名（可选）"), stagedLanName, InputType.TYPE_CLASS_TEXT);
        button(lanCard, tr("配对并添加白板"), false, () -> {
            final String addr = connectLanAddrField.getText().toString().trim();
            final String pin = connectLanPinField.getText().toString().trim();
            final String nick = lanNameField.getText().toString().trim();
            stagedLanAddr = addr;
            stagedLanPin = pin;
            stagedLanName = nick;
            work(tr("正在配对局域网白板…"), () -> {
                BoardSession.Connection parsed = BoardSession.Connection.parse(addr, pin);
                if (!parsed.isLan()) throw new IOException(tr("请输入局域网 IPv4 地址和 8 位配对码。"));
                String tok = BoardApi.pairLan(parsed);
                BoardSession.Connection paired = new BoardSession.Connection(parsed.base, parsed.pin, tok, nick.isEmpty() ? parsed.base : nick, "");
                BoardSession.RoomStore st = BoardSession.load(this);
                st.rooms.removeIf(c -> c.base.equals(paired.base));
                st.rooms.add(paired);
                st.removed.remove(paired.base);
                BoardSession.save(this, st);
                BoardSession.setActiveConnection(this, paired);
                return paired;
            }, room -> {
                reloadStore();
                showingConnectScreen = false;
                activeTab = 0;
                planLoaded = false;
                renderClassroomShell();
                note(tr("局域网白板已配对：") + room.label(), ui.noticeSuccess);
            });
        });

        if (!store.rooms.isEmpty()) {
            LinearLayout savedCard = card(tr("已保存的教室"), false);
            for (final BoardSession.Connection c : store.rooms) {
                LinearLayout r = row(savedCard);
                TextView tv = text(r, c.label() + (c.isLan() ? " · LAN" : ""), 14, ui.ink, false);
                tv.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
                chipButton(r, tr("进入"), activeRoom != null && activeRoom.base.equals(c.base), () -> {
                    BoardSession.setActiveConnection(this, c);
                    reloadStore();
                    showingConnectScreen = false;
                    planLoaded = false;
                    renderClassroomShell();
                });
            }
        }
    }

    private static String extractDeepRoomId(String raw) {
        if (raw == null) return null;
        int idx = raw.indexOf("/b/");
        if (idx < 0) return null;
        String id = raw.substring(idx + 3).replaceAll("/.*$", "").trim();
        return id.matches("[a-z0-9][a-z0-9-]{0,30}") ? id : null;
    }

    private void openQrScanner() {
        if (!movable()) return;
        try {
            startActivityForResult(new Intent(this, QrScannerActivity.class), REQ_QR);
        } catch (Exception e) {
            note(tr("无法打开扫码相机。"), ui.noticeError);
        }
    }

    private void openSettings() {
        if (!movable()) return;
        saveComposer();
        Intent i = new Intent(this, SettingsActivity.class).putExtra("draft", draft);
        startActivityForResult(i, REQ_SETTINGS);
    }

    private void openInbox(BoardSession.Connection target) {
        if (!movable()) return;
        saveComposer();
        Intent i = new Intent(this, InboxActivity.class);
        if (target != null) i.putExtra("roomBase", target.base);
        startActivity(i);
    }

    private void openCall(boolean previewOnly) {
        if (!movable() || activeRoom == null) return;
        stopPlayer();
        boardAudio.stop(true);
        Intent i = new Intent(this, CallActivity.class)
                .putExtra("roomBase", activeRoom.base)
                .putExtra("room", activeRoom.roomId() == null ? "" : activeRoom.roomId())
                .putExtra("label", activeRoom.label())
                .putExtra("previewOnly", previewOnly);
        startActivity(i);
    }

    // 控制端只提供教师管理台（/teacher）入口，不暴露服务器管理后台（/admin）。
    private void openServerPages(String address) {
        final String origin;
        try {
            origin = BoardApi.origin(address);
        } catch (Exception e) {
            note(error(e), ui.noticeError);
            return;
        }
        Intent link = new Intent(Intent.ACTION_VIEW, Uri.parse(origin + "/teacher"));
        try {
            startActivity(link);
        } catch (ActivityNotFoundException e) {
            note(tr("手机没有可打开网页的浏览器。"), ui.noticeError);
        }
    }

    // ==================== 主教室壳层（顶栏 + 教室头卡 + 四标签页 + 底栏）====================

    private void renderClassroomShell() {
        if (activeRoom == null) {
            renderConnectScreen();
            return;
        }
        showingConnectScreen = false;
        saveComposer();
        boardAudio.stop(true);
        initPageFrame(true);

        // 顶部工具栏：教室菜单 + 扫码 + 设置
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(10), dp(6), dp(10), dp(3));
        Button menuBtn = chipButton(topBar, activeRoom.label() + " ▾", true, this::showRoomMenu);
        menuBtn.setMaxWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.58f));
        menuBtn.setSingleLine(true);
        menuBtn.setEllipsize(TextUtils.TruncateAt.END);
        View spacer = new View(this);
        topBar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1));
        chipButton(topBar, tr("扫码"), false, this::openQrScanner);
        chipButton(topBar, tr("设置"), false, this::openSettings);
        root.addView(topBar, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(-1, -2);
        nlp.setMargins(dp(10), 0, dp(10), dp(2));
        root.addView(notice, nlp);

        // 紧凑教室状态条（在线状态 + 协议标记 + 一行快捷入口：看白板 / 白板消息 / 实时通话）
        LinearLayout hero = card("", true);
        hero.setPadding(dp(10), dp(6), dp(10), dp(6));
        ((LinearLayout.LayoutParams) hero.getLayoutParams()).topMargin = dp(2);
        LinearLayout heroTop = row(hero);
        headerStatusView = text(heroTop, latestStatusText.isEmpty() ? tr("正在查询白板状态…") : latestStatusText, 12, ui.muted, false);
        headerStatusView.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        headerStatusView.setSingleLine(true);
        headerStatusView.setEllipsize(TextUtils.TruncateAt.END);
        headerStatusView.setPadding(0, 0, dp(6), 0);
        TextView modeBadge = text(heroTop, activeRoom.isLan() ? "LAN" : "HTTPS", 10, ui.accent, true);
        modeBadge.setBackground(ui.rounded(this, ui.accentSoft, 8));
        modeBadge.setPadding(dp(6), dp(1), dp(6), dp(1));
        LinearLayout quickRow = row(hero);
        ((LinearLayout.LayoutParams) quickRow.getLayoutParams()).topMargin = dp(3);
        Button q1 = button(quickRow, tr("看白板"), false, () -> openCall(true));
        Button q2 = button(quickRow, tr("白板消息"), false, () -> openInbox(activeRoom));
        q1.setMinHeight(dp(30)); q1.setMinimumHeight(dp(30)); q1.setTextSize(12); q1.setPadding(dp(6), dp(3), dp(6), dp(3));
        q2.setMinHeight(dp(30)); q2.setMinimumHeight(dp(30)); q2.setTextSize(12); q2.setPadding(dp(6), dp(3), dp(6), dp(3));
        if (activeRoom.isSchool()) {
            Button q3 = styledButton(quickRow, tr("实时通话"), ui.greenSoft, ui.green, () -> openCall(false));
            q3.setMinHeight(dp(30)); q3.setMinimumHeight(dp(30)); q3.setTextSize(12); q3.setPadding(dp(6), dp(3), dp(6), dp(3));
        }

        // 按当前标签渲染主内容
        if (activeTab == 0) renderTextTab();
        else if (activeTab == 1) renderBoardTab();
        else if (activeTab == 2) renderMediaTab();
        else renderClassTab();

        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        // 固定底部操作栏：始终挂载到根布局并按按钮数显隐，确保原地切换子页时同步更新而不重复叠加。
        bottomActionBarSep = new View(this);
        bottomActionBarSep.setBackgroundColor(ui.line);
        root.addView(bottomActionBarSep, new LinearLayout.LayoutParams(-1, dp(1)));
        root.addView(bottomActionBar, new LinearLayout.LayoutParams(-1, -2));
        syncBottomActionBarVisibility();

        // 底部 4 标签栏（支持左右滑动切换标签）
        View navSep = new View(this);
        navSep.setBackgroundColor(ui.line);
        root.addView(navSep, new LinearLayout.LayoutParams(-1, dp(1)));
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(ui.surface);
        nav.setPadding(dp(6), dp(3), dp(6), dp(5));
        String[] tabNames = {tr("文字"), tr("白板画面"), tr("媒体"), tr("课堂")};
        for (int i = 0; i < tabNames.length; i++) {
            final int idx = i;
            boolean sel = (activeTab == idx);
            Button tb = styledButton(nav, tabNames[i], sel ? ui.accentSoft : Color.TRANSPARENT, sel ? ui.accent : ui.subtle, () -> {
                if (activeTab != idx && movable()) {
                    pendingPageSlideDir = idx > activeTab ? 1 : -1;
                    animateNextRender = true;
                    activeTab = idx;
                    renderClassroomShell();
                }
            });
            tb.setTextSize(12);
            tb.setMinHeight(dp(34));
            tb.setMinimumHeight(dp(34));
        }
        attachTabBarSwipe(nav);
        root.addView(nav, new LinearLayout.LayoutParams(-1, -2));
        if (animateNextRender) {
            int dir = pendingPageSlideDir;
            animateNextRender = false;
            pendingPageSlideDir = 0;
            BoardAppearance.animatePageSwap(scroll, dir);
        }
        refreshState();
    }

    private void syncBottomActionBarVisibility() {
        if (bottomActionBar == null) return;
        int vis = bottomActionBar.getChildCount() > 0 ? View.VISIBLE : View.GONE;
        bottomActionBar.setVisibility(vis);
        if (bottomActionBarSep != null) bottomActionBarSep.setVisibility(vis);
    }

    @SuppressLint("ClickableViewAccessibility")
    private void preventScrollIntercept(View target) {
        target.setOnTouchListener((v, ev) -> {
            if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
            return false;
        });
    }

    @SuppressLint("ClickableViewAccessibility")
    private void attachTabBarSwipe(View nav) {
        final float[] downX = {0f};
        nav.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                downX[0] = e.getRawX();
            } else if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                float dx = e.getRawX() - downX[0];
                if (Math.abs(dx) > dp(48) && movable()) {
                    int next = dx < 0 ? Math.min(3, activeTab + 1) : Math.max(0, activeTab - 1);
                    if (next != activeTab) {
                        pendingPageSlideDir = next > activeTab ? 1 : -1;
                        animateNextRender = true;
                        activeTab = next;
                        renderClassroomShell();
                        return true;
                    }
                }
            }
            return false;
        });
    }

    private void showRoomMenu() {
        if (!movable()) return;
        ArrayList<String> items = new ArrayList<>();
        for (BoardSession.Connection c : store.rooms) {
            String prefix = (activeRoom != null && activeRoom.base.equals(c.base)) ? "✓ " : "  ";
            items.add(prefix + c.label() + (c.isLan() ? " [LAN]" : ""));
        }
        final int roomCount = store.rooms.size();
        SharedPreferences pref = BoardSession.prefs(this);
        String schoolOrigin = (activeRoom != null && activeRoom.isSchool() && activeRoom.serverOrigin() != null)
                ? activeRoom.serverOrigin() : pref.getString("origin", "");
        final boolean hasTeacherPortal = !schoolOrigin.isEmpty()
                && (!pref.getString("session", "").isEmpty() || (activeRoom != null && activeRoom.isSchool()));
        final String portalOrigin = schoolOrigin;
        if (hasTeacherPortal) items.add(tr("教师管理台"));
        if (hasTeacherPortal) items.add(tr("刷新学校教室列表"));
        items.add(tr("设置"));

        new AlertDialog.Builder(this).setTitle(tr("管理中的班级") + " · " + appVer())
                .setItems(items.toArray(new String[0]), (d, idx) -> {
                    if (idx < roomCount) {
                        BoardSession.Connection chosen = store.rooms.get(idx);
                        if (activeRoom == null || !activeRoom.base.equals(chosen.base)) {
                            BoardSession.setActiveConnection(this, chosen);
                            reloadStore();
                            planLoaded = false;
                            latestStatusText = "";
                            latestFeedback = "";
                            dismissedFeedback = "";
                            renderClassroomShell();
                        }
                        return;
                    }
                    int extra = idx - roomCount;
                    if (hasTeacherPortal) {
                        if (extra == 0) openServerPages(portalOrigin);
                        else if (extra == 1) refreshSchoolRooms();
                        else openSettings();
                    } else {
                        openSettings();
                    }
                })
                .setNeutralButton(tr("语音选班"), (d, w) -> dictate(REQ_DICTATE_CLASS, tr("请说出班级名称或编号")))
                .setNegativeButton(tr("取消"), null)
                .show();
    }

    private void manageRoomsDialog() {
        if (store.rooms.isEmpty()) return;
        String[] labels = new String[store.rooms.size()];
        for (int i = 0; i < store.rooms.size(); i++) labels[i] = store.rooms.get(i).label();
        new AlertDialog.Builder(this).setTitle(tr("选择要管理的教室"))
                .setItems(labels, (d, i) -> {
                    final BoardSession.Connection target = store.rooms.get(i);
                    new AlertDialog.Builder(this).setTitle(target.label())
                            .setItems(new String[]{tr("设置本机别名"), tr("从本机移除此教室")}, (d2, act) -> {
                                if (act == 0) {
                                    EditText et = new EditText(this);
                                    et.setSingleLine(true);
                                    et.setText(target.alias);
                                    et.setHint(tr("留空恢复默认名称"));
                                    new AlertDialog.Builder(this).setTitle(tr("本机别名")).setView(et)
                                            .setPositiveButton(tr("保存"), (dlg, w) -> {
                                                String a = et.getText().toString().trim();
                                                BoardSession.RoomStore st = BoardSession.load(this);
                                                if (a.isEmpty()) st.aliases.remove(target.base);
                                                else st.aliases.put(target.base, a);
                                                for (int k = 0; k < st.rooms.size(); k++) {
                                                    if (st.rooms.get(k).base.equals(target.base)) {
                                                        st.rooms.set(k, st.rooms.get(k).withAlias(a));
                                                    }
                                                }
                                                BoardSession.save(this, st);
                                                reloadStore();
                                                renderClassroomShell();
                                            }).setNegativeButton(tr("取消"), null).show();
                                } else {
                                    BoardSession.RoomStore st = BoardSession.load(this);
                                    st.rooms.removeIf(c -> c.base.equals(target.base));
                                    st.removed.add(target.base);
                                    BoardSession.save(this, st);
                                    BoardApi.clearLocalRoute(target.base);
                                    reloadStore();
                                    InboxPushManager.syncPushState(this);
                                    if (activeRoom == null) renderConnectScreen();
                                    else renderClassroomShell();
                                }
                            }).show();
                }).setNegativeButton(tr("关闭"), null).show();
    }

    private void refreshSchoolRooms() {
        List<BoardSession.Connection> schools = BoardSession.schoolRooms(this);
        if (schools.isEmpty()) {
            note(tr("当前没有已登录的学校账号。"), ui.noticeError);
            return;
        }
        final BoardSession.Connection src = (activeRoom != null && activeRoom.isSchool()) ? activeRoom : schools.get(0);
        final String origin = src.serverOrigin();
        if (origin == null) return;
        work(tr("正在刷新学校教室列表…"), () -> {
            BoardSession.RoomStore st = BoardSession.load(this);
            ArrayList<BoardSession.Connection> fetched = BoardApi.fetchRooms(origin, src.token, st.aliases);
            ArrayList<BoardSession.Connection> merged = new ArrayList<>();
            for (BoardSession.Connection c : st.rooms) {
                if (!c.isSchool() || !origin.equals(c.serverOrigin())) merged.add(c);
            }
            for (BoardSession.Connection r : fetched) {
                if (!st.removed.contains(r.base)) merged.add(r);
            }
            st.rooms.clear();
            st.rooms.addAll(merged);
            BoardSession.save(this, st);
            return fetched.size();
        }, n -> {
            reloadStore();
            InboxPushManager.syncPushState(this);
            renderClassroomShell();
            note(tr("已刷新学校教室（共 ") + n + tr(" 间）"), ui.noticeSuccess);
        });
    }

    // ==================== 标签 0：文字通知 ====================

    private void renderTextTab() {
        renderCollapsibleInlinePreview();

        LinearLayout box = card(tr("文字通知"), false);
        editor = new EditText(this);
        editor.setHint(tr("请输入通知内容，支持换行（最多 600 字 / 16 行）"));
        editor.setGravity(Gravity.TOP | Gravity.START);
        editor.setMinLines(4);
        editor.setText(draft);
        editor.setTextColor(ui.ink);
        editor.setHintTextColor(ui.subtle);
        editor.setTextSize(15);
        ui.styleText(editor, false);
        editor.setBackground(ui.rounded(this, ui.field, 12));
        editor.setPadding(dp(12), dp(10), dp(12), dp(10));
        editor.setSingleLine(false);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        editor.setFilters(new InputFilter[]{new InputFilter.LengthFilter(600)});
        box.addView(editor, new LinearLayout.LayoutParams(-1, -2));

        final TextView counter = text(box, "", 12, ui.subtle, false);
        Runnable updateCounter = () -> {
            String s = editor.getText().toString();
            int lines = s.isEmpty() ? 0 : s.split("\r\n|[\r\n]", -1).length;
            counter.setText(String.format(Locale.getDefault(), "%d / 600 · %d / 16 %s", s.length(), lines, tr("行")));
            counter.setTextColor(lines > 16 ? ui.red : ui.subtle);
        };
        updateCounter.run();
        editor.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { updateCounter.run(); }
            @Override public void afterTextChanged(Editable s) { draft = s.toString(); }
        });

        LinearLayout editBar = row(box);
        chipButton(editBar, tr("语音输入"), false, () -> dictate(REQ_DICTATE_DRAFT, tr("请口述要发送的通知")));
        chipButton(editBar, tr("粘贴"), false, () -> {
            String p = readClipboard();
            if (!p.isEmpty()) {
                String merged = editor.getText().toString() + p;
                editor.setText(merged);
            }
        });
        chipButton(editBar, tr("复制"), false, () -> {
            String s = editor.getText().toString();
            if (!s.isEmpty()) writeClipboard(s);
        });
        chipButton(editBar, tr("清空"), false, () -> editor.setText(""));

        holdControl = select(box, tr("展示时长"), new String[]{tr("手动结束"), tr("10 秒"), tr("30 秒"), tr("1 分钟"), tr("3 分钟")}, holdIndex);
        LinearLayout toggles = row(box);
        speakControl = new CheckBox(this);
        speakControl.setText(tr("同时朗读"));
        speakControl.setTextColor(ui.ink);
        ui.styleText(speakControl, false);
        speakControl.setChecked(readChecked);
        askControl = new CheckBox(this);
        askControl.setText(tr("请学生回应"));
        askControl.setTextColor(ui.ink);
        ui.styleText(askControl, false);
        askControl.setChecked(askChecked);
        toggles.addView(speakControl, new LinearLayout.LayoutParams(0, -2, 1));
        toggles.addView(askControl, new LinearLayout.LayoutParams(0, -2, 1));

        LinearLayout choicesBox = new LinearLayout(this);
        choicesBox.setOrientation(LinearLayout.VERTICAL);
        firstControl = input(choicesBox, tr("选项一（最多 16 字）"), firstChoice, InputType.TYPE_CLASS_TEXT);
        secondControl = input(choicesBox, tr("选项二（最多 16 字）"), secondChoice, InputType.TYPE_CLASS_TEXT);
        firstControl.setFilters(new InputFilter[]{new InputFilter.LengthFilter(16)});
        secondControl.setFilters(new InputFilter[]{new InputFilter.LengthFilter(16)});
        choicesBox.setVisibility(askChecked ? View.VISIBLE : View.GONE);
        box.addView(choicesBox);

        String[] counts = new String[11];
        counts[0] = tr("沿用教室默认");
        for (int i = 1; i <= 10; i++) counts[i] = i + tr(" 遍");
        LinearLayout repeatBox = new LinearLayout(this);
        repeatBox.setOrientation(LinearLayout.VERTICAL);
        Spinner repeats = select(repeatBox, tr("本条朗读次数"), counts, readCount);
        repeats.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { readCount = pos; }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        box.addView(repeatBox);

        Runnable syncVis = () -> repeatBox.setVisibility(
                speakControl.isChecked() && !askControl.isChecked() && holdControl.getSelectedItemPosition() == 0
                        ? View.VISIBLE : View.GONE);
        holdControl.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { holdIndex = pos; syncVis.run(); }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        speakControl.setOnCheckedChangeListener((v, on) -> { readChecked = on; syncVis.run(); });
        askControl.setOnCheckedChangeListener((v, on) -> {
            askChecked = on;
            choicesBox.setVisibility(on ? View.VISIBLE : View.GONE);
            syncVis.run();
        });
        syncVis.run();

        addExpiryPicker(box);

        // 可清除的课堂反馈卡片
        feedbackCardBox = card("", false);
        LinearLayout fbHead = row(feedbackCardBox);
        TextView fbTitle = text(fbHead, tr("课堂反馈"), 15, ui.ink, true);
        fbTitle.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        chipButton(fbHead, tr("清除反馈"), false, () -> {
            dismissedFeedback = latestFeedback;
            updateFeedbackCard();
        });
        feedbackTextView = text(feedbackCardBox, "", 14, ui.ink, false);
        updateFeedbackCard();

        // 文字工具卡片
        LinearLayout tools = card(tr("文字工具"), false);
        LinearLayout advRow = row(tools);
        button(advRow, tr("保留画面朗读"), false, () -> {
            try { submitAction("scene", BoardApi.bytes("T0" + validText())); } catch (Exception e) { note(error(e), ui.noticeError); }
        });
        button(advRow, tr("插播朗读"), false, () -> {
            try { submitAction("scene", BoardApi.bytes("I" + validText())); } catch (Exception e) { note(error(e), ui.noticeError); }
        });
        LinearLayout row2 = row(tools);
        button(row2, tr("多班级播报"), false, this::groupBroadcastDialog);
        button(row2, tr("设为定时任务"), false, () -> {
            taskDraftText = message().trim();
            taskKindIdx = readChecked ? 0 : 1;
            activeTab = 3;
            classSubTab = 1;
            renderClassroomShell();
        });
        LinearLayout row3 = row(tools);
        button(row3, tr("播放样式设置"), false, () -> {
            activeTab = 3;
            classSubTab = 0;
            renderClassroomShell();
        });
        addShelfButtons(tools, false);

        // 固定底部发送栏
        button(bottomActionBar, tr("发送到当前班级"), true, this::sendTextFromComposer);
        stopButton(bottomActionBar, tr("退出展示"), () -> deliverImmediate("hide", new byte[0]));
    }

    private void sendTextFromComposer() {
        try {
            String content = validText();
            String a = firstControl != null ? firstControl.getText().toString().trim() : firstChoice;
            String b = secondControl != null ? secondControl.getText().toString().trim() : secondChoice;
            boolean ask = askControl != null && askControl.isChecked();
            boolean speak = speakControl != null && speakControl.isChecked();
            int hold = holdControl != null ? holdControl.getSelectedItemPosition() : holdIndex;
            if (ask && (a.isEmpty() || b.isEmpty() || a.equals(b) || a.length() > 16 || b.length() > 16
                    || (a + b).matches("(?s).*\\p{Cc}.*"))) {
                throw new IOException(tr("请填写两个不同的单行选项，每项最多 16 字。"));
            }
            if (speak && !ask && hold == 0 && readCount > 0) {
                submitAction("readn", BoardApi.bytes((readCount - 1) + content));
                return;
            }
            String payload = "Q" + hold + (ask ? "2" : "0") + (speak ? "1" : "0")
                    + (ask ? a + "\n" + b + "\n" : "") + content;
            submitAction("scene", BoardApi.bytes(payload));
        } catch (Exception e) {
            note(error(e), ui.noticeError);
        }
    }

    private void updateFeedbackCard() {
        if (feedbackCardBox == null || feedbackTextView == null) return;
        boolean show = latestFeedback != null && !latestFeedback.isEmpty()
                && !latestFeedback.equals(dismissedFeedback)
                && !"暂无课堂反馈".equals(latestFeedback);
        feedbackCardBox.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) feedbackTextView.setText(latestFeedback);
    }

    private void groupBroadcastDialog() {
        final String content;
        try {
            content = validText();
        } catch (Exception e) {
            note(error(e), ui.noticeError);
            return;
        }
        if (store.rooms.isEmpty()) return;
        final String[] labels = new String[store.rooms.size()];
        final boolean[] checked = new boolean[store.rooms.size()];
        for (int i = 0; i < store.rooms.size(); i++) {
            labels[i] = store.rooms.get(i).label();
            checked[i] = activeRoom != null && store.rooms.get(i).base.equals(activeRoom.base);
        }
        new AlertDialog.Builder(this).setTitle(tr("多班级播报"))
                .setMultiChoiceItems(labels, checked, (d, i, v) -> checked[i] = v)
                .setNegativeButton(tr("取消"), null)
                .setNeutralButton(tr("全班退出展示"), (d, w) -> {
                    ArrayList<BoardSession.Connection> targets = new ArrayList<>();
                    for (int i = 0; i < checked.length; i++) if (checked[i]) targets.add(store.rooms.get(i));
                    if (targets.isEmpty()) { note(tr("请至少选择一个班级"), ui.noticeError); return; }
                    work(tr("正在逐班退出展示…"), () -> {
                        StringBuilder sb = new StringBuilder();
                        for (BoardSession.Connection c : targets) {
                            sb.append(c.label()).append(" · ");
                            try { BoardApi.deliver(c, "hide", new byte[0]); sb.append(tr("已退出")); }
                            catch (Exception e) { sb.append(error(e)); }
                            sb.append("\n");
                        }
                        return sb.toString().trim();
                    }, s -> note(s, ui.noticeSuccess));
                })
                .setPositiveButton(tr("逐班发送"), (d, w) -> {
                    final int cIdx = readCount;
                    final int exp = BoardSession.getExpiry(this);
                    ArrayList<BoardSession.Connection> targets = new ArrayList<>();
                    for (int i = 0; i < checked.length; i++) if (checked[i]) targets.add(store.rooms.get(i));
                    if (targets.isEmpty()) { note(tr("请至少选择一个班级"), ui.noticeError); return; }
                    work(tr("正在逐班发送…"), () -> {
                        StringBuilder sb = new StringBuilder();
                        for (BoardSession.Connection room : targets) {
                            sb.append(room.label()).append(" · ");
                            try {
                                String act = cIdx == 0 ? "read" : "readn";
                                byte[] data = BoardApi.bytes(cIdx == 0 ? content : (cIdx - 1) + content);
                                sb.append(BoardApi.submit(room, act, data, exp));
                            } catch (Exception e) {
                                sb.append(error(e));
                            }
                            sb.append("\n");
                        }
                        return sb.toString().trim();
                    }, s -> note(s, ui.noticeSuccess));
                }).show();
    }

    private void addExpiryPicker(LinearLayout box) {
        if (activeRoom == null || !activeRoom.isSchool()) return;
        final int[] vals = {0, 60, 600, 3600, 86400};
        String[] labels = {tr("立即送达（离线不排队）"), tr("1 分钟内有效"), tr("10 分钟内有效"), tr("1 小时内有效"), tr("24 小时内有效")};
        int cur = BoardSession.getExpiry(this);
        int curIdx = 0;
        for (int i = 0; i < vals.length; i++) if (vals[i] == cur) curIdx = i;
        Spinner sp = select(box, tr("离线投递有效期"), labels, curIdx);
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                BoardSession.setExpiry(MainActivity.this, vals[pos]);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
    }

    // ==================== 标签 1：白板画面（高清差分预览 + 远程操控 + 双路监听）====================

    private void renderBoardTab() {
        LinearLayout box = card(tr("白板实时画面"), false);
        box.setPadding(dp(10), dp(12), dp(10), dp(12));

        final ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.MATRIX);
        img.setBackground(ui.rounded(this, 0xff000000, 14));
        img.setClipToOutline(true);
        int stageH = Math.max(dp(240), (int) (getResources().getDisplayMetrics().heightPixels * 0.38f));
        box.addView(img, new LinearLayout.LayoutParams(-1, stageH));
        activePreviewImage = img;

        final TextView meta = text(box, tr("正在连接白板画面…"), 12, ui.muted, false);
        activePreviewMeta = meta;

        final ScaleGestureDetector scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                boardZoom = Math.min(4f, Math.max(1f, boardZoom * d.getScaleFactor()));
                if (boardZoom <= 1.01f) { boardPanX = 0f; boardPanY = 0f; }
                applyBoardMatrix(img);
                return true;
            }
        });
        img.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> applyBoardMatrix(img));
        attachInlineBoardTouch(img, scaleDetector);

        // 缩放与画质栏（所有切换均为原地更新，不重建整页）
        LinearLayout zoomRow = row(box);
        chipButton(zoomRow, tr("缩小"), false, () -> { boardZoom = Math.max(1f, boardZoom / 1.25f); if (boardZoom <= 1.01f) { boardPanX = 0; boardPanY = 0; } applyBoardMatrix(img); });
        chipButton(zoomRow, tr("适应"), false, () -> { boardZoom = 1f; boardPanX = 0f; boardPanY = 0f; applyBoardMatrix(img); });
        chipButton(zoomRow, tr("放大"), false, () -> { boardZoom = Math.min(4f, boardZoom * 1.25f); applyBoardMatrix(img); });
        if (activeRoom.isSchool()) {
            boardQualityBtn = chipButton(zoomRow, tr(boardOriginalQuality ? "原画" : "高清"), boardOriginalQuality, () -> {
                boardOriginalQuality = !boardOriginalQuality;
                wakePreview();
                updateInlineBoardControls();
            });
            boardQualityBtn.setVisibility(boardSupportsOriginal ? View.VISIBLE : View.GONE);
        }
        boardPauseBtn = chipButton(zoomRow, tr(boardPreviewPlaying ? "暂停" : "继续"), !boardPreviewPlaying, () -> {
            boardPreviewPlaying = !boardPreviewPlaying;
            updateInlineBoardControls();
            if (boardPreviewPlaying) {
                startPreviewLoop(img, meta, false);
            } else {
                previewSessionToken++;
                meta.setText(tr("白板画面已暂停"));
            }
        });

        // 远程操控工具条（原地切换操控态与按键栏，不中断预览和声音监听）
        if (activeRoom.isSchool()) {
            LinearLayout ctrlRow = row(box);
            boardCtrlBtn = styledButton(ctrlRow, tr(boardRemoteCtrl ? "切回浏览" : "操控白板"),
                    boardRemoteCtrl ? ui.green : ui.accentSoft, boardRemoteCtrl ? Color.WHITE : ui.accent, () -> {
                        if (!boardRemoteCtrl && !boardPreviewReady) {
                            note(tr("请等待白板画面加载"), ui.noticeError);
                            return;
                        }
                        boardRemoteCtrl = !boardRemoteCtrl;
                        remoteInputGen++;
                        remoteInputExec.getQueue().clear();
                        if (!boardRemoteCtrl) {
                            boardLastRemotePt = null;
                        }
                        updateInlineBoardControls();
                    });
            button(ctrlRow, tr("横屏全屏"), true, () -> openCall(true));

            boardRemoteDeckScroll = new HorizontalScrollView(this);
            boardRemoteDeckScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout deck = new LinearLayout(this);
            deck.setOrientation(LinearLayout.HORIZONTAL);
            deck.setPadding(0, dp(4), 0, dp(2));
            boardModeBtns[0] = chipButton(deck, tr("左键"), boardClickMode == 76, () -> { boardClickMode = 76; updateInlineBoardControls(); });
            boardModeBtns[1] = chipButton(deck, tr("双击"), boardClickMode == 68, () -> { boardClickMode = 68; updateInlineBoardControls(); });
            boardModeBtns[2] = chipButton(deck, tr("右键"), boardClickMode == 82, () -> { boardClickMode = 82; updateInlineBoardControls(); });
            chipButton(deck, tr("向下滚动"), false, () -> { int[] pt = inlineScrollTarget(); sendInlineRemote(wheelPkt(pt[0], pt[1], -240)); });
            chipButton(deck, tr("向上滚动"), false, () -> { int[] pt = inlineScrollTarget(); sendInlineRemote(wheelPkt(pt[0], pt[1], 240)); });
            chipButton(deck, tr("上一页"), false, () -> sendInlineRemote(keyPkt(37, 0)));
            chipButton(deck, tr("下一页"), false, () -> sendInlineRemote(keyPkt(39, 0)));
            chipButton(deck, tr("回车"), false, () -> sendInlineRemote(keyPkt(13, 0)));
            chipButton(deck, "Esc", false, () -> sendInlineRemote(keyPkt(27, 0)));
            chipButton(deck, tr("输入文字"), false, this::promptInlineRemoteText);
            chipButton(deck, tr("空格"), false, () -> sendInlineRemote(keyPkt(32, 0)));
            chipButton(deck, "F5", false, () -> sendInlineRemote(keyPkt(116, 0)));
            boardRemoteDeckScroll.addView(deck);
            boardRemoteDeckScroll.setVisibility(boardRemoteCtrl ? View.VISIBLE : View.GONE);
            box.addView(boardRemoteDeckScroll, new LinearLayout.LayoutParams(-1, -2));
        } else {
            button(box, tr("横屏全屏"), true, () -> openCall(true));
        }

        // 双路音频监听
        LinearLayout audCard = card(tr("教室声音监听"), false);
        LinearLayout audRow = row(audCard);
        final Button[] audBtns = new Button[2];
        BoardAudioMonitor.Listener audListener = new BoardAudioMonitor.Listener() {
            @Override public void onState(int mask) {
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    boolean sOn = (mask & 1) != 0;
                    boolean mOn = (mask & 2) != 0;
                    if (audBtns[0] != null) {
                        audBtns[0].setText(tr(sOn ? "电脑声音：开" : "电脑声音：关"));
                        audBtns[0].setBackground(ui.buttonSkin(MainActivity.this, sOn ? ui.green : ui.field, 12, sOn ? 0 : ui.line));
                        audBtns[0].setTextColor(sOn ? Color.WHITE : ui.ink);
                    }
                    if (audBtns[1] != null) {
                        audBtns[1].setText(tr(mOn ? "教室麦：开" : "教室麦：关"));
                        audBtns[1].setBackground(ui.buttonSkin(MainActivity.this, mOn ? ui.green : ui.field, 12, mOn ? 0 : ui.line));
                        audBtns[1].setTextColor(mOn ? Color.WHITE : ui.ink);
                    }
                });
            }
            @Override public void onError(String message) {
                runOnUiThread(() -> { if (!isDestroyed() && message != null) note(message, ui.noticeError); });
            }
        };
        audBtns[0] = styledButton(audRow, tr("电脑声音：关"), ui.field, ui.ink, () -> boardAudio.toggle(1, activeRoom, audListener));
        audBtns[1] = styledButton(audRow, tr("教室麦：关"), ui.field, ui.ink, () -> boardAudio.toggle(2, activeRoom, audListener));

        stopButton(bottomActionBar, tr("退出白板展示"), () -> deliverImmediate("hide", new byte[0]));
        if (boardPreviewPlaying) startPreviewLoop(img, meta, false);
    }

    private void renderCollapsibleInlinePreview() {
        LinearLayout box = card("", false);
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout head = row(box);
        TextView title = text(head, tr("白板实时画面"), 14, ui.ink, true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        chipButton(head, tr(inlinePreviewExpanded ? "收起画面" : "展开画面"), inlinePreviewExpanded, () -> {
            inlinePreviewExpanded = !inlinePreviewExpanded;
            renderClassroomShell();
        });
        if (inlinePreviewExpanded) {
            ImageView img = new ImageView(this);
            img.setScaleType(ImageView.ScaleType.FIT_CENTER);
            img.setBackground(ui.rounded(this, 0xff000000, 12));
            img.setClipToOutline(true);
            box.addView(img, new LinearLayout.LayoutParams(-1, dp(200)));
            TextView meta = text(box, tr("正在加载画面…"), 12, ui.muted, false);
            activePreviewImage = img;
            activePreviewMeta = meta;
            if (activeTab == 2 && mediaSubTab == 0) {
                new PhotoDrag(img, activeRoom, executor, s -> note(s, ui.noticeError));
            }
            startPreviewLoop(img, meta, true);
        }
    }

    private void wakePreview() {
        synchronized (previewWake) { previewWake.notifyAll(); }
    }

    private void startPreviewLoop(final ImageView targetView, final TextView metaView, final boolean compact) {
        final int token = ++previewSessionToken;
        final BoardSession.Connection room = activeRoom;
        wakePreview();
        boardPreviewReady = false;
        previewExecutor.execute(() -> {
            if (token != previewSessionToken) return;
            PreviewPacer pacer = new PreviewPacer();
            String boardLastHash = "00000000";
            Bitmap boardLastBitmap = null;
            boolean lastOriginal = false;
            if (!compact && room.isSchool() && !boardSupportsOriginal) {
                if (BoardApi.supportsOriginalPreview(room)) {
                    boardSupportsOriginal = true;
                    runOnUiThread(() -> {
                        if (!isDestroyed() && token == previewSessionToken && boardQualityBtn != null) {
                            boardQualityBtn.setVisibility(View.VISIBLE);
                        }
                    });
                }
            }
            while (active && token == previewSessionToken) {
                if (pacer.pendingDisplay) {
                    SystemClock.sleep(16);
                    continue;
                }
                // 刷新班级列表会重建对象。仅连接或凭据变化时废弃旧帧链。
                BoardSession.Connection current = activeRoom;
                if (current == null || !room.base.equals(current.base)
                        || !room.token.equals(current.token) || !room.pin.equals(current.pin)) break;
                long delay = 750;
                long started = SystemClock.elapsedRealtime();
                try {
                    boolean orig = !compact && boardSupportsOriginal && boardOriginalQuality;
                    // 切换画质不能沿用上一分辨率的差分基准。
                    if (lastOriginal != orig) boardLastHash = "00000000";
                    lastOriginal = orig;
                    BoardApi.PreviewResult res = BoardApi.previewFrame(room, boardLastHash, orig, boardLastBitmap);
                    if (token != previewSessionToken) break;
                    if (res.kind != BoardApi.PreviewResult.KIND_IDLE) {
                        delay = pacer.delay(BoardApi.hasDirectPreview(room), boardRemoteCtrl, compact, orig,
                                res.kind == BoardApi.PreviewResult.KIND_UNCHANGED, SystemClock.elapsedRealtime() - started);
                    }
                    if (res.kind == BoardApi.PreviewResult.KIND_STOPPED) {
                        runOnUiThread(() -> {
                            if (token != previewSessionToken) return;
                            boardPreviewReady = false;
                            metaView.setText(tr("白板端已结束预览。"));
                        });
                        break;
                    }
                    if (res.kind == BoardApi.PreviewResult.KIND_IDLE) {
                        boardLastHash = "00000000";
                        boardLastBitmap = null;
                        runOnUiThread(() -> {
                            if (token != previewSessionToken) return;
                            boardPreviewReady = false;
                            targetView.setImageDrawable(null);
                            metaView.setText(String.format(Locale.getDefault(), "%s · %dms", tr("白板当前待机"), res.elapsedMs));
                        });
                    } else if (res.kind == BoardApi.PreviewResult.KIND_IMAGE && res.bitmap != null) {
                        boardLastHash = res.hash != null ? res.hash : "00000000";
                        boardLastBitmap = res.bitmap;
                        final Bitmap bmp = res.bitmap;
                        final String tag = String.format(Locale.getDefault(), "%s · %dms", orig ? tr("原画") : tr("高清"), res.elapsedMs);
                        pacer.pendingDisplay = true;
                        runOnUiThread(() -> {
                            pacer.pendingDisplay = false;
                            if (token != previewSessionToken) return;
                            targetView.setImageBitmap(bmp);
                            if (!compact) applyBoardMatrix(targetView);
                            boardPreviewReady = true;
                            metaView.setText(String.format(Locale.getDefault(), "%s%s", tag, boardRemoteCtrl ? tr(" · 远程操控中") : ""));
                        });
                    } else if (res.kind == BoardApi.PreviewResult.KIND_UNCHANGED) {
                        final String tag = String.format(Locale.getDefault(), "%s · %dms", orig ? tr("原画") : tr("高清"), res.elapsedMs);
                        runOnUiThread(() -> {
                            if (token != previewSessionToken) return;
                            metaView.setText(String.format(Locale.getDefault(), "%s%s", tag, boardRemoteCtrl ? tr(" · 远程操控中") : ""));
                        });
                    }
                } catch (Exception e) {
                    boardLastHash = "00000000";
                    final String msg = error(e);
                    runOnUiThread(() -> {
                        if (token != previewSessionToken) return;
                        metaView.setText(msg);
                    });
                }
                synchronized (previewWake) {
                    if (token != previewSessionToken) break;
                    try { previewWake.wait(delay); } catch (InterruptedException e) { break; }
                }
            }
        });
    }

    private RectF boardPictureRect(ImageView img) {
        Drawable d = img.getDrawable();
        int w = img.getWidth(), h = img.getHeight();
        if (d == null || w < 1 || h < 1 || d.getIntrinsicWidth() < 1 || d.getIntrinsicHeight() < 1) return null;
        float scale = Math.min((float) w / d.getIntrinsicWidth(), (float) h / d.getIntrinsicHeight()) * boardZoom;
        float dw = d.getIntrinsicWidth() * scale, dh = d.getIntrinsicHeight() * scale;
        float maxX = Math.max(0f, (dw - w) / 2f), maxY = Math.max(0f, (dh - h) / 2f);
        boardPanX = Math.min(maxX, Math.max(-maxX, boardPanX));
        boardPanY = Math.min(maxY, Math.max(-maxY, boardPanY));
        float x = (w - dw) / 2f + boardPanX, y = (h - dh) / 2f + boardPanY;
        return new RectF(x, y, x + dw, y + dh);
    }

    private void applyBoardMatrix(ImageView img) {
        RectF r = boardPictureRect(img);
        Drawable d = img.getDrawable();
        if (r == null || d == null || d.getIntrinsicWidth() < 1 || d.getIntrinsicHeight() < 1) return;
        Matrix m = new Matrix();
        m.setScale(r.width() / d.getIntrinsicWidth(), r.height() / d.getIntrinsicHeight());
        m.postTranslate(r.left, r.top);
        img.setImageMatrix(m);
        float rw = r.width(), rh = r.height();
        if (rw > 0f && rh > 0f) {
            float l = Math.max(0f, Math.min(1f, (0f - r.left) / rw));
            float t = Math.max(0f, Math.min(1f, (0f - r.top) / rh));
            float ri = Math.max(0f, Math.min(1f, (img.getWidth() - r.left) / rw));
            float b = Math.max(0f, Math.min(1f, (img.getHeight() - r.top) / rh));
            if (ri > l && b > t) boardVisibleViewport = new RectF(l, t, ri, b);
            else boardVisibleViewport = new RectF(0f, 0f, 1f, 1f);
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private void attachInlineBoardTouch(ImageView img, ScaleGestureDetector scaleDetector) {
        final float[] down = new float[2];
        final boolean[] moved = new boolean[1];
        final int slop = android.view.ViewConfiguration.get(this).getScaledTouchSlop();
        img.setOnTouchListener((v, e) -> {
            if (boardRemoteCtrl) return handleInlineRemoteTouch(img, e, scaleDetector);
            scaleDetector.onTouchEvent(e);
            int act = e.getActionMasked();
            // 在画面区域内主动拦截父级 ScrollView 滚动，确保双指缩放与单指拖动不被外层列表抢走。
            if (v.getParent() != null) {
                boolean disallow = act != MotionEvent.ACTION_UP && act != MotionEvent.ACTION_CANCEL;
                v.getParent().requestDisallowInterceptTouchEvent(disallow);
            }
            if (e.getPointerCount() >= 2) {
                moved[0] = true;
                float cx = (e.getX(0) + e.getX(1)) * 0.5f;
                float cy = (e.getY(0) + e.getY(1)) * 0.5f;
                if (!boardMultiTouch || act == MotionEvent.ACTION_POINTER_DOWN) {
                    boardMultiTouch = true;
                    boardMultiPrevX = cx;
                    boardMultiPrevY = cy;
                } else if (act == MotionEvent.ACTION_MOVE) {
                    if (boardZoom > 1.01f) {
                        boardPanX += cx - boardMultiPrevX;
                        boardPanY += cy - boardMultiPrevY;
                        applyBoardMatrix(img);
                    }
                    boardMultiPrevX = cx;
                    boardMultiPrevY = cy;
                }
                return true;
            }
            if (act == MotionEvent.ACTION_DOWN) {
                boardMultiTouch = false;
                moved[0] = false;
                down[0] = boardBrowseX = e.getX();
                down[1] = boardBrowseY = e.getY();
            } else if (act == MotionEvent.ACTION_POINTER_UP) {
                int rem = e.getActionIndex() == 0 ? 1 : 0;
                if (rem < e.getPointerCount()) {
                    boardBrowseX = e.getX(rem);
                    boardBrowseY = e.getY(rem);
                }
                moved[0] = true;
                boardMultiTouch = false;
            } else if (act == MotionEvent.ACTION_MOVE) {
                if (!moved[0] && Math.hypot(e.getX() - down[0], e.getY() - down[1]) > slop) moved[0] = true;
                if (!scaleDetector.isInProgress() && !boardMultiTouch && e.getPointerCount() == 1 && boardZoom > 1.01f) {
                    boardPanX += e.getX() - boardBrowseX;
                    boardPanY += e.getY() - boardBrowseY;
                    applyBoardMatrix(img);
                    boardBrowseX = e.getX();
                    boardBrowseY = e.getY();
                }
            } else if (act == MotionEvent.ACTION_UP) {
                if (!moved[0] && !boardMultiTouch) v.performClick();
                boardMultiTouch = false;
            } else if (act == MotionEvent.ACTION_CANCEL) {
                boardMultiTouch = false;
            }
            return true;
        });
    }

    private boolean handleInlineRemoteTouch(ImageView img, MotionEvent e, ScaleGestureDetector scale) {
        int act = e.getActionMasked();
        if (img.getParent() != null) {
            boolean disallow = act != MotionEvent.ACTION_UP && act != MotionEvent.ACTION_CANCEL;
            img.getParent().requestDisallowInterceptTouchEvent(disallow);
        }
        if (e.getPointerCount() >= 2) {
            scale.onTouchEvent(e);
            float cx = (e.getX(0) + e.getX(1)) * 0.5f;
            float cy = (e.getY(0) + e.getY(1)) * 0.5f;
            if (!boardMultiTouch || act == MotionEvent.ACTION_POINTER_DOWN) {
                boardMultiTouch = true;
                boardDownPt = null;
                boardMultiPrevX = cx;
                boardMultiPrevY = cy;
            } else if (act == MotionEvent.ACTION_MOVE) {
                if (boardZoom > 1.01f) {
                    boardPanX += cx - boardMultiPrevX;
                    boardPanY += cy - boardMultiPrevY;
                    applyBoardMatrix(img);
                }
                boardMultiPrevX = cx;
                boardMultiPrevY = cy;
            }
            return true;
        }
        if (boardMultiTouch) {
            scale.onTouchEvent(e);
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) boardMultiTouch = false;
            return true;
        }
        if (act == MotionEvent.ACTION_DOWN) {
            boardDownPt = mapBoardPoint(img, e.getX(), e.getY(), false);
            boardDownX = e.getX();
            boardDownY = e.getY();
            boardDragMoved = false;
            return boardDownPt != null;
        }
        if (act == MotionEvent.ACTION_MOVE) {
            if (boardDownPt != null && Math.hypot(e.getX() - boardDownX, e.getY() - boardDownY) > dp(10)) boardDragMoved = true;
            return boardDownPt != null;
        }
        if (act == MotionEvent.ACTION_UP) {
            if (img.getParent() != null) img.getParent().requestDisallowInterceptTouchEvent(false);
            if (boardDownPt == null) return false;
            int[] start = boardDownPt;
            boardDownPt = null;
            int[] end = mapBoardPoint(img, e.getX(), e.getY(), true);
            if (end == null) end = start;
            if (boardClickMode == 76 && boardDragMoved) sendInlineRemote(dragPkt(start[0], start[1], end[0], end[1]));
            else sendInlineRemote(mousePkt(boardClickMode, end[0], end[1]));
            boardLastRemotePt = end;
            if (!boardDragMoved) img.performClick();
            return true;
        }
        if (act == MotionEvent.ACTION_CANCEL) {
            boardDownPt = null;
            if (img.getParent() != null) img.getParent().requestDisallowInterceptTouchEvent(false);
        }
        return false;
    }

    private int[] mapBoardPoint(ImageView img, float x, float y, boolean clamp) {
        RectF r = boardPictureRect(img);
        if (r == null) return null;
        float nx = (x - r.left) / r.width(), ny = (y - r.top) / r.height();
        if (!clamp && (nx < 0 || nx > 1 || ny < 0 || ny > 1)) return null;
        return new int[]{Math.round(Math.max(0f, Math.min(1f, nx)) * 65535f),
                Math.round(Math.max(0f, Math.min(1f, ny)) * 65535f)};
    }

    private int[] inlineScrollTarget() {
        if (boardLastRemotePt != null) {
            float nx = boardLastRemotePt[0] / 65535f;
            float ny = boardLastRemotePt[1] / 65535f;
            if (nx >= boardVisibleViewport.left && nx <= boardVisibleViewport.right
                    && ny >= boardVisibleViewport.top && ny <= boardVisibleViewport.bottom) {
                return boardLastRemotePt;
            }
        }
        float cx = Math.max(0f, Math.min(1f, boardVisibleViewport.centerX()));
        float cy = Math.max(0f, Math.min(1f, boardVisibleViewport.centerY()));
        return new int[]{Math.round(cx * 65535f), Math.round(cy * 65535f)};
    }

    private void sendInlineRemote(byte[] pkt) {
        if (pkt == null || activeRoom == null || !boardRemoteCtrl) return;
        final int gen = remoteInputGen;
        final BoardSession.Connection target = activeRoom;
        final int session = previewSessionToken;
        final long queuedAt = SystemClock.elapsedRealtime();
        try {
            remoteInputExec.execute(() -> {
                if (gen != remoteInputGen || session != previewSessionToken
                        || SystemClock.elapsedRealtime() - queuedAt > 3000) return;
                try {
                    BoardApi.remoteInput(target, pkt);
                    wakePreview();
                } catch (Exception e) {
                    final String msg = error(e);
                    runOnUiThread(() -> {
                        if (isDestroyed() || gen != remoteInputGen || session != previewSessionToken) return;
                        if (msg.contains("已停止远程桌面操控")) {
                            boardRemoteCtrl = false;
                            updateInlineBoardControls();
                        }
                        note(msg, ui.noticeError);
                    });
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void updateInlineBoardControls() {
        if (boardQualityBtn != null) {
            boardQualityBtn.setText(tr(boardOriginalQuality ? "原画" : "高清"));
            boardQualityBtn.setTextColor(boardOriginalQuality ? Color.WHITE : ui.ink);
            boardQualityBtn.setBackground(ui.buttonSkin(this, boardOriginalQuality ? ui.accent : ui.field, 14, boardOriginalQuality ? 0 : ui.line));
        }
        if (boardPauseBtn != null) {
            boardPauseBtn.setText(tr(boardPreviewPlaying ? "暂停" : "继续"));
            boolean sel = !boardPreviewPlaying;
            boardPauseBtn.setTextColor(sel ? Color.WHITE : ui.ink);
            boardPauseBtn.setBackground(ui.buttonSkin(this, sel ? ui.accent : ui.field, 14, sel ? 0 : ui.line));
        }
        if (boardCtrlBtn != null) {
            boardCtrlBtn.setText(tr(boardRemoteCtrl ? "切回浏览" : "操控白板"));
            boardCtrlBtn.setTextColor(boardRemoteCtrl ? Color.WHITE : ui.accent);
            boardCtrlBtn.setBackground(ui.buttonSkin(this, boardRemoteCtrl ? ui.green : ui.accentSoft, 10, 0));
        }
        if (boardRemoteDeckScroll != null) {
            int targetVis = boardRemoteCtrl ? View.VISIBLE : View.GONE;
            if (boardRemoteDeckScroll.getVisibility() != targetVis) BoardAppearance.beginLayoutTransition(page);
            boardRemoteDeckScroll.setVisibility(targetVis);
        }
        int[] modes = {76, 68, 82};
        for (int i = 0; i < boardModeBtns.length; i++) {
            Button mb = boardModeBtns[i];
            if (mb == null) continue;
            boolean sel = boardClickMode == modes[i];
            mb.setTextColor(sel ? Color.WHITE : ui.ink);
            mb.setBackground(ui.buttonSkin(this, sel ? ui.accent : ui.field, 14, sel ? 0 : ui.line));
        }
    }

    private void promptInlineRemoteText() {
        ScrollView wrap = new ScrollView(this);
        wrap.setFillViewport(true);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        EditText input = new EditText(this);
        input.setHint(tr("输入要发送到白板的文字"));
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setMinLines(2);
        input.setMaxLines(6);
        input.setVerticalScrollBarEnabled(true);
        input.setMovementMethod(new android.text.method.ScrollingMovementMethod());
        box.addView(input, new LinearLayout.LayoutParams(-1, -2));
        wrap.addView(box);
        AlertDialog dlg = new AlertDialog.Builder(this).setTitle(tr("发送到白板输入框")).setView(wrap)
                .setPositiveButton(tr("发送"), (d, w) -> {
                    String s = input.getText().toString();
                    if (!s.isEmpty()) {
                        byte[] utf = s.getBytes(StandardCharsets.UTF_8);
                        int len = Math.min(400, utf.length);
                        byte[] pkt = new byte[2 + len];
                        pkt[0] = 77; pkt[1] = 84;
                        System.arraycopy(utf, 0, pkt, 2, len);
                        sendInlineRemote(pkt);
                    }
                }).setNegativeButton(tr("取消"), null).create();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        dlg.show();
    }

    private static byte[] mousePkt(int op, int x, int y) {
        return new byte[]{77, (byte) op, (byte) (x & 255), (byte) (x >> 8), (byte) (y & 255), (byte) (y >> 8)};
    }
    private static byte[] dragPkt(int x1, int y1, int x2, int y2) {
        return new byte[]{77, 71, (byte) (x1 & 255), (byte) (x1 >> 8), (byte) (y1 & 255), (byte) (y1 >> 8),
                (byte) (x2 & 255), (byte) (x2 >> 8), (byte) (y2 & 255), (byte) (y2 >> 8)};
    }
    private static byte[] wheelPkt(int x, int y, int delta) {
        int d = Math.max(-1200, Math.min(1200, delta));
        return new byte[]{77, 87, (byte) (x & 255), (byte) (x >> 8), (byte) (y & 255), (byte) (y >> 8),
                (byte) (d & 255), (byte) ((d >> 8) & 255)};
    }
    private static byte[] keyPkt(int vk, int mods) {
        return new byte[]{77, 75, (byte) vk, (byte) (mods & 7)};
    }

    // ==================== 标签 2：媒体（图片 / 语音 / 文件）====================

    private void renderMediaTab() {
        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setPadding(0, dp(8), 0, dp(2));
        final LinearLayout mediaSubContainer = new LinearLayout(this);
        mediaSubContainer.setOrientation(LinearLayout.VERTICAL);

        String[] subs = {tr("图片"), tr("语音"), tr("文件")};
        final Button[] segBtns = new Button[subs.length];
        for (int i = 0; i < subs.length; i++) {
            final int idx = i;
            boolean sel = mediaSubTab == idx;
            segBtns[i] = styledButton(seg, subs[i], sel ? ui.accent : ui.surface, sel ? Color.WHITE : ui.ink, () -> {
                if (mediaSubTab != idx && movable()) {
                    int dir = idx > mediaSubTab ? 1 : -1;
                    mediaSubTab = idx;
                    for (int k = 0; k < segBtns.length; k++) {
                        boolean activeSeg = (k == mediaSubTab);
                        int bg = activeSeg ? ui.accent : ui.surface;
                        segBtns[k].setBackground(ui.buttonSkin(this, bg, 10, bg == ui.surface ? ui.line : 0));
                        segBtns[k].setTextColor(activeSeg ? Color.WHITE : ui.ink);
                    }
                    // 仅原地重建并动画切换「图片 / 语音 / 文件」子内容区，避免整页重载与整页滑动。
                    renderMediaSubContent(mediaSubContainer);
                    BoardAppearance.animatePageSwap(mediaSubContainer, dir);
                }
            });
        }
        page.addView(seg, new LinearLayout.LayoutParams(-1, -2));
        page.addView(mediaSubContainer, new LinearLayout.LayoutParams(-1, -2));
        renderMediaSubContent(mediaSubContainer);
    }

    // 原地切换媒体子功能区前先递增预览令牌并清空旧视图引用，防止离开「图片」页后继续轮询已销毁视图。
    private void renderMediaSubContent(LinearLayout container) {
        previewSessionToken++;
        activePreviewImage = null;
        activePreviewMeta = null;
        liveSpeechBtnRef = null;
        liveSpeechNoteRef = null;
        fileStatusView = null;
        fileSendBtn = null;
        fileCancelBtn = null;
        container.removeAllViews();
        if (bottomActionBar != null) bottomActionBar.removeAllViews();
        LinearLayout outerPage = page;
        page = container;
        try {
            if (mediaSubTab == 0) renderPhotoSubTab();
            else if (mediaSubTab == 1) renderAudioSubTab();
            else renderFileSubTab();
        } finally {
            page = outerPage;
            syncBottomActionBarVisibility();
        }
    }

    private void addLiveSpeechCard(LinearLayout parent) {
        LinearLayout r = row(parent);
        liveSpeechBtnRef = styledButton(r, tr(LiveSpeechSession.get().isActive() ? "结束讲话" : "开始实时讲话"),
                LiveSpeechSession.get().isActive() ? ui.stopRed : ui.accentSoft,
                LiveSpeechSession.get().isActive() ? Color.WHITE : ui.accent, this::toggleLiveSpeech);
        liveSpeechNoteRef = text(parent, LiveSpeechSession.get().getNote(), 12, ui.muted, false);
        liveSpeechNoteRef.setVisibility(LiveSpeechSession.get().getNote().isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void toggleLiveSpeech() {
        if (LiveSpeechSession.get().isActive()) {
            LiveSpeechSession.get().stop();
            return;
        }
        if (activeRoom == null) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERM_LIVE_SPEECH);
            return;
        }
        stopPlayer();
        LiveSpeechSession.get().start(activeRoom);
    }

    private void renderPhotoSubTab() {
        renderCollapsibleInlinePreview();

        LinearLayout box = card(tr("图片展示与实时讲解"), false);
        if (photo != null) {
            ImageView iv = new ImageView(this);
            BitmapFactory.Options opt = new BitmapFactory.Options();
            opt.inSampleSize = 2;
            iv.setImageBitmap(BitmapFactory.decodeByteArray(photo, 0, photo.length, opt));
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setBackground(ui.rounded(this, 0xff111111, 12));
            iv.setClipToOutline(true);
            box.addView(iv, new LinearLayout.LayoutParams(-1, dp(190)));
            LinearLayout rotRow = row(box);
            button(rotRow, tr("左旋 90°"), false, () -> rotateLocalPhoto(false));
            button(rotRow, tr("右旋 90°"), false, () -> rotateLocalPhoto(true));
            styledButton(rotRow, tr("删除本机图"), ui.redSoft, ui.red, () -> { photo = null; renderClassroomShell(); });
        }
        LinearLayout pickRow = row(box);
        button(pickRow, tr("相册 / 文件"), false, () -> pickDocument("image/*", REQ_PICK_PHOTO));
        button(pickRow, tr("拍照"), false, () -> {
            if (!movable()) return;
            try { startActivityForResult(cameraShot(), REQ_CAMERA); }
            catch (ActivityNotFoundException e) { note(tr("此设备没有可用相机"), ui.noticeError); }
        });
        addLiveSpeechCard(box);
        addExpiryPicker(box);

        // 多图拼图组（最多 9 张）
        LinearLayout grp = card(tr("多图展示（最多 9 张，已选 ") + collage.size() + "）", false);
        LinearLayout grpRow1 = row(grp);
        button(grpRow1, tr("添加图片到组"), false, () -> {
            if (collage.size() >= 9) { note(tr("最多支持 9 张图片"), ui.noticeError); return; }
            pickDocument("image/*", REQ_ADD_COLLAGE);
        });
        if (photo != null) {
            button(grpRow1, tr("加入当前图"), false, () -> {
                if (collage.size() >= 9) { note(tr("最多支持 9 张图片"), ui.noticeError); return; }
                collage.add(photo);
                renderClassroomShell();
            });
        }
        if (!collage.isEmpty()) {
            LinearLayout grpRow2 = row(grp);
            button(grpRow2, tr("拼图发送"), true, () -> {
                final ArrayList<byte[]> items = new ArrayList<>(collage);
                work(tr("正在合成拼图并发送…"), () -> {
                    byte[] merged = BoardMedia.buildCollage(items);
                    return BoardApi.submit(activeRoom, "photo", merged, BoardSession.getExpiry(this));
                }, msg -> note(msg, ui.noticeSuccess));
            });
            button(grpRow2, tr("逐张发送"), false, () -> {
                final ArrayList<byte[]> items = new ArrayList<>(collage);
                work(tr("正在逐张发送图片…"), () -> {
                    for (byte[] item : items) BoardApi.deliver(activeRoom, "photo", item);
                    return tr("已逐张发送 ") + items.size() + tr(" 张图片。");
                }, msg -> note(msg, ui.noticeSuccess));
            });
            styledButton(grp, tr("清空图片组"), ui.redSoft, ui.red, () -> { collage.clear(); renderClassroomShell(); });
        }

        LinearLayout boardCtrl = card(tr("白板图片控制"), false);
        LinearLayout bcRow = row(boardCtrl);
        button(bcRow, tr("调整白板图片"), false, () -> {
            if (!movable()) return;
            startActivity(new Intent(this, PhotoAdjustActivity.class).putExtra("roomBase", activeRoom.base));
        });
        styledButton(bcRow, tr("清除白板图片"), ui.redSoft, ui.red, () -> deliverImmediate("scene", BoardApi.bytes("J")));

        button(bottomActionBar, tr("调整白板图片"), false, () -> {
            if (!movable()) return;
            startActivity(new Intent(this, PhotoAdjustActivity.class).putExtra("roomBase", activeRoom.base));
        });
        button(bottomActionBar, tr("发送图片"), true, () -> {
            if (photo == null) note(tr("请先选择或拍摄图片"), ui.noticeError);
            else submitAction("photo", photo);
        });
        stopButton(bottomActionBar, tr("退出展示"), () -> deliverImmediate("hide", new byte[0]));
    }

    private void rotateLocalPhoto(boolean clockwise) {
        if (photo == null) return;
        final byte[] src = photo;
        work(tr("正在旋转图片…"), () -> BoardMedia.rotateJpeg(src, clockwise), rotated -> {
            photo = rotated;
            renderClassroomShell();
        });
    }

    private void renderAudioSubTab() {
        renderCollapsibleInlinePreview();

        LinearLayout box = card(tr("课堂语音与配图讲解"), false);
        if (clip != null) {
            double sec = Math.max(0, (clip.length - 44) / 48000.0);
            text(box, String.format(Locale.CHINA, tr("已准备 %.1f 秒语音"), sec), 14, ui.muted, false);
        }
        boolean on = recording.get();
        Button recBtn = styledButton(box, on ? tr("■ 结束录音") : tr("● 开始录音（最长 2 分钟）"),
                on ? ui.stopRed : ui.accentSoft, on ? Color.WHITE : ui.accent, () -> {
                    if (recording.get()) {
                        recording.set(false);
                        note(tr("正在生成录音…"), ui.noticeProgress);
                        return;
                    }
                    beginRecord();
                });
        if (on) addRecBanner(box, recBtn);

        addLiveSpeechCard(box);

        LinearLayout row1 = row(box);
        button(row1, tr("选择本地音频"), false, () -> pickDocument("audio/*", REQ_PICK_AUDIO));
        button(row1, tr("手机试听 / 停止"), false, this::previewClip);
        LinearLayout row2 = row(box);
        button(row2, tr("保存为 WAV"), false, () -> {
            if (!movable() || clip == null) { note(tr("请先录音或选择音频"), ui.noticeError); return; }
            try {
                startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("audio/wav")
                        .putExtra(Intent.EXTRA_TITLE, "课堂语音-" + System.currentTimeMillis() + ".wav"), REQ_SAVE_WAV);
            } catch (ActivityNotFoundException e) {
                note(tr("没有可用的文件保存器"), ui.noticeError);
            }
        });
        button(row2, tr("配图播放语音"), false, () -> {
            if (clip == null) note(tr("请先录音或选择音频"), ui.noticeError);
            else deliverImmediate("scene", BoardApi.join("V0", clip));
        });
        styledButton(box, tr("只停止白板语音"), ui.redSoft, ui.red, () -> deliverImmediate("scene", BoardApi.bytes("S")));
        addExpiryPicker(box);

        if (!recentClips.isEmpty()) {
            LinearLayout recCard = card(tr("本次会话最近录音（最多 8 条）"), false);
            for (int i = 0; i < recentClips.size(); i++) {
                final int idx = i;
                final RecordedClip rc = recentClips.get(i);
                LinearLayout r = row(recCard);
                TextView tv = text(r, rc.label, 13, ui.ink, false);
                tv.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
                chipButton(r, tr("选用"), clip == rc.wav, () -> { clip = rc.wav; renderClassroomShell(); });
                chipButton(r, tr("删"), false, () -> {
                    if (clip == rc.wav) clip = null;
                    recentClips.remove(idx);
                    renderClassroomShell();
                });
            }
        }

        LinearLayout shelfCard = card(tr("常用语音素材"), false);
        addShelfButtons(shelfCard, true);

        button(bottomActionBar, tr("发送语音"), true, () -> {
            if (clip == null) note(tr("请先录音或选择音频"), ui.noticeError);
            else submitAction("audio", clip);
        });
        stopButton(bottomActionBar, tr("退出展示"), () -> deliverImmediate("hide", new byte[0]));
    }

    private void renderFileSubTab() {
        LinearLayout box = card(tr("发送文件到白板「下载」目录"), false);
        text(box, tr("同网直传单文件上限 2048 MiB，学校中转单文件上限 512 MiB。发送前请核对文件名与目标教室。"), 13, ui.muted, false);
        LinearLayout pickRow = row(box);
        button(pickRow, tr("选择文件"), false, () -> pickDocument("*/*", REQ_PICK_FILE));
        button(pickRow, tr("相册图片/视频"), false, () -> pickDocument("image/*,video/*", REQ_PICK_GALLERY_MEDIA));

        if (stagedFile != null && stagedFile.exists()) {
            text(box, tr("已选文件：") + stagedFileName + " (" + formatSize(stagedFileSize) + ")", 14, ui.ink, true);
        }

        fileProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        fileProgressBar.setMax(100);
        fileProgressBar.setProgress(fileProgressPct);
        fileProgressBar.setVisibility(fileUploading ? View.VISIBLE : View.GONE);
        box.addView(fileProgressBar, new LinearLayout.LayoutParams(-1, dp(10)));

        fileStatusView = text(box, fileStatusText, 13, ui.muted, false);
        fileStatusView.setVisibility(fileStatusText.isEmpty() ? View.GONE : View.VISIBLE);

        LinearLayout actRow = row(box);
        fileSendBtn = button(actRow, tr("发送文件到白板"), true, this::confirmAndSendFile);
        fileSendBtn.setEnabled(!fileUploading && stagedFile != null && stagedFile.exists());
        fileCancelBtn = styledButton(actRow, tr("取消传输"), ui.redSoft, ui.red, this::cancelFileUpload);
        fileCancelBtn.setVisibility(fileUploading ? View.VISIBLE : View.GONE);
    }

    private void confirmAndSendFile() {
        if (fileUploading || stagedFile == null || !stagedFile.exists() || activeRoom == null) return;
        new AlertDialog.Builder(this)
                .setTitle(tr("确认发送文件"))
                .setMessage(tr("目标教室：") + activeRoom.label() + "\n"
                        + tr("文件名：") + stagedFileName + "\n"
                        + tr("大小：") + formatSize(stagedFileSize))
                .setPositiveButton(tr("开始发送"), (d, w) -> startFileUpload())
                .setNegativeButton(tr("取消"), null)
                .show();
    }

    private void cancelFileUpload() {
        fileCancelRequested = true;
        final String id = activeFileId;
        final boolean local = activeFileLocal;
        final BoardSession.Connection room = activeRoom;
        if (id != null && room != null) {
            fileExecutor.execute(() -> {
                try { BoardApi.classroomFile(room, "filecancel", BoardApi.bytes(id), null, local); }
                catch (Exception ignored) {}
            });
        }
        updateFileUi(false, 0, tr("已取消文件传输。"));
    }

    private void startFileUpload() {
        final BoardSession.Connection room = activeRoom;
        final File file = stagedFile;
        final String name = stagedFileName;
        final long total = stagedFileSize;
        if (room == null || file == null || !file.exists()) return;
        fileUploading = true;
        fileCancelRequested = false;
        activeFileId = null;
        updateFileUi(true, 0, tr("正在检测传输通道…"));
        fileExecutor.execute(() -> {
            boolean useLocal = false;
            String token = null;
            try {
                useLocal = BoardApi.supportsLocalFiles(room);
                activeFileLocal = useLocal;
                long limit = useLocal ? BoardApi.FILE_LIMIT_LOCAL : BoardApi.FILE_LIMIT_RELAY;
                if (total <= 0 || total > limit) {
                    throw new IOException(useLocal ? tr("文件超过局域网直传上限（2048 MiB）。") : tr("文件超过学校中转上限（512 MiB）。"));
                }
                updateFileUi(true, 0, useLocal ? tr("局域网直传初始化…") : tr("学校中转初始化…"));
                token = BoardApi.classroomFile(room, "filebegin", BoardApi.bytes(total + "\n" + name), null, useLocal).trim();
                if (!token.matches("[a-f0-9]{32}")) throw new IOException(tr("白板未返回有效传输编号。"));
                activeFileId = token;

                byte[] idBytes = BoardApi.bytes(token);
                byte[] buf = new byte[BoardApi.FILE_CHUNK_SIZE];
                long sent = 0L;
                try (InputStream in = new FileInputStream(file)) {
                    while (sent < total) {
                        if (fileCancelRequested) throw new IOException(tr("已取消文件传输。"));
                        int want = (int) Math.min(buf.length, total - sent);
                        int n = 0;
                        while (n < want) {
                            int r = in.read(buf, n, want - n);
                            if (r < 0) break;
                            n += r;
                        }
                        if (n <= 0) break;
                        byte[] pkt = new byte[idBytes.length + n];
                        System.arraycopy(idBytes, 0, pkt, 0, idBytes.length);
                        System.arraycopy(buf, 0, pkt, idBytes.length, n);
                        BoardApi.classroomFile(room, "filechunk", pkt, (int) sent, useLocal);
                        sent += n;
                        int pct = (int) Math.min(100, (sent * 100L) / total);
                        updateFileUi(true, pct, (useLocal ? tr("局域网直传中 ") : tr("上传中 ")) + pct + "% (" + formatSize(sent) + " / " + formatSize(total) + ")");
                    }
                }
                if (fileCancelRequested) throw new IOException(tr("已取消文件传输。"));
                updateFileUi(true, 100, tr("正在等待白板保存文件…"));
                BoardApi.classroomFile(room, "filefinish", idBytes, null, useLocal);

                // 轮询保存回执（优先 fileinfo，404/400 时回退 filestatus）
                String finalMsg = pollFileReceipt(room, token, name, useLocal);
                updateFileUi(false, 100, finalMsg);
            } catch (Exception e) {
                if (token != null && fileCancelRequested) {
                    try { BoardApi.classroomFile(room, "filecancel", BoardApi.bytes(token), null, useLocal); } catch (Exception ignored) {}
                }
                updateFileUi(false, 0, error(e));
            } finally {
                fileUploading = false;
                activeFileId = null;
            }
        });
    }

    private String pollFileReceipt(BoardSession.Connection room, String id, String fallbackName, boolean local) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + (local ? 20_000L : 90_000L);
        boolean tryInfo = true;
        while (SystemClock.elapsedRealtime() < deadline) {
            String state, detail = "";
            if (tryInfo) {
                try {
                    String raw = BoardApi.classroomFile(room, "fileinfo", BoardApi.bytes(id), null, local);
                    String[] p = raw.split("\n", 2);
                    state = p[0].trim();
                    detail = p.length > 1 ? p[1].trim() : "";
                } catch (BoardApi.Failure f) {
                    if (f.code == 400 || f.code == 404) {
                        tryInfo = false;
                        state = BoardApi.classroomFile(room, "filestatus", BoardApi.bytes(id), null, local).trim();
                    } else {
                        throw f;
                    }
                }
            } else {
                state = BoardApi.classroomFile(room, "filestatus", BoardApi.bytes(id), null, local).trim();
            }
            if ("saved".equals(state)) {
                String savedName = detail.isEmpty() ? fallbackName : detail;
                return tr("已保存到白板：下载\\") + savedName;
            }
            if ("failed".equals(state)) {
                if ("disk-full".equals(detail)) return tr("保存失败：白板磁盘空间不足。");
                if ("denied".equals(detail)) return tr("保存失败：白板无权写入下载目录。");
                if ("name".equals(detail)) return tr("保存失败：文件名不适用于 Windows。");
                return tr("保存失败，请到白板检查下载目录。");
            }
            Thread.sleep(1000);
        }
        return tr("文件已上传，请到白板「下载」目录确认保存状态。");
    }

    private void updateFileUi(boolean uploading, int pct, String statusText) {
        fileUploading = uploading;
        fileProgressPct = pct;
        fileStatusText = statusText == null ? "" : statusText;
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            if (fileProgressBar != null) {
                fileProgressBar.setVisibility(uploading ? View.VISIBLE : View.GONE);
                fileProgressBar.setProgress(pct);
            }
            if (fileStatusView != null) {
                fileStatusView.setText(fileStatusText);
                fileStatusView.setVisibility(fileStatusText.isEmpty() ? View.GONE : View.VISIBLE);
            }
            if (fileSendBtn != null) fileSendBtn.setEnabled(!uploading && stagedFile != null && stagedFile.exists());
            if (fileCancelBtn != null) fileCancelBtn.setVisibility(uploading ? View.VISIBLE : View.GONE);
        });
    }

    // ==================== 标签 3：课堂（播放设置 / 任务队列 / 课堂工具）====================

    private void renderClassTab() {
        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setPadding(0, dp(8), 0, dp(2));
        final LinearLayout classSubContainer = new LinearLayout(this);
        classSubContainer.setOrientation(LinearLayout.VERTICAL);

        String[] subs = {tr("播放设置"), tr("任务队列"), tr("课堂工具")};
        final Button[] segBtns = new Button[subs.length];
        for (int i = 0; i < subs.length; i++) {
            final int idx = i;
            boolean sel = classSubTab == idx;
            segBtns[i] = styledButton(seg, subs[i], sel ? ui.accent : ui.surface, sel ? Color.WHITE : ui.ink, () -> {
                if (classSubTab != idx && movable()) {
                    int dir = idx > classSubTab ? 1 : -1;
                    classSubTab = idx;
                    for (int k = 0; k < segBtns.length; k++) {
                        boolean activeSeg = (k == classSubTab);
                        int bg = activeSeg ? ui.accent : ui.surface;
                        segBtns[k].setBackground(ui.buttonSkin(this, bg, 10, bg == ui.surface ? ui.line : 0));
                        segBtns[k].setTextColor(activeSeg ? Color.WHITE : ui.ink);
                    }
                    // 仅原地重建并动画切换「播放设置 / 任务队列 / 课堂工具」子内容区，保持顶栏与三项切换栏不动。
                    renderClassSubContent(classSubContainer);
                    BoardAppearance.animatePageSwap(classSubContainer, dir);
                }
            });
        }
        page.addView(seg, new LinearLayout.LayoutParams(-1, -2));
        page.addView(classSubContainer, new LinearLayout.LayoutParams(-1, -2));
        renderClassSubContent(classSubContainer);
    }

    // 原地切换课堂子功能区，保持顶栏与三项切换按钮不动；首次切入播放设置或任务队列时按需拉取 list4。
    private void renderClassSubContent(LinearLayout container) {
        container.removeAllViews();
        if (bottomActionBar != null) bottomActionBar.removeAllViews();
        if (!planLoaded && classSubTab != 2) {
            loadPlanData(false);
        }
        LinearLayout outerPage = page;
        page = container;
        try {
            if (classSubTab == 0) renderPrefsSubTab();
            else if (classSubTab == 1) renderTasksSubTab();
            else renderToolsSubTab();
        } finally {
            page = outerPage;
            syncBottomActionBarVisibility();
        }
    }

    private void loadPlanData(boolean showProgress) {
        if (activeRoom == null) return;
        final BoardSession.Connection room = activeRoom;
        work(showProgress ? tr("正在读取教室设置与队列…") : null, () -> BoardApi.plan(room, "list4"), raw -> {
            parseList4(raw);
            planLoaded = true;
            if (activeTab == 3 && (classSubTab == 0 || classSubTab == 1)) renderClassroomShell();
        });
    }

    private void parseList4(String raw) {
        if (raw == null || raw.isEmpty()) return;
        String[] rows = raw.trim().split("\n");
        if (rows.length == 0) return;
        String[] h = rows[0].split("\\|", -1);
        if (h.length == 11 && "B1".equals(h[0])) {
            try {
                planVersion = Integer.parseInt(h[1]);
                prefSize = Integer.parseInt(h[2]);
                prefVol = Integer.parseInt(h[3]);
                prefFace = Integer.parseInt(h[7]);
                prefRgb = Integer.parseInt(h[8]);
                prefRepeats = Integer.parseInt(h[9]);
                prefSpeed = Integer.parseInt(h[10]);
            } catch (Exception ignored) {}
        }
        scheduledTasks.clear();
        for (int i = 1; i < rows.length; i++) {
            String[] f = rows[i].split("\\|", 5);
            if (f.length != 5) continue;
            try {
                scheduledTasks.add(new ScheduledTaskItem(f[0], Long.parseLong(f[1]), Integer.parseInt(f[2]), f[3], f[4]));
            } catch (Exception ignored) {}
        }
    }

    private void renderPrefsSubTab() {
        LinearLayout box = card(tr("文字样式与朗读参数"), false);
        EditText sizeEt = input(box, tr("字号（0 自动，或 24–192）"), String.valueOf(prefSize), InputType.TYPE_CLASS_NUMBER);
        EditText volEt = input(box, tr("音量（0–100）"), String.valueOf(prefVol), InputType.TYPE_CLASS_NUMBER);
        Spinner faceSp = select(box, tr("字体"), new String[]{"微软雅黑", "宋体", "楷体", "黑体", "Arial"}, prefFace);
        EditText colorEt = input(box, tr("文字颜色（六位十六进制）"), String.format(Locale.US, "%06X", prefRgb & 0xFFFFFF), InputType.TYPE_CLASS_TEXT);
        EditText repEt = input(box, tr("默认朗读次数（1–10）"), String.valueOf(prefRepeats), InputType.TYPE_CLASS_NUMBER);
        Spinner speedSp = select(box, tr("语速"), new String[]{tr("很慢"), tr("较慢"), tr("标准"), tr("较快"), tr("很快")}, prefSpeed);

        LinearLayout btns = row(box);
        button(btns, tr("刷新读取"), false, () -> loadPlanData(true));
        button(btns, tr("保存设置"), true, () -> {
            try {
                int f = Integer.parseInt(sizeEt.getText().toString().trim());
                int v = Integer.parseInt(volEt.getText().toString().trim());
                int r = Integer.parseInt(repEt.getText().toString().trim());
                String rgb = colorEt.getText().toString().trim();
                if ((f != 0 && (f < 24 || f > 192)) || v < 0 || v > 100 || r < 1 || r > 10 || !rgb.matches("[0-9a-fA-F]{6}")) {
                    throw new IllegalArgumentException();
                }
                String cmd = "prefs4|" + planVersion + "|" + f + "|" + v + "|" + faceSp.getSelectedItemPosition()
                        + "|" + Integer.parseInt(rgb, 16) + "|" + r + "|" + speedSp.getSelectedItemPosition();
                work(tr("正在保存播放设置…"), () -> BoardApi.plan(activeRoom, cmd), raw -> {
                    parseList4(raw);
                    note(tr("白板已保存播放设置"), ui.noticeSuccess);
                    renderClassroomShell();
                });
            } catch (IllegalArgumentException e) {
                note(tr("请核对字号、颜色、音量和次数的范围"), ui.noticeError);
            }
        });

        LinearLayout voiceCard = card(tr("白板中文朗读音色"), false);
        button(voiceCard, tr("读取可用音色"), false, () -> work(tr("正在读取音色列表…"), () -> BoardApi.plan(activeRoom, "voices"), raw -> {
            String[] rows = raw.trim().split("\n");
            String[] head = rows.length > 0 ? rows[0].split("\\|") : new String[0];
            if (head.length != 3 || !"voices".equals(head[1]) || rows.length < 2) {
                note(tr("此白板未提供音色列表"), ui.noticeError);
                return;
            }
            voiceKeys = new String[rows.length - 1];
            voiceLabels = new String[rows.length - 1];
            currentVoiceKey = head[2];
            int curIdx = -1;
            for (int i = 0; i < voiceKeys.length; i++) {
                String[] f = rows[i + 1].split("\\|", 2);
                voiceKeys[i] = f.length > 0 ? f[0] : "";
                voiceLabels[i] = f.length > 1 ? f[1] : voiceKeys[i];
                if (voiceKeys[i].equals(currentVoiceKey)) curIdx = i;
            }
            new AlertDialog.Builder(this).setTitle(tr("选择本教室中文音色"))
                    .setSingleChoiceItems(voiceLabels, curIdx, (d, i) -> {
                        d.dismiss();
                        final String key = voiceKeys[i], lbl = voiceLabels[i];
                        work(tr("正在保存音色…"), () -> BoardApi.plan(activeRoom, "voice|" + key), s -> {
                            currentVoiceKey = key;
                            note(tr("已保存音色：") + lbl, ui.noticeSuccess);
                        });
                    }).setNegativeButton(tr("取消"), null).show();
        }));
    }

    private void renderTasksSubTab() {
        if (taskDueMillis <= System.currentTimeMillis()) {
            taskDueMillis = System.currentTimeMillis() + 5 * 60_000L;
        }
        if (taskEndMillis < taskDueMillis) {
            taskEndMillis = taskDueMillis + 7 * 86_400_000L;
        }
        final String[] kindCodes = {"read", "text", "readfeedback", "feedback", "photo", "audio", "photofeedback", "audiofeedback"};
        final String[] kindLabels = {
                tr("朗读文字"), tr("展示文字"), tr("朗读并请学生反馈"), tr("展示并请学生反馈"),
                tr("展示当前图片"), tr("播放当前语音"), tr("图片并请学生反馈"), tr("语音并请学生反馈")
        };

        LinearLayout addCard = card(tr("添加定时任务"), false);
        Spinner kindSp = select(addCard, tr("任务类型"), kindLabels, taskKindIdx);
        kindSp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { taskKindIdx = pos; }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        EditText textEt = input(addCard, tr("任务文字（文字类任务必填）"), taskDraftText.isEmpty() ? draft : taskDraftText, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        textEt.setSingleLine(false);
        textEt.setMinLines(2);
        textEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { taskDraftText = s.toString(); }
        });

        DateFormat df = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
        Button dueBtn = button(addCard, tr("开始时间：") + df.format(new Date(taskDueMillis)), false, () -> pickDateTime(taskDueMillis, ms -> {
            taskDueMillis = ms;
            renderClassroomShell();
        }));
        dueBtn.setAllCaps(false);

        final int[] holdSecs = {0, 10, 30, 60, 180};
        int hIdx = 0;
        for (int i = 0; i < holdSecs.length; i++) if (holdSecs[i] == taskHoldSec) hIdx = i;
        Spinner holdSp = select(addCard, tr("展示停留时长"), new String[]{tr("默认/手动"), tr("10 秒"), tr("30 秒"), tr("1 分钟"), tr("3 分钟")}, hIdx);
        holdSp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { taskHoldSec = holdSecs[pos]; }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        Spinner cycleSp = select(addCard, tr("重复周期"), new String[]{tr("仅一次"), tr("每周重复"), tr("单周重复"), tr("双周重复")}, taskCycle);
        cycleSp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (taskCycle != pos) { taskCycle = pos; renderClassroomShell(); }
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        if (taskCycle != 0) {
            SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            button(addCard, tr("截止日期：") + dayFmt.format(new Date(taskEndMillis)), false, () -> pickDateOnly(taskEndMillis, ms -> {
                taskEndMillis = ms;
                renderClassroomShell();
            }));
            LinearLayout wkRow = row(addCard);
            String[] wkNames = {tr("日"), tr("一"), tr("二"), tr("三"), tr("四"), tr("五"), tr("六")};
            for (int i = 0; i < 7; i++) {
                final int dIdx = i;
                chipButton(wkRow, wkNames[i], taskWeekdays[i], () -> {
                    taskWeekdays[dIdx] = !taskWeekdays[dIdx];
                    renderClassroomShell();
                });
            }
            EditText skipEt = input(addCard, tr("跳过日期（YYYY-MM-DD，逗号分隔）"), taskSkipDates, InputType.TYPE_CLASS_TEXT);
            skipEt.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void afterTextChanged(Editable s) { taskSkipDates = s.toString(); }
            });
        }

        button(addCard, tr("提交定时任务"), true, () -> submitScheduledTask(kindCodes[taskKindIdx], textEt.getText().toString()));

        // 当前队列列表
        LinearLayout qCard = card(tr("待执行任务队列（") + scheduledTasks.size() + "）", false);
        button(qCard, tr("刷新队列"), false, () -> loadPlanData(true));
        if (scheduledTasks.isEmpty()) {
            text(qCard, tr("暂无待执行任务。"), 13, ui.muted, false);
        } else {
            for (int i = 0; i < scheduledTasks.size(); i++) {
                final int idx = i;
                final ScheduledTaskItem item = scheduledTasks.get(i);
                LinearLayout rowBox = new LinearLayout(this);
                rowBox.setOrientation(LinearLayout.VERTICAL);
                rowBox.setBackground(ui.rounded(this, ui.field, 12));
                rowBox.setPadding(dp(10), dp(8), dp(10), dp(8));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.topMargin = dp(8);
                qCard.addView(rowBox, lp);

                text(rowBox, df.format(new Date(item.dueSec * 1000L)) + " · " + item.kind, 13, ui.ink, true);
                if (!item.preview.isEmpty()) text(rowBox, item.preview, 13, ui.muted, false);
                LinearLayout ops = row(rowBox);
                chipButton(ops, tr("接在此后"), false, () -> {
                    taskDueMillis = item.dueSec * 1000L;
                    renderClassroomShell();
                    note(tr("已将新任务开始时间对齐至该任务。"), ui.noticeProgress);
                });
                if (idx > 0 && scheduledTasks.get(idx - 1).dueSec == item.dueSec) {
                    chipButton(ops, tr("上移"), false, () -> editPlanCmd("move|" + planVersion + "|" + item.id + "|up"));
                }
                if (idx + 1 < scheduledTasks.size() && scheduledTasks.get(idx + 1).dueSec == item.dueSec) {
                    chipButton(ops, tr("下移"), false, () -> editPlanCmd("move|" + planVersion + "|" + item.id + "|down"));
                }
                chipButton(ops, tr("取消"), false, () -> editPlanCmd("drop|" + planVersion + "|" + item.id));
            }
        }
    }

    private void editPlanCmd(String cmd) {
        work(tr("正在更新队列…"), () -> BoardApi.plan(activeRoom, cmd), raw -> {
            parseList4(raw);
            note(tr("队列已更新"), ui.noticeSuccess);
            renderClassroomShell();
        });
    }

    private void submitScheduledTask(String kind, String rawText) {
        try {
            final byte[] data;
            if ("photo".equals(kind) || "photofeedback".equals(kind)) {
                if (photo == null) throw new IOException(tr("请先到媒体页选择图片。"));
                data = photo;
            } else if ("audio".equals(kind) || "audiofeedback".equals(kind)) {
                if (clip == null) throw new IOException(tr("请先到媒体页录制或选择语音。"));
                data = clip;
            } else {
                String t = rawText.trim();
                if (t.isEmpty() || t.length() > 600 || t.split("\r\n|[\r\n]", -1).length > 16) {
                    throw new IOException(tr("请输入 1 至 600 个字符，最多 16 行。"));
                }
                data = BoardApi.bytes(t);
            }
            if (taskDueMillis <= System.currentTimeMillis()) throw new IOException(tr("请选择未来的开始时间。"));
            ArrayList<Long> dates = new ArrayList<>();
            if (taskCycle == 0) {
                dates.add(taskDueMillis / 1000L);
            } else {
                Calendar startCal = Calendar.getInstance();
                startCal.setTimeInMillis(taskDueMillis);
                int h = startCal.get(Calendar.HOUR_OF_DAY), m = startCal.get(Calendar.MINUTE);
                startCal.set(Calendar.HOUR_OF_DAY, 0); startCal.set(Calendar.MINUTE, 0); startCal.set(Calendar.SECOND, 0); startCal.set(Calendar.MILLISECOND, 0);
                Calendar endCal = Calendar.getInstance();
                endCal.setTimeInMillis(taskEndMillis);
                endCal.set(Calendar.HOUR_OF_DAY, 0); endCal.set(Calendar.MINUTE, 0); endCal.set(Calendar.SECOND, 0); endCal.set(Calendar.MILLISECOND, 0);
                long span = (endCal.getTimeInMillis() - startCal.getTimeInMillis()) / 86_400_000L;
                if (span < 0 || span > 366) throw new IOException(tr("请选择一年内的截止日期。"));
                HashSet<String> skipped = new HashSet<>();
                SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
                fmt.setLenient(false);
                for (String token : taskSkipDates.split("[\\s,，]+")) {
                    if (token.isEmpty()) continue;
                    try {
                        Date d = fmt.parse(token);
                        if (d == null || !token.equals(fmt.format(d))) throw new IOException();
                        skipped.add(token);
                    } catch (Exception ex) {
                        throw new IOException(tr("跳过日期请按 YYYY-MM-DD 填写。"));
                    }
                }
                int mondayOffset = (startCal.get(Calendar.DAY_OF_WEEK) + 5) % 7;
                for (int off = 0; off <= span; off++) {
                    Calendar c = (Calendar) startCal.clone();
                    c.add(Calendar.DAY_OF_YEAR, off);
                    int dow = c.get(Calendar.DAY_OF_WEEK) - 1; // 0=Sun..6=Sat
                    if (!taskWeekdays[dow]) continue;
                    if (skipped.contains(fmt.format(c.getTime()))) continue;
                    if (taskCycle != 1 && (((mondayOffset + off) / 7) % 2) != (taskCycle - 2)) continue;
                    c.set(Calendar.HOUR_OF_DAY, h); c.set(Calendar.MINUTE, m);
                    if (c.getTimeInMillis() > System.currentTimeMillis()) dates.add(c.getTimeInMillis() / 1000L);
                }
                if (dates.isEmpty()) throw new IOException(tr("有效期内没有匹配的上课日。"));
            }
            String id = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            StringBuilder header = new StringBuilder();
            header.append(planVersion).append('|').append(id).append('|').append(dates.get(0)).append('|')
                    .append(taskHoldSec).append('|').append(dates.size() > 1 ? "~" : "").append(kind).append('\n');
            if (dates.size() > 1) {
                for (int i = 1; i < dates.size(); i++) {
                    if (i > 1) header.append(',');
                    header.append(dates.get(i));
                }
                header.append('\n');
            }
            final byte[] body = BoardApi.join(header.toString(), data);
            final int count = dates.size();
            work(tr("正在保存定时任务…"), () -> BoardApi.callText(activeRoom, "addtask", body, null, false, true), raw -> {
                parseList4(raw);
                note(tr("白板已保存 ") + count + tr(" 次任务。"), ui.noticeSuccess);
                renderClassroomShell();
            });
        } catch (Exception e) {
            note(error(e), ui.noticeError);
        }
    }

    private void renderToolsSubTab() {
        // 1. 倒计时（默认收起，点击标题栏展开三列原生滚轮与操作按钮；白板协议 K<0|1><秒数> 支持 1~86400 秒）
        LinearLayout timerCard = card(null, false);
        LinearLayout timerHead = new LinearLayout(this);
        timerHead.setOrientation(LinearLayout.HORIZONTAL);
        timerHead.setGravity(Gravity.CENTER_VERTICAL);
        timerHead.setMinimumHeight(dp(40));
        timerHead.setPadding(dp(4), dp(4), dp(4), dp(4));
        timerHead.setBackground(ui.buttonSkin(this, Color.TRANSPARENT, 10, 0));
        BoardAppearance.attachPressFeedback(timerHead);
        TextView timerTitle = text(timerHead, tr("课堂倒计时"), 14, ui.ink, true);
        timerTitle.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        final TextView timerDisplay = new TextView(this);
        timerDisplay.setTextColor(ui.accent);
        timerDisplay.setTextSize(16);
        timerDisplay.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        timerDisplay.setPadding(dp(8), 0, dp(6), 0);
        timerHead.addView(timerDisplay);
        final TextView timerChevron = new TextView(this);
        timerChevron.setText("▾");
        timerChevron.setTextColor(ui.muted);
        timerChevron.setTextSize(16);
        timerChevron.setRotation(timerExpanded ? 180f : 0f);
        timerChevron.setPadding(dp(4), 0, dp(4), 0);
        timerHead.addView(timerChevron);
        timerCard.addView(timerHead, new LinearLayout.LayoutParams(-1, -2));

        final LinearLayout timerBody = new LinearLayout(this);
        timerBody.setOrientation(LinearLayout.VERTICAL);
        timerBody.setPadding(0, dp(6), 0, 0);
        timerBody.setVisibility(timerExpanded ? View.VISIBLE : View.GONE);
        timerCard.addView(timerBody, new LinearLayout.LayoutParams(-1, -2));
        timerHead.setOnClickListener(v -> {
            timerExpanded = !timerExpanded;
            BoardAppearance.beginLayoutTransition(page);
            timerBody.setVisibility(timerExpanded ? View.VISIBLE : View.GONE);
            BoardAppearance.animateChevron(timerChevron, timerExpanded);
        });

        final int[] presets = new int[]{60, 180, 300, 600, 900, 3600, 86400};
        final Button[] presetBtns = new Button[presets.length];
        final Runnable refreshDisplay = () -> {
            int h = Math.max(0, Math.min(24, timerHours));
            int m = h >= 24 ? 0 : Math.max(0, Math.min(59, timerMinutes));
            int s = h >= 24 ? 0 : Math.max(0, Math.min(59, timerSeconds));
            timerDisplay.setText(h > 0
                    ? String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
                    : String.format(Locale.US, "%02d:%02d", m, s));
            int total = h * 3600 + m * 60 + s;
            for (int i = 0; i < presetBtns.length; i++) {
                Button b = presetBtns[i];
                if (b == null) continue;
                boolean sel = total == presets[i];
                b.setTextColor(sel ? Color.WHITE : ui.ink);
                b.setBackground(ui.buttonSkin(this, sel ? ui.accent : ui.field, 14, sel ? 0 : ui.line));
            }
        };

        HorizontalScrollView presetScroll = new HorizontalScrollView(this);
        presetScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout minsRow = new LinearLayout(this);
        minsRow.setOrientation(LinearLayout.HORIZONTAL);
        minsRow.setGravity(Gravity.CENTER_VERTICAL);
        presetScroll.addView(minsRow);
        timerBody.addView(presetScroll);

        LinearLayout wheelBox = new LinearLayout(this);
        wheelBox.setOrientation(LinearLayout.HORIZONTAL);
        wheelBox.setGravity(Gravity.CENTER);
        wheelBox.setBackground(ui.rounded(this, ui.field, 14));
        wheelBox.setPadding(dp(6), dp(4), dp(6), dp(4));
        LinearLayout.LayoutParams wheelBoxLp = new LinearLayout.LayoutParams(-1, -2);
        wheelBoxLp.setMargins(0, dp(8), 0, dp(6));
        timerBody.addView(wheelBox, wheelBoxLp);

        final NumberPicker hourPicker = new NumberPicker(this);
        final NumberPicker minPicker = new NumberPicker(this);
        final NumberPicker secPicker = new NumberPicker(this);
        final String unitH = tr("时"), unitM = tr("分"), unitS = tr("秒");
        NumberPicker[] pickers = new NumberPicker[]{hourPicker, minPicker, secPicker};
        int[] maxVals = new int[]{24, 59, 59};
        int[] curVals = new int[]{timerHours, timerMinutes, timerSeconds};
        String[] units = new String[]{unitH, unitM, unitS};
        for (int i = 0; i < 3; i++) {
            final NumberPicker np = pickers[i];
            final String u = units[i];
            np.setMinValue(0);
            np.setMaxValue(maxVals[i]);
            np.setValue(Math.max(0, Math.min(maxVals[i], curVals[i])));
            np.setWrapSelectorWheel(true);
            np.setDescendantFocusability(NumberPicker.FOCUS_BLOCK_DESCENDANTS);
            np.setFormatter(val -> String.format(Locale.US, "%02d %s", val, u));
            // 拨动滚轮时阻止外层 ScrollView 抢占竖向滑动手势。
            preventScrollIntercept(np);
            LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, dp(148), 1f);
            wheelBox.addView(np, pLp);
        }
        final Runnable applyCap = () -> {
            boolean cap = timerHours >= 24;
            if (cap) {
                timerMinutes = 0;
                timerSeconds = 0;
                minPicker.setValue(0);
                secPicker.setValue(0);
            }
            minPicker.setEnabled(!cap);
            secPicker.setEnabled(!cap);
            minPicker.setAlpha(cap ? 0.38f : 1f);
            secPicker.setAlpha(cap ? 0.38f : 1f);
        };
        for (int i = 0; i < presets.length; i++) {
            final int preset = presets[i];
            String label = preset >= 3600 ? ((preset / 3600) + tr(" 小时")) : ((preset / 60) + tr(" 分钟"));
            presetBtns[i] = chipButton(minsRow, label, false, () -> {
                timerHours = preset / 3600;
                timerMinutes = (preset % 3600) / 60;
                timerSeconds = 0;
                hourPicker.setValue(timerHours);
                minPicker.setValue(timerMinutes);
                secPicker.setValue(0);
                applyCap.run();
                refreshDisplay.run();
                pref.edit().putInt("timer_hours", timerHours).putInt("timer_minutes", timerMinutes).putInt("timer_seconds", 0).apply();
            });
        }
        applyCap.run();
        refreshDisplay.run();
        hourPicker.setOnValueChangedListener((p, oldV, newV) -> {
            timerHours = newV;
            applyCap.run();
            refreshDisplay.run();
            pref.edit().putInt("timer_hours", timerHours).putInt("timer_minutes", timerMinutes).putInt("timer_seconds", timerSeconds).apply();
        });
        minPicker.setOnValueChangedListener((p, oldV, newV) -> {
            timerMinutes = timerHours >= 24 ? 0 : newV;
            refreshDisplay.run();
            pref.edit().putInt("timer_minutes", timerMinutes).apply();
        });
        secPicker.setOnValueChangedListener((p, oldV, newV) -> {
            timerSeconds = timerHours >= 24 ? 0 : newV;
            refreshDisplay.run();
            pref.edit().putInt("timer_seconds", timerSeconds).apply();
        });

        CheckBox bellCb = new CheckBox(this);
        bellCb.setText(tr("结束时响铃"));
        bellCb.setTextColor(ui.ink);
        ui.styleText(bellCb, false);
        bellCb.setChecked(timerBell);
        bellCb.setOnCheckedChangeListener((v, c) -> {
            timerBell = c;
            pref.edit().putBoolean("timer_bell", c).apply();
        });
        timerBody.addView(bellCb);
        LinearLayout tRow = row(timerBody);
        button(tRow, tr("开始倒计时"), true, () -> {
            int h = Math.max(0, Math.min(24, hourPicker.getValue()));
            int m = h >= 24 ? 0 : Math.max(0, Math.min(59, minPicker.getValue()));
            int s = h >= 24 ? 0 : Math.max(0, Math.min(59, secPicker.getValue()));
            int total = h * 3600 + m * 60 + s;
            if (total < 1 || total > 86400) {
                note(tr("倒计时时长需在 1 秒至 24 小时之间。"), ui.noticeError);
                return;
            }
            timerHours = h;
            timerMinutes = m;
            timerSeconds = s;
            pref.edit().putInt("timer_hours", h).putInt("timer_minutes", m).putInt("timer_seconds", s).apply();
            deliverImmediate("scene", BoardApi.bytes("K" + (timerBell ? "1" : "0") + total));
        });
        button(tRow, tr("暂停/继续"), false, () -> deliverImmediate("scene", BoardApi.bytes("KP")));
        button(tRow, tr("加一分钟"), false, () -> deliverImmediate("scene", BoardApi.bytes("KA")));
        LinearLayout tRow2 = row(timerBody);
        styledButton(tRow2, tr("取消倒计时"), ui.redSoft, ui.red, () -> deliverImmediate("scene", BoardApi.bytes("KC")));

        // 试音独立放在倒计时下方，收起倒计时后仍可直接一键试播。
        LinearLayout voiceRow = row(timerCard);
        ((LinearLayout.LayoutParams) voiceRow.getLayoutParams()).topMargin = dp(4);
        button(voiceRow, tr("测试白板中文语音"), false, () -> deliverImmediate("scene", BoardApi.bytes("I同学们好，这是课堂白板中文试音。")));

        // 2. 免打扰（支持立即开启与每日定时，仅学校连接）
        if (activeRoom.isSchool()) {
            LinearLayout quietCard = card(tr("免打扰（手机当地时间）"), false);
            LinearLayout qNowRow = row(quietCard);
            button(qNowRow, tr("立即开启"), true, () -> runQuietCmd("now"));
            styledButton(qNowRow, tr("关闭免打扰"), ui.redSoft, ui.red, () -> runQuietCmd("0|0|0"));
            LinearLayout qTimeRow = row(quietCard);
            button(qTimeRow, String.format(Locale.US, tr("开始 %02d:%02d"), quietStartMin / 60, quietStartMin % 60), false, () -> {
                new TimePickerDialog(this, (v, hh, mm) -> { quietStartMin = hh * 60 + mm; renderClassroomShell(); },
                        quietStartMin / 60, quietStartMin % 60, true).show();
            });
            button(qTimeRow, String.format(Locale.US, tr("结束 %02d:%02d"), quietEndMin / 60, quietEndMin % 60), false, () -> {
                new TimePickerDialog(this, (v, hh, mm) -> { quietEndMin = hh * 60 + mm; renderClassroomShell(); },
                        quietEndMin / 60, quietEndMin % 60, true).show();
            });
            LinearLayout qActRow = row(quietCard);
            button(qActRow, tr("保存时段"), false, () -> {
                if (quietStartMin == quietEndMin) { note(tr("请选择不同的开始和结束时间。"), ui.noticeError); return; }
                int tzMin = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000;
                runQuietCmd(quietStartMin + "|" + quietEndMin + "|" + tzMin);
            });
            button(qActRow, tr("查询"), false, () -> runQuietCmd(""));
        }

        // 3. 详细播放记录（支持分页、折叠与清除）
        LinearLayout histCard = card(tr("播放记录"), false);
        LinearLayout hRow = row(histCard);
        button(hRow, tr("读取最新记录"), false, () -> loadPlaybackHistory(false));
        if (hasOlderHistory) button(hRow, tr("加载更早 30 条"), false, () -> loadPlaybackHistory(true));
        if (!playbackHistory.isEmpty()) {
            styledButton(hRow, tr("清除记录"), ui.redSoft, ui.red, () -> {
                long latest = playbackHistory.get(0).serial;
                new AlertDialog.Builder(this).setTitle(tr("清除播放记录"))
                        .setMessage(tr("将清除序号 #") + latest + tr(" 及之前的白板播放记录。")) 
                        .setPositiveButton(tr("清除"), (d, w) -> work(tr("正在清除记录…"), () -> BoardApi.plan(activeRoom, "clearlogs|" + latest), s -> {
                            playbackHistory.clear();
                            hasOlderHistory = false;
                            historyWarning = "";
                            note(tr("播放记录已清除"), ui.noticeSuccess);
                            renderClassroomShell();
                        })).setNegativeButton(tr("取消"), null).show();
            });
        }
        if (!historyWarning.isEmpty()) text(histCard, historyWarning, 12, ui.muted, false);
        if (!playbackHistory.isEmpty()) {
            int limit = historyExpanded ? playbackHistory.size() : Math.min(5, playbackHistory.size());
            for (int i = 0; i < limit; i++) {
                BoardApi.PlaybackEntry e = playbackHistory.get(i);
                LinearLayout itemBox = new LinearLayout(this);
                itemBox.setOrientation(LinearLayout.VERTICAL);
                itemBox.setBackground(ui.rounded(this, ui.field, 12));
                itemBox.setPadding(dp(10), dp(8), dp(10), dp(8));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.topMargin = dp(6);
                histCard.addView(itemBox, lp);
                text(itemBox, e.title, 13, ui.ink, true);
                text(itemBox, e.detail, 12, ui.muted, false);
                if (!e.text.isEmpty()) text(itemBox, e.text, 13, ui.ink, false);
            }
            if (playbackHistory.size() > 5) {
                button(histCard, tr(historyExpanded ? "收起记录" : "展开全部 " + playbackHistory.size() + " 条"), false, () -> {
                    historyExpanded = !historyExpanded;
                    renderClassroomShell();
                });
            }
        }

        // 4. 音频诊断
        LinearLayout diagCard = card(tr("白板音频与语音诊断"), false);
        button(diagCard, tr("读取诊断状态"), false, () -> work(tr("正在读取白板诊断…"), () -> BoardApi.plan(activeRoom, "diag"), raw -> {
            String[] s = raw.split("\\|");
            String msg = raw;
            if (s.length >= 4 && "D1".equals(s[0])) {
                msg = tr("音频输出：") + s[1] + "\n" + tr("中文语音引擎：") + s[2] + "\n" + tr("详情：") + s[3];
            }
            new AlertDialog.Builder(this).setTitle(tr("白板诊断")).setMessage(msg).setPositiveButton(tr("关闭"), null).show();
            note("", ui.noticeProgress);
        }));
    }

    private void runQuietCmd(String cmd) {
        work(tr("正在同步免打扰设置…"), () -> BoardApi.callText(activeRoom, "quiet", BoardApi.bytes(cmd), null, false, false), raw -> {
            if (cmd.isEmpty()) {
                String[] p = raw.split("\\|");
                if (p.length >= 3) {
                    int a = Integer.parseInt(p[0]), b = Integer.parseInt(p[1]), tz = Integer.parseInt(p[2]);
                    boolean manual = p.length >= 4 && !"0".equals(p[3].trim());
                    String daily = a == b ? "" : String.format(Locale.US, tr("%02d:%02d 至 %02d:%02d（UTC%+d分）"), a / 60, a % 60, b / 60, b % 60, tz);
                    if (manual) {
                        note(daily.isEmpty() ? tr("免打扰已立即开启（直到手动关闭）。") : (tr("免打扰已立即开启；每日 ") + daily), ui.noticeSuccess);
                    } else if (daily.isEmpty()) {
                        note(tr("免打扰已关闭。"), ui.noticeSuccess);
                    } else {
                        note(tr("免打扰：") + daily, ui.noticeSuccess);
                    }
                } else {
                    note(raw, ui.noticeProgress);
                }
            } else if ("now".equals(cmd)) {
                note(tr("免打扰已立即开启，直到手动关闭。"), ui.noticeSuccess);
            } else if ("0|0|0".equals(cmd)) {
                note(tr("免打扰已关闭。"), ui.noticeSuccess);
            } else {
                note(tr("白板免打扰设置已保存。"), ui.noticeSuccess);
            }
        });
    }

    private void loadPlaybackHistory(boolean more) {
        final BoardSession.Connection room = activeRoom;
        final ArrayList<BoardApi.PlaybackEntry> base = more ? new ArrayList<>(playbackHistory) : new ArrayList<>();
        final int targetCount = more ? base.size() + 30 : 30;
        work(tr("正在读取播放记录…"), () -> {
            ArrayList<BoardApi.PlaybackEntry> items = new ArrayList<>(base);
            ArrayList<String> notices = new ArrayList<>();
            boolean older = true;
            while (items.size() < targetCount && older) {
                long cursor = items.isEmpty() ? 0 : items.get(items.size() - 1).serial - 1;
                String raw;
                try {
                    if (cursor > 0) raw = BoardApi.plan(room, "receipts2|" + cursor);
                    else if (room.isSchool()) raw = BoardApi.callText(room, "receiptdetails", new byte[0], null, true, true);
                    else raw = BoardApi.plan(room, "receipts2");
                } catch (BoardApi.Failure f) {
                    if (f.code == 400 || f.code == 404) {
                        if (cursor > 0) { older = false; break; }
                        raw = BoardApi.plan(room, "receipts");
                    } else {
                        throw f;
                    }
                }
                String[] rows = raw.trim().split("\n");
                if (rows.length == 0 || (!rows[0].startsWith("H1|") && !rows[0].startsWith("H2|"))) {
                    throw new IOException(tr("无法读取播放记录。"));
                }
                boolean detailed = rows[0].startsWith("H2|");
                if (rows[0].endsWith("|1")) notices.add(tr("白板暂时无法将记录写入磁盘。"));
                if (!detailed) notices.add(tr("当前白板或服务器提供旧版记录，文字仅保留摘要。"));
                ArrayList<BoardApi.PlaybackEntry> batch = new ArrayList<>();
                for (int i = 1; i < rows.length; i++) {
                    BoardApi.PlaybackEntry e = BoardApi.PlaybackEntry.parse(rows[i], detailed);
                    if (e != null) batch.add(e);
                }
                if (cursor > 0 && !batch.isEmpty() && batch.get(0).serial != cursor) { older = false; break; }
                items.addAll(batch);
                older = detailed && !batch.isEmpty() && batch.get(batch.size() - 1).serial > 1;
            }
            if (items.isEmpty()) notices.add(tr("暂无播放记录。"));
            return new Object[]{items, older, TextUtils.join("\n", notices)};
        }, res -> {
            playbackHistory.clear();
            @SuppressWarnings("unchecked")
            ArrayList<BoardApi.PlaybackEntry> list = (ArrayList<BoardApi.PlaybackEntry>) res[0];
            playbackHistory.addAll(list);
            hasOlderHistory = (Boolean) res[1];
            historyWarning = (String) res[2];
            historyExpanded = more;
            note("", ui.noticeProgress);
            renderClassroomShell();
        });
    }

    // ==================== 通用动作、录音、素材库、分享接收与前台消息弹窗 ====================

    private void submitAction(String action, byte[] payload) {
        if (activeRoom == null) return;
        final BoardSession.Connection room = activeRoom;
        final int expiry = BoardSession.getExpiry(this);
        work(tr("正在发送…"), () -> BoardApi.submit(room, action, payload, expiry), msg -> {
            note(msg, ui.noticeSuccess);
            refreshState();
        });
    }

    private void deliverImmediate(String action, byte[] payload) {
        if (activeRoom == null) return;
        final BoardSession.Connection room = activeRoom;
        work(tr("正在发送…"), () -> BoardApi.deliver(room, action, payload), reply -> {
            note(tr("白板已确认接收"), ui.noticeSuccess);
            refreshState();
        });
    }

    private void refreshState() {
        if (!active || checkingPresence || headerStatusView == null || activeRoom == null) return;
        final BoardSession.Connection room = activeRoom;
        final TextView dest = headerStatusView;
        checkingPresence = true;
        presenceExecutor.execute(() -> {
            String label, fb = "";
            try {
                String st = BoardApi.status(room);
                label = stateLabel(st);
                if (!st.startsWith("offline")) {
                    try {
                        String f = BoardApi.plan(room, "feedback");
                        if (f.startsWith("B1|")) fb = f.substring(3);
                    } catch (Exception ignored) {}
                }
            } catch (Exception e) {
                label = tr("状态未知 · 请检查连接或班级授权");
            }
            final String finalLabel = label, finalFb = fb;
            runOnUiThread(() -> {
                checkingPresence = false;
                if (!active || isDestroyed() || isFinishing()) return;
                if (dest == headerStatusView && activeRoom != null && activeRoom.base.equals(room.base)) {
                    latestStatusText = finalLabel;
                    dest.setText(finalLabel);
                    dest.setTextColor(finalLabel.contains("在线") ? ui.green : finalLabel.contains("离线") ? ui.red : ui.muted);
                    latestFeedback = finalFb;
                    updateFeedbackCard();
                }
            });
        });
    }

    private void pollInboxForeground() {
        if (checkingInbox || !active || activeRoom == null || activeInboxDialog != null) return;
        if (BoardSession.schoolRooms(this).isEmpty()) return;
        checkingInbox = true;
        inboxExecutor.execute(() -> {
            final InboxPushManager.PollOutcome outcome = InboxPushManager.poll(this, false, false);
            runOnUiThread(() -> {
                checkingInbox = false;
                if (!active || isDestroyed() || isFinishing()) return;
                if (outcome.roomsUpdated) reloadStore();
                if (outcome.newItems.isEmpty()) {
                    InboxPushManager.commitCursors(this, outcome.pendingCursors);
                    return;
                }
                showForegroundInboxDialog(outcome);
            });
        });
    }

    private void showForegroundInboxDialog(final InboxPushManager.PollOutcome outcome) {
        if (activeInboxDialog != null && activeInboxDialog.isShowing()) return;
        final BoardApi.InboxItem latest = outcome.newItems.get(outcome.newItems.size() - 1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < outcome.newItems.size(); i++) {
            BoardApi.InboxItem item = outcome.newItems.get(i);
            if (i > 0) sb.append("\n\n");
            sb.append(item.source.label()).append("\n").append(item.text);
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(4));
        TextView msgTv = text(box, sb.toString(), 15, ui.ink, false);
        msgTv.setTextIsSelectable(true);
        final EditText replyEt = input(box, tr("快速回复到 ") + latest.source.label(), "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        replyEt.setSingleLine(false);
        replyEt.setMinLines(2);
        quickReplyEditor = replyEt;

        final CheckBox fsCb = new CheckBox(this);
        fsCb.setText(tr("白板全屏展示此回复"));
        fsCb.setTextColor(ui.ink);
        ui.styleText(fsCb, false);
        box.addView(fsCb);

        LinearLayout utilRow = row(box);
        chipButton(utilRow, tr("语音输入"), false, () -> dictate(REQ_DICTATE_QUICK_REPLY, tr("请口述回复内容")));
        chipButton(utilRow, tr("打开消息中心"), false, () -> {
            InboxPushManager.commitCursors(this, outcome.pendingCursors);
            if (activeInboxDialog != null) activeInboxDialog.dismiss();
            openInbox(latest.source);
        });

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(tr("新白板消息"))
                .setView(box)
                .setNegativeButton(tr("知道了"), (d, w) -> InboxPushManager.commitCursors(this, outcome.pendingCursors))
                .setPositiveButton(tr("发送回复"), null)
                .create();
        dlg.setOnDismissListener(d -> {
            if (activeInboxDialog == dlg) activeInboxDialog = null;
            if (quickReplyEditor == replyEt) quickReplyEditor = null;
        });
        activeInboxDialog = dlg;
        dlg.show();
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String text = replyEt.getText().toString().trim();
            if (text.isEmpty()) {
                InboxPushManager.commitCursors(this, outcome.pendingCursors);
                dlg.dismiss();
                return;
            }
            final String nonce = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            final boolean full = fsCb.isChecked();
            InboxPushManager.commitCursors(this, outcome.pendingCursors);
            dlg.dismiss();
            work(tr("正在发送回复…"), () -> {
                BoardApi.sendReply(latest.source, latest.id, nonce, text, full);
                return full ? tr("白板已确认全屏展示回复。") : tr("回复已发送。");
            }, m -> note(m, ui.noticeSuccess));
        });
    }

    private void beginRecord() {
        if (!movable()) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERM_REC_AUDIO);
            return;
        }
        stopPlayer();
        recording.set(true);
        recStart = SystemClock.elapsedRealtime();
        work(tr("正在录音，点“结束录音”后可试听或发送。"), () -> {
            try { return BoardMedia.record(recording); }
            finally { recording.set(false); }
        }, data -> {
            clip = data;
            double sec = Math.max(0, (data.length - 44) / 48000.0);
            String lbl = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + String.format(Locale.CHINA, " · %.1f秒", sec);
            recentClips.add(0, new RecordedClip(lbl, data));
            while (recentClips.size() > 8) recentClips.remove(recentClips.size() - 1);
            renderClassroomShell();
            note(tr("录音已准备，可先试听或发送"), ui.noticeSuccess);
        });
        renderClassroomShell();
    }

    private void addRecBanner(LinearLayout box, Button btn) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(ui.rounded(this, ui.redSoft, 12));
        bar.setPadding(dp(12), dp(10), dp(12), dp(10));
        TextView dot = new TextView(this);
        dot.setText("●");
        dot.setTextColor(ui.red);
        dot.setTextSize(15);
        TextView label = new TextView(this);
        label.setTextColor(ui.red);
        label.setTextSize(14);
        ui.styleText(label, true);
        label.setPadding(dp(8), 0, dp(8), 0);
        label.setText(tr("正在录音 00:00 / 02:00"));
        final int[] hist = new int[12];
        View meter = new View(this) {
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
                p.setColor(ui.red);
                float w = getWidth() / (float) hist.length, h = getHeight();
                float r = dp(2);
                for (int i = 0; i < hist.length; i++) {
                    float bh = Math.max(dp(3), h * hist[i] / 100f), x = i * w + w * 0.2f;
                    c.drawRoundRect(x, (h - bh) / 2f, x + w * 0.6f, (h + bh) / 2f, r, r, p);
                }
            }
        };
        bar.addView(dot);
        bar.addView(label);
        bar.addView(meter, new LinearLayout.LayoutParams(0, dp(24), 1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        box.addView(bar, box.indexOfChild(btn), lp);
        handler.post(new Runnable() {
            int n;
            @Override public void run() {
                if (n++ > 2 && !bar.isAttachedToWindow()) return;
                if (!recording.get()) {
                    bar.setVisibility(View.GONE);
                    return;
                }
                long sec = Math.max(0, (SystemClock.elapsedRealtime() - recStart) / 1000);
                String t = String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60);
                label.setText(String.format(Locale.getDefault(), "%s%s / 02:00", tr("正在录音 "), t));
                btn.setText(String.format(Locale.getDefault(), "%s%s", tr("■ 结束录音 "), t));
                dot.setAlpha(n % 6 < 3 ? 1f : 0.25f);
                System.arraycopy(hist, 1, hist, 0, hist.length - 1);
                hist[hist.length - 1] = Math.max(4, BoardMedia.recordPeak);
                meter.invalidate();
                handler.postDelayed(this, 150);
            }
        });
    }

    private void stopPlayer() {
        if (player != null) {
            try { player.release(); } catch (Exception ignored) {}
            player = null;
        }
    }

    private void previewClip() {
        if (!movable()) return;
        if (player != null) {
            stopPlayer();
            note(tr("试听已停止"), ui.noticeProgress);
            return;
        }
        if (clip == null) {
            note(tr("请先录音或选择音频"), ui.noticeError);
            return;
        }
        try {
            File f = new File(getCacheDir(), "preview.wav");
            try (FileOutputStream out = new FileOutputStream(f)) { out.write(clip); }
            player = new MediaPlayer();
            player.setDataSource(f.getAbsolutePath());
            player.setOnCompletionListener(p -> { stopPlayer(); note(tr("试听结束"), ui.noticeProgress); });
            player.setOnErrorListener((p, w, x) -> { stopPlayer(); note(tr("试听失败"), ui.noticeError); return true; });
            player.prepare();
            player.start();
            note(tr("正在手机上试听"), ui.noticeProgress);
        } catch (Exception e) {
            stopPlayer();
            note(error(e), ui.noticeError);
        }
    }

    private void addShelfButtons(LinearLayout box, boolean voice) {
        final String kind = voice ? "语音" : "文字";
        String scopeKey = activeRoom != null ? activeRoom.base : (stagedOrigin + "|" + stagedUser);
        final File dir = new File(getFilesDir(), "shelf-" + BoardSession.sha256Hex(scopeKey).substring(0, 16) + "/" + kind);
        LinearLayout r = row(box);
        button(r, tr(voice ? "保存常用语音" : "保存常用文字"), false, () -> {
            if (!movable()) return;
            final byte[] bytes;
            try {
                bytes = voice ? clip : BoardApi.bytes(validText());
                if (bytes == null) throw new IOException(tr("请先准备语音"));
            } catch (Exception ex) {
                note(error(ex), ui.noticeError);
                return;
            }
            EditText nameEt = new EditText(this);
            nameEt.setSingleLine();
            new AlertDialog.Builder(this).setTitle(tr("素材名称")).setView(nameEt)
                    .setNegativeButton(tr("取消"), null)
                    .setPositiveButton(tr("保存"), (dlg, id) -> {
                        String n = nameEt.getText().toString().trim();
                        if (n.isEmpty() || n.length() > 40 || n.contains("/") || n.startsWith(".")) {
                            note(tr("名称无效，最长 40 字"), ui.noticeError);
                            return;
                        }
                        work(tr("正在保存…"), () -> {
                            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException(tr("无法创建素材库"));
                            File dest = new File(dir, n);
                            if (dest.exists()) throw new IOException(tr("名称已存在"));
                            File tmp = File.createTempFile(".saving", null, dir);
                            try {
                                try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(bytes); }
                                if (!tmp.renameTo(dest)) throw new IOException(tr("保存失败"));
                            } finally {
                                tmp.delete();
                            }
                            return n;
                        }, saved -> note(tr("已保存：") + saved, ui.noticeSuccess));
                    }).show();
        });
        button(r, tr(voice ? "载入常用语音" : "载入常用文字"), false, () -> {
            if (!movable()) return;
            String[] list = dir.list((d, n) -> !n.startsWith("."));
            if (list == null || list.length == 0) {
                note(tr(voice ? "尚未保存常用语音" : "尚未保存常用文字"), ui.noticeProgress);
                return;
            }
            Arrays.sort(list);
            new AlertDialog.Builder(this).setTitle(tr("选择素材")).setItems(list, (dialog, i) -> work(tr("正在载入…"), () -> {
                File file = new File(dir, list[i]);
                if (file.length() > 30_000_000L) throw new IOException(tr("素材过大"));
                byte[] bytes = new byte[(int) file.length()];
                try (DataInputStream in = new DataInputStream(new FileInputStream(file))) { in.readFully(bytes); }
                return bytes;
            }, bytes -> {
                if (voice) {
                    stopPlayer();
                    clip = bytes;
                    renderClassroomShell();
                } else if (editor != null) {
                    editor.setText(new String(bytes, StandardCharsets.UTF_8));
                }
                note(tr("已载入：") + list[i], ui.noticeSuccess);
            })).show();
        });
    }

    private void pickDocument(String mime, int code) {
        if (!movable()) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE);
        if (mime.contains(",")) {
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, mime.split(","));
        } else {
            intent.setType(mime);
        }
        try {
            startActivityForResult(intent, code);
        } catch (ActivityNotFoundException e) {
            note(tr("没有可用的文件选择器"), ui.noticeError);
        }
    }

    private Intent cameraShot() throws ActivityNotFoundException {
        File f = new File(getCacheDir(), "classboard-capture.jpg");
        if (f.exists() && !f.delete()) throw new ActivityNotFoundException("无法准备拍照");
        Uri uri = Uri.parse("content://" + getPackageName() + ".capture/photo");
        Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, uri);
        intent.setClipData(ClipData.newRawUri("photo", uri));
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return intent;
    }

    private boolean handleIncomingShare(Intent intent) {
        if (intent == null) return false;
        String act = intent.getAction();
        if (!Intent.ACTION_SEND.equals(act) && !Intent.ACTION_VIEW.equals(act)) return false;
        Uri uri = Intent.ACTION_SEND.equals(act) ? intent.getParcelableExtra(Intent.EXTRA_STREAM) : intent.getData();
        if (uri == null) return false;
        String mime = intent.getType();
        if (mime == null) mime = getContentResolver().getType(uri);
        if (mime == null) mime = "*/*";
        if (mime.startsWith("image/")) {
            activeTab = 2;
            mediaSubTab = 0;
            work(tr("正在导入分享图片…"), () -> BoardMedia.jpeg(this, uri), v -> {
                photo = v;
                renderClassroomShell();
                note(tr("已导入分享图片，可预览或发送到白板"), ui.noticeSuccess);
            });
            return true;
        }
        if (mime.startsWith("audio/")) {
            activeTab = 2;
            mediaSubTab = 1;
            work(tr("正在导入分享音频…"), () -> BoardMedia.decode(this, uri), v -> {
                clip = v;
                renderClassroomShell();
                note(tr("已导入分享音频"), ui.noticeSuccess);
            });
            return true;
        }
        activeTab = 2;
        mediaSubTab = 2;
        stageUriToFile(uri);
        return true;
    }

    private void stageUriToFile(Uri uri) {
        work(tr("正在准备文件…"), () -> {
            String name = queryDisplayName(uri);
            File dir = new File(getCacheDir(), "staged_files");
            if (!dir.isDirectory()) dir.mkdirs();
            File dest = new File(dir, "upload-" + System.currentTimeMillis() + ".bin");
            long size = 0L;
            try (InputStream in = getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(dest)) {
                if (in == null) throw new IOException(tr("无法读取所选文件"));
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    size += n;
                }
            }
            return new Object[]{dest, name, size};
        }, res -> {
            if (stagedFile != null && stagedFile.exists()) stagedFile.delete();
            stagedFile = (File) res[0];
            stagedFileName = (String) res[1];
            stagedFileSize = (Long) res[2];
            fileStatusText = "";
            renderClassroomShell();
            note(tr("已就绪：") + stagedFileName, ui.noticeSuccess);
        });
    }

    private String queryDisplayName(Uri uri) {
        String fallback = "classboard-file";
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Exception ignored) {}
        String seg = uri.getLastPathSegment();
        return (seg != null && !seg.trim().isEmpty()) ? seg.trim() : fallback;
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    private void pickDateTime(long initialMs, Done<Long> onPicked) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(initialMs);
        new DatePickerDialog(this, (v, y, m, d) -> {
            Calendar chosen = Calendar.getInstance();
            chosen.set(y, m, d, c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), 0);
            new TimePickerDialog(this, (tv, hh, mm) -> {
                chosen.set(Calendar.HOUR_OF_DAY, hh);
                chosen.set(Calendar.MINUTE, mm);
                onPicked.show(chosen.getTimeInMillis());
            }, c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), true).show();
        }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).show();
    }

    private void pickDateOnly(long initialMs, Done<Long> onPicked) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(initialMs);
        new DatePickerDialog(this, (v, y, m, d) -> {
            Calendar chosen = Calendar.getInstance();
            chosen.set(y, m, d, 0, 0, 0);
            onPicked.show(chosen.getTimeInMillis());
        }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).show();
    }

    private String readClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) return "";
        ClipData cd = cm.getPrimaryClip();
        if (cd == null || cd.getItemCount() == 0) return "";
        CharSequence cs = cd.getItemAt(0).coerceToText(this);
        return cs == null ? "" : cs.toString();
    }

    private void writeClipboard(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("classboard", text));
            toast(tr("已复制到剪贴板"));
        }
    }

    // ==================== 桌面快捷方式与语音输入 ====================

    private String shortcutAction(Intent intent) {
        if (intent == null) return null;
        String action = intent.getAction();
        if (action == null || !action.startsWith(SHORTCUT_PREFIX)) return null;
        String name = action.substring(SHORTCUT_PREFIX.length());
        switch (name) {
            case "inbox": case "preview": case "switch_class": case "send_text": return name;
            default: return null;
        }
    }

    private void runShortcut() {
        if (!active || busy || recording.get() || activeRoom == null || pendingShortcut == null) return;
        String action = pendingShortcut;
        pendingShortcut = null;
        if ("inbox".equals(action)) { openInbox(activeRoom); return; }
        if ("switch_class".equals(action)) { showRoomMenu(); return; }
        if ("preview".equals(action)) { openCall(true); return; }
        shortcutTextDialog();
    }

    private void shortcutTextDialog() {
        final BoardSession.Connection target = activeRoom;
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(dp(20), 0, dp(20), 0);
        final EditText et = new EditText(this);
        et.setHint(tr("输入或口述文字"));
        et.setMinLines(2);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        fields.addView(et, new LinearLayout.LayoutParams(-1, -2));
        final CheckBox readCb = new CheckBox(this);
        readCb.setText(tr("同时朗读"));
        readCb.setChecked(true);
        fields.addView(readCb);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(tr("发给 ") + target.label())
                .setView(fields)
                .setNegativeButton(tr("取消"), null)
                .setNeutralButton(tr("语音输入"), null)
                .setPositiveButton(tr("发送"), null)
                .create();
        dialog.setOnDismissListener(d -> { if (shortcutEditor == et) shortcutEditor = null; });
        dialog.show();
        shortcutEditor = et;
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> dictate(REQ_DICTATE_SHORTCUT, tr("请口述要发送的文字")));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String value = et.getText().toString().trim();
            if (value.isEmpty() || value.length() > 600 || value.split("\r\n|[\r\n]", -1).length > 16) {
                et.setError(tr("请输入 1 至 600 个字符，最多 16 行。"));
                return;
            }
            dialog.dismiss();
            submitAction(readCb.isChecked() ? "read" : "text", BoardApi.bytes(value));
        });
    }

    private void dictate(int request, String prompt) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingDictateRequest = request;
            pendingDictatePrompt = prompt == null ? "" : prompt;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERM_DICTATE);
            return;
        }
        String origin = (activeRoom != null && activeRoom.isSchool() && activeRoom.serverOrigin() != null)
                ? activeRoom.serverOrigin() : "";
        OfflineAsrManager.showDictateDialog(this, prompt, origin, spoken -> handleDictatedText(request, spoken));
    }

    private void handleDictatedText(int req, String spoken) {
        if (spoken == null) return;
        String trimmed = spoken.trim();
        if (trimmed.isEmpty()) return;
        if (req == REQ_DICTATE_CLASS) selectSpokenClass(trimmed);
        else if (req == REQ_DICTATE_SHORTCUT && shortcutEditor != null) shortcutEditor.setText(trimmed);
        else if (req == REQ_DICTATE_DRAFT && editor != null) {
            String cur = editor.getText().toString();
            String next = cur.isEmpty() ? trimmed : (cur + "\n" + trimmed);
            editor.setText(next);
        } else if (req == REQ_DICTATE_QUICK_REPLY && quickReplyEditor != null) {
            String cur = quickReplyEditor.getText().toString();
            String next = cur.isEmpty() ? trimmed : (cur + " " + trimmed);
            quickReplyEditor.setText(next);
        }
    }

    private void selectSpokenClass(String query) {
        String value = query.trim();
        BoardSession.Connection matched = null;
        for (BoardSession.Connection c : store.rooms) {
            if (value.equalsIgnoreCase(c.label()) || value.equalsIgnoreCase(c.name)
                    || (c.roomId() != null && value.equalsIgnoreCase(c.roomId()))) {
                if (matched != null) { toast(tr("有多个班级匹配，请从列表选择。")); showRoomMenu(); return; }
                matched = c;
            }
        }
        if (matched == null) { toast(tr("找不到这个班级，请从列表选择。")); showRoomMenu(); return; }
        BoardSession.setActiveConnection(this, matched);
        reloadStore();
        planLoaded = false;
        renderClassroomShell();
    }

    @Override public void onRequestPermissionsResult(int req, String[] permissions, int[] result) {
        super.onRequestPermissionsResult(req, permissions, result);
        boolean granted = result.length > 0 && result[0] == PackageManager.PERMISSION_GRANTED;
        if (req == PERM_REC_AUDIO) {
            if (granted) beginRecord();
            else note(tr("录音需要麦克风权限"), ui.noticeError);
        } else if (req == PERM_LIVE_SPEECH) {
            if (granted && activeRoom != null) LiveSpeechSession.get().start(activeRoom);
            else note(tr("实时讲话需要麦克风权限"), ui.noticeError);
        } else if (req == PERM_DICTATE) {
            if (granted && pendingDictateRequest != 0) {
                int reqCode = pendingDictateRequest;
                String promptText = pendingDictatePrompt;
                pendingDictateRequest = 0;
                pendingDictatePrompt = "";
                dictate(reqCode, promptText);
            } else {
                pendingDictateRequest = 0;
                pendingDictatePrompt = "";
                toast(tr("语音转文字需要麦克风权限"));
            }
        } else if (req == PERM_NOTIFICATIONS) {
            InboxPushManager.syncPushState(this);
        }
    }

    @Override protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req == REQ_SETTINGS) {
            if (result == RESULT_OK) {
                reloadStore();
                showingConnectScreen = (activeRoom == null);
                // 延迟到主线程下一帧再重建，避免在 onActivityResult 恢复前同步 recreate 触发卡死。
                handler.post(() -> {
                    if (!isFinishing() && !isDestroyed()) recreate();
                });
            }
            return;
        }
        if (req == REQ_QR) {
            if (result == RESULT_OK && data != null) {
                String qr = data.getStringExtra("qr");
                if (qr != null && !qr.trim().isEmpty()) applyQrPayload(qr.trim());
            }
            return;
        }
        if (req == REQ_DICTATE_CLASS || req == REQ_DICTATE_SHORTCUT || req == REQ_DICTATE_DRAFT || req == REQ_DICTATE_QUICK_REPLY) {
            if (result == RESULT_OK && data != null) {
                ArrayList<String> phrases = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (phrases != null && !phrases.isEmpty()) handleDictatedText(req, phrases.get(0));
            }
            return;
        }
        if (req == REQ_CAMERA) {
            Uri uri = Uri.parse("content://" + getPackageName() + ".capture/photo");
            revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            File f = new File(getCacheDir(), "classboard-capture.jpg");
            if (result == RESULT_OK) {
                work(tr("正在读取拍照原图…"), () -> {
                    try { return BoardMedia.jpeg(this, uri); }
                    finally { f.delete(); }
                }, v -> {
                    photo = v;
                    renderClassroomShell();
                    note(tr("拍照图片已准备"), ui.noticeSuccess);
                });
            } else {
                f.delete();
            }
            return;
        }
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (req == REQ_PICK_PHOTO) {
            work(tr("正在读取图片…"), () -> BoardMedia.jpeg(this, uri), v -> {
                photo = v;
                renderClassroomShell();
                note(tr("图片已准备，可预览后发送"), ui.noticeSuccess);
            });
        } else if (req == REQ_ADD_COLLAGE) {
            work(tr("正在读取图片…"), () -> BoardMedia.jpeg(this, uri), v -> {
                if (collage.size() < 9) collage.add(v);
                renderClassroomShell();
            });
        } else if (req == REQ_PICK_AUDIO) {
            work(tr("正在转换音频…"), () -> BoardMedia.decode(this, uri), v -> {
                clip = v;
                renderClassroomShell();
                note(tr("音频已准备"), ui.noticeSuccess);
            });
        } else if (req == REQ_SAVE_WAV && clip != null) {
            final byte[] wav = clip;
            work(tr("正在保存 WAV…"), () -> {
                try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                    if (out == null) throw new IOException(tr("无法写入文件"));
                    out.write(wav);
                }
                return tr("已保存 WAV 文件");
            }, m -> note(m, ui.noticeSuccess));
        } else if (req == REQ_PICK_FILE || req == REQ_PICK_GALLERY_MEDIA) {
            stageUriToFile(uri);
        }
    }

    private void applyQrPayload(String qr) {
        if (qr.startsWith("http://")) {
            Uri u = Uri.parse(qr);
            String pin = u.getQueryParameter("pin");
            if (pin == null || pin.trim().isEmpty()) pin = u.getFragment();
            if (pin != null) pin = pin.trim();
            String clean = "http://" + u.getAuthority();
            stagedLanAddr = clean;
            if (pin != null && !pin.isEmpty()) stagedLanPin = pin;
            renderConnectScreen();
            if (connectLanAddrField != null) connectLanAddrField.setText(clean);
            if (connectLanPinField != null && pin != null && !pin.isEmpty()) connectLanPinField.setText(pin);
            note(tr("已识别局域网白板地址，请核对配对码后连接。"), ui.noticeSuccess);
        } else if (qr.startsWith("https://")) {
            stagedOrigin = qr;
            renderConnectScreen();
            if (connectHostField != null) connectHostField.setText(qr);
            note(tr("已识别学校服务器地址，请输入账号密码登录。"), ui.noticeSuccess);
        } else {
            note(tr("未识别的二维码内容：") + qr, ui.noticeError);
        }
    }

    @Override public void onBackPressed() {
        if (!movable()) return;
        if (showingConnectScreen && activeRoom != null) {
            showingConnectScreen = false;
            renderClassroomShell();
            return;
        }
        super.onBackPressed();
    }
}
