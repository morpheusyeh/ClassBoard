// 白板消息中心（对齐 iOS NativeInbox / ConversationView / InboxImagePreview）：
// 汇总授权教室历史对话、支持按最新来信置顶、双向分页、原图缩放保存、引用/全屏回复、语音听写、已读回执与按班清空。
package school.classboard.teacher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognizerIntent;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.text.util.Linkify;
import android.view.*;
import android.widget.*;
import java.io.IOException;
import java.io.OutputStream;
import java.text.DateFormat;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class InboxActivity extends AppearanceActivity {
    private static final int REQ_DICTATE = 41;
    private static final int REQ_SAVE_PHOTO = 42;
    private static final int PERM_DICTATE = 43;

    private static final class ClassroomInbox {
        final BoardSession.Connection source;
        ArrayList<BoardApi.InboxItem> entries;
        ArrayList<BoardApi.ReplyRecord> replies;
        boolean complete;

        ClassroomInbox(BoardSession.Connection source) {
            this.source = source;
        }

        long latestIncomingTime() {
            if (entries == null || entries.isEmpty()) return -1L;
            long max = -1L;
            for (BoardApi.InboxItem e : entries) if (e.timeSec > max) max = e.timeSec;
            return max;
        }

        long latestIncomingId() {
            if (entries == null || entries.isEmpty()) return 0L;
            long max = 0L;
            for (BoardApi.InboxItem e : entries) if (e.id > max) max = e.id;
            return max;
        }

        long latestOutgoingId() {
            if (replies == null || replies.isEmpty()) return 0L;
            long max = 0L;
            for (BoardApi.ReplyRecord r : replies) if (r.id > max) max = r.id;
            return max;
        }

        BoardApi.InboxItem latestEntry() {
            if (entries == null || entries.isEmpty()) return null;
            BoardApi.InboxItem best = entries.get(0);
            for (BoardApi.InboxItem e : entries) if (e.id > best.id) best = e;
            return best;
        }

        ArrayList<ConvMsg> conversation() {
            ArrayList<ConvMsg> list = new ArrayList<>();
            if (entries != null) for (BoardApi.InboxItem e : entries) list.add(new ConvMsg(e, null));
            if (replies != null) for (BoardApi.ReplyRecord r : replies) list.add(new ConvMsg(null, r));
            Collections.sort(list, (a, b) -> {
                if (a.timeSec != b.timeSec) return Long.compare(a.timeSec, b.timeSec);
                if (a.outgoing != b.outgoing) return a.outgoing ? 1 : -1;
                return Long.compare(a.seq, b.seq);
            });
            return list;
        }
    }

    private static final class ConvMsg {
        final BoardApi.InboxItem incoming;
        final BoardApi.ReplyRecord outgoingRecord;
        final boolean outgoing;
        final long seq;
        final long timeSec;
        final String text;

        ConvMsg(BoardApi.InboxItem in, BoardApi.ReplyRecord out) {
            this.incoming = in;
            this.outgoingRecord = out;
            this.outgoing = out != null;
            this.seq = outgoing ? out.id : in.id;
            this.timeSec = outgoing ? out.timeSec : in.timeSec;
            this.text = outgoing ? out.text : in.text;
        }
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ExecutorService pollExec = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private BoardSession.Connection currentRoom;
    private final ArrayList<ClassroomInbox> classrooms = new ArrayList<>();
    private final HashSet<Long> hiddenIds = new HashSet<>();
    private ClassroomInbox openClassroom;
    private int visibleCount = 30;
    private int historyVersion = 0;
    private boolean loading = true, refreshing, sending, expanding, policyBusy;
    private Boolean messagePolicy;
    private String policyError = "", listError = "", windowStatus = "正在读取白板窗口状态…", convStatus = "", lastReplyStamp;
    private int convStatusTone = 0; // 0=progress 1=success 2=error
    private BoardApi.InboxItem quotedEntry;
    private String replyDraft = "", pendingNonce;
    private boolean fullScreenReply;
    private byte[] savingPhotoBytes;
    private long savingPhotoSeq;
    private EditText replyInput;
    private TextView windowStatusView, convStatusView, charCountView;
    private ScrollView convScroll;
    private float edgeDownX, edgeDownY;

    private int dp(int n) { return BoardAppearance.dp(this, n); }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(ui.bg);
        getWindow().setNavigationBarColor(ui.bg);
        String targetBase = getIntent().getStringExtra("roomBase");
        currentRoom = BoardSession.findByBase(this, targetBase);
        if (currentRoom == null) currentRoom = BoardSession.activeConnection(this);
        if (currentRoom == null || !currentRoom.isSchool()) {
            List<BoardSession.Connection> schools = BoardSession.schoolRooms(this);
            if (!schools.isEmpty()) currentRoom = schools.get(0);
        }
        if (currentRoom == null || !currentRoom.isSchool()) {
            Toast.makeText(this, "打开白板消息需要先登录学校教室账号。", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        render();
        loadPolicy(null);
        refreshAll(targetBase);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        // 左边缘右滑返回（对话页返回班级列表，列表页关闭消息中心）。
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            edgeDownX = ev.getX();
            edgeDownY = ev.getY();
        } else if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
            float dx = ev.getX() - edgeDownX;
            float dy = Math.abs(ev.getY() - edgeDownY);
            if (edgeDownX <= dp(28) && dx >= dp(64) && dx > dy * 1.6f) {
                onBackPressed();
                return true;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override protected void onResume() {
        super.onResume();
        InboxPushManager.appInForeground = true;
        scheduleWindowPoll();
    }

    @Override protected void onPause() {
        InboxPushManager.appInForeground = false;
        handler.removeCallbacks(windowPollTask);
        super.onPause();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacks(windowPollTask);
        executor.shutdownNow();
        pollExec.shutdownNow();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (openClassroom != null) {
            openClassroom = null;
            quotedEntry = null;
            replyDraft = "";
            pendingNonce = null;
            fullScreenReply = false;
            convStatus = "";
            lastReplyStamp = null;
            handler.removeCallbacks(windowPollTask);
            render();
            return;
        }
        super.onBackPressed();
    }

    private void loadPolicy(Boolean allow) {
        if (policyBusy || currentRoom == null) return;
        policyBusy = true;
        policyError = "";
        render();
        final String cmd = allow == null ? "" : (allow ? "allow" : "block");
        executor.execute(() -> {
            try {
                String res = BoardApi.messagePolicy(currentRoom, cmd);
                if (!"allowed".equals(res) && !"blocked".equals(res)) throw new IOException("发件状态无效");
                final boolean allowed = "allowed".equals(res);
                runOnUiThread(() -> {
                    policyBusy = false;
                    messagePolicy = allowed;
                    if (openClassroom == null) render();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    policyBusy = false;
                    policyError = "无法更新白板发件设置，请检查服务器版本或连接。";
                    if (openClassroom == null) render();
                });
            }
        });
    }

    private void refreshAll(final String autoOpenBase) {
        if (refreshing || currentRoom == null) return;
        refreshing = true;
        listError = "";
        final int version = historyVersion;
        final String origin = currentRoom.serverOrigin();
        final String token = currentRoom.token;
        executor.execute(() -> {
            try {
                BoardSession.RoomStore store = BoardSession.load(this);
                ArrayList<BoardSession.Connection> rooms = BoardApi.fetchRooms(origin, token, store.aliases);
                ArrayList<ClassroomInbox> list = new ArrayList<>();
                for (BoardSession.Connection r : rooms) {
                    ClassroomInbox ci = new ClassroomInbox(r);
                    try { ci.entries = BoardApi.inboxEntries(r, 0, true, null); } catch (Exception ignored) {}
                    try { ci.replies = BoardApi.replyHistory(r, true, null); } catch (Exception ignored) {}
                    if (ci.entries != null) {
                        ci.entries.removeIf(item -> hiddenIds.contains(item.id));
                    }
                    list.add(ci);
                }
                Collections.sort(list, (a, b) -> {
                    long ta = a.latestIncomingTime(), tb = b.latestIncomingTime();
                    if (ta != tb) return Long.compare(tb, ta);
                    return Long.compare(b.latestIncomingId(), a.latestIncomingId());
                });
                runOnUiThread(() -> {
                    loading = false;
                    refreshing = false;
                    if (version != historyVersion) return;
                    String prevOpenBase = openClassroom != null ? openClassroom.source.base : autoOpenBase;
                    classrooms.clear();
                    classrooms.addAll(list);
                    if (prevOpenBase != null && !prevOpenBase.isEmpty()) {
                        for (ClassroomInbox ci : classrooms) {
                            if (ci.source.base.equals(prevOpenBase)) {
                                openClassroom = ci;
                                break;
                            }
                        }
                    }
                    render();
                    if (openClassroom != null) scheduleWindowPoll();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    loading = false;
                    refreshing = false;
                    listError = "无法读取消息，请检查学校服务器和教室权限。";
                    render();
                });
            }
        });
    }

    private void scheduleWindowPoll() {
        handler.removeCallbacks(windowPollTask);
        if (openClassroom != null) handler.post(windowPollTask);
    }

    private final Runnable windowPollTask = new Runnable() {
        @Override public void run() {
            final ClassroomInbox target = openClassroom;
            if (target == null || isDestroyed() || isFinishing()) return;
            final int version = historyVersion;
            pollExec.execute(() -> {
                String ws = BoardApi.replyWindowStatus(target.source);
                String stamp = null;
                ArrayList<BoardApi.ReplyRecord> freshReplies = null;
                try {
                    stamp = BoardApi.callText(target.source, "replyhistory", BoardApi.bytes("stamp"), null, true, false).trim();
                } catch (Exception ignored) {}
                if (!sending && (stamp == null || !stamp.equals(lastReplyStamp))) {
                    try {
                        freshReplies = BoardApi.replyHistory(target.source, true, null);
                    } catch (Exception ignored) {}
                }
                final String finalWs = ws;
                final String finalStamp = stamp;
                final ArrayList<BoardApi.ReplyRecord> finalReplies = freshReplies;
                runOnUiThread(() -> {
                    if (openClassroom != target || isDestroyed() || isFinishing()) return;
                    windowStatus = finalWs;
                    if (windowStatusView != null) windowStatusView.setText(windowStatus);
                    if (finalReplies != null && version == historyVersion && !sending) {
                        mergeReplies(target, finalReplies);
                        lastReplyStamp = finalStamp;
                        renderConversationBodyOnly();
                    }
                    handler.postDelayed(windowPollTask, 2500);
                });
            });
        }
    };

    private void mergeReplies(ClassroomInbox target, ArrayList<BoardApi.ReplyRecord> recent) {
        ArrayList<BoardApi.ReplyRecord> prev = target.replies;
        if (prev != null && recent.size() == 50) {
            long boundary = recent.get(recent.size() - 1).id;
            boolean overlaps = false;
            for (BoardApi.ReplyRecord r : prev) if (r.id == boundary) { overlaps = true; break; }
            if (overlaps) {
                ArrayList<BoardApi.ReplyRecord> merged = new ArrayList<>(recent);
                for (BoardApi.ReplyRecord r : prev) if (r.id < boundary) merged.add(r);
                target.replies = merged;
                return;
            }
        }
        target.replies = recent;
        if (recent.size() == 50) target.complete = false;
    }

    private void render() {
        if (openClassroom == null) renderList();
        else renderConversation();
    }

    private LinearLayout topBar(String title, Runnable onBack, String rightLabel, Runnable onRight) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(10), dp(6), dp(10), dp(6));
        bar.setBackgroundColor(ui.surface);
        Button back = new Button(this);
        back.setText(openClassroom == null ? tr("关闭") : "← 返回");
        back.setTextColor(ui.accent);
        back.setTextSize(13);
        back.setAllCaps(false);
        back.setStateListAnimator(null);
        ui.styleText(back, true);
        back.setBackground(ui.buttonSkin(this, ui.accentSoft, 10, 0));
        back.setMinHeight(dp(30)); back.setMinimumHeight(dp(30));
        back.setPadding(dp(10), dp(3), dp(10), dp(3));
        BoardAppearance.attachPressFeedback(back);
        back.setOnClickListener(v -> onBack.run());
        bar.addView(back);

        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextColor(ui.ink);
        tv.setTextSize(15);
        tv.setSingleLine(true);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tv.setGravity(Gravity.CENTER);
        ui.styleText(tv, true);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1);
        tlp.setMargins(dp(8), 0, dp(8), 0);
        bar.addView(tv, tlp);

        if (rightLabel != null && onRight != null) {
            Button r = new Button(this);
            r.setText(rightLabel);
            r.setTextColor(rightLabel.contains("清空") ? ui.red : ui.accent);
            r.setTextSize(12);
            r.setAllCaps(false);
            r.setStateListAnimator(null);
            ui.styleText(r, true);
            r.setBackground(ui.buttonSkin(this, rightLabel.contains("清空") ? ui.redSoft : ui.accentSoft, 10, 0));
            r.setMinHeight(dp(30)); r.setMinimumHeight(dp(30));
            r.setPadding(dp(9), dp(3), dp(9), dp(3));
            BoardAppearance.attachPressFeedback(r);
            r.setOnClickListener(v -> onRight.run());
            bar.addView(r);
        }
        return bar;
    }

    private void renderList() {
        replyInput = null;
        windowStatusView = null;
        convStatusView = null;
        charCountView = null;
        convScroll = null;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(ui.backdropDrawable());
        root.addView(topBar(tr("白板消息"), this::finish, refreshing ? "刷新中…" : "刷新", () -> refreshAll(null)));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(14), dp(10), dp(14), dp(24));

        // 当前控制教室 · 白板发件开关
        LinearLayout policyCard = makeCard(content, "当前控制教室 · 白板发件", true);
        TextView roomSub = makeText(policyCard, currentRoom.label(), 14, ui.muted, false);
        roomSub.setPadding(0, 0, 0, dp(6));
        if (messagePolicy != null) {
            Switch sw = new Switch(this);
            sw.setText(tr("允许白板发件"));
            sw.setTextColor(ui.ink);
            sw.setTextSize(15);
            ui.styleText(sw, false);
            sw.setChecked(messagePolicy);
            sw.setEnabled(!policyBusy);
            sw.setOnCheckedChangeListener((btn, checked) -> loadPolicy(checked));
            policyCard.addView(sw);
        } else if (policyBusy) {
            makeText(policyCard, "正在读取发件设置…", 14, ui.muted, false);
        } else {
            Button retry = makeBtn(policyCard, "读取发件设置", false, () -> loadPolicy(null));
            retry.setEnabled(!policyBusy);
        }
        if (!policyError.isEmpty()) makeText(policyCard, policyError, 13, ui.red, false);

        // 班级对话列表
        LinearLayout listCard = makeCard(content, "班级对话", false);
        if (loading) {
            makeText(listCard, "正在读取授权教室消息…", 14, ui.muted, false);
        } else if (!listError.isEmpty()) {
            makeText(listCard, listError, 14, ui.red, false);
        } else if (classrooms.isEmpty()) {
            makeText(listCard, "暂无授权班级", 14, ui.muted, false);
        } else {
            DateFormat df = DateFormat.getDateTimeInstance();
            for (int i = 0; i < classrooms.size(); i++) {
                final ClassroomInbox ci = classrooms.get(i);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(12), dp(10), dp(12), dp(10));
                row.setBackground(ui.buttonSkin(this, ui.field, 12, 0));
                BoardAppearance.attachPressFeedback(row);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                if (i > 0) rlp.topMargin = dp(8);
                makeText(row, ci.source.label(), 16, ui.ink, true);
                ArrayList<ConvMsg> conv = ci.conversation();
                if (!conv.isEmpty()) {
                    ConvMsg latest = conv.get(conv.size() - 1);
                    TextView preview = makeText(row, latest.text, 14, ui.muted, false);
                    preview.setMaxLines(1);
                    preview.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    makeText(row, df.format(new Date(latest.timeSec * 1000L)), 12, ui.subtle, false);
                } else {
                    makeText(row, "打开历史对话", 14, ui.subtle, false);
                }
                row.setOnClickListener(v -> {
                    openClassroom = ci;
                    visibleCount = 30;
                    quotedEntry = null;
                    replyDraft = "";
                    pendingNonce = null;
                    fullScreenReply = false;
                    convStatus = "";
                    lastReplyStamp = null;
                    render();
                    scheduleWindowPoll();
                });
                listCard.addView(row, rlp);
            }
        }

        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
    }

    private LinearLayout convMessagesBox;

    private void renderConversation() {
        final ClassroomInbox ci = openClassroom;
        if (ci == null) { renderList(); return; }
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(ui.backdropDrawable());
        root.addView(topBar(ci.source.label(), this::onBackPressed, tr("清空对话"), this::confirmClear));

        convScroll = new ScrollView(this);
        convScroll.setFillViewport(true);
        convMessagesBox = new LinearLayout(this);
        convMessagesBox.setOrientation(LinearLayout.VERTICAL);
        convMessagesBox.setPadding(dp(12), dp(10), dp(12), dp(14));
        convScroll.addView(convMessagesBox);
        root.addView(convScroll, new LinearLayout.LayoutParams(-1, 0, 1));

        populateConversationMessages(ci);

        // 底部回复栏
        LinearLayout composer = new LinearLayout(this);
        composer.setOrientation(LinearLayout.VERTICAL);
        composer.setBackground(ui.glassCard(this, 18, false));
        composer.setPadding(dp(12), dp(8), dp(12), dp(10));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, -2);
        clp.setMargins(dp(8), dp(4), dp(8), dp(6));

        if (quotedEntry != null) {
            LinearLayout qRow = new LinearLayout(this);
            qRow.setOrientation(LinearLayout.HORIZONTAL);
            qRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView qt = makeText(qRow, "引用 #" + quotedEntry.id + " · " + quotedEntry.text, 12, ui.muted, false);
            qt.setSingleLine(true);
            qt.setEllipsize(android.text.TextUtils.TruncateAt.END);
            qt.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            Button qx = new Button(this);
            qx.setText("取消引用");
            qx.setTextSize(12);
            qx.setTextColor(ui.red);
            qx.setAllCaps(false);
            qx.setStateListAnimator(null);
            qx.setBackground(ui.buttonSkin(this, ui.redSoft, 8, 0));
            qx.setPadding(dp(8), dp(2), dp(8), dp(2));
            qx.setMinHeight(dp(28)); qx.setMinimumHeight(dp(28));
            qx.setOnClickListener(v -> { quotedEntry = null; pendingNonce = null; renderConversation(); });
            qRow.addView(qx);
            composer.addView(qRow);
        }

        windowStatusView = makeText(composer, windowStatus, 12, ui.muted, false);
        final BoardApi.InboxItem target = quotedEntry != null ? quotedEntry : ci.latestEntry();

        CheckBox fsCheck = new CheckBox(this);
        fsCheck.setText("在白板全屏展示回复（全班可见）");
        fsCheck.setTextColor(ui.ink);
        fsCheck.setTextSize(13);
        fsCheck.setChecked(fullScreenReply);
        fsCheck.setEnabled(!sending && target != null);
        fsCheck.setOnCheckedChangeListener((v, checked) -> { fullScreenReply = checked; pendingNonce = null; });
        composer.addView(fsCheck);

        LinearLayout inputRow = new LinearLayout(this);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.BOTTOM);

        Button micBtn = new Button(this);
        micBtn.setText("听写");
        micBtn.setTextSize(12);
        micBtn.setTextColor(ui.accent);
        micBtn.setAllCaps(false);
        micBtn.setStateListAnimator(null);
        ui.styleText(micBtn, true);
        micBtn.setBackground(ui.buttonSkin(this, ui.accentSoft, 10, 0));
        micBtn.setMinHeight(dp(36)); micBtn.setMinimumHeight(dp(36));
        micBtn.setMinWidth(0); micBtn.setPadding(dp(9), dp(4), dp(9), dp(4));
        micBtn.setEnabled(!sending && target != null);
        BoardAppearance.attachPressFeedback(micBtn);
        micBtn.setOnClickListener(v -> startDictation());
        inputRow.addView(micBtn);

        replyInput = new EditText(this);
        replyInput.setHint(target == null ? "收到白板消息后可回复" : "输入回复");
        replyInput.setText(replyDraft);
        replyInput.setTextColor(ui.ink);
        replyInput.setHintTextColor(ui.subtle);
        replyInput.setTextSize(16);
        replyInput.setMaxLines(4);
        replyInput.setBackground(ui.rounded(this, ui.field, 12));
        replyInput.setPadding(dp(10), dp(8), dp(10), dp(8));
        replyInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(300)});
        replyInput.setEnabled(!sending && target != null);
        replyInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                replyDraft = s.toString();
                if (charCountView != null) {
                    charCountView.setText(String.format(Locale.getDefault(), "%d / 300", replyDraft.length()));
                }
            }
        });
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, -2, 1);
        ilp.setMargins(dp(6), 0, dp(6), 0);
        inputRow.addView(replyInput, ilp);

        Button sendBtn = new Button(this);
        sendBtn.setText(tr("发送"));
        sendBtn.setTextSize(13);
        sendBtn.setTextColor(Color.WHITE);
        sendBtn.setAllCaps(false);
        sendBtn.setStateListAnimator(null);
        ui.styleText(sendBtn, true);
        sendBtn.setBackground(ui.buttonSkin(this, ui.family.action, 10, 0));
        sendBtn.setMinHeight(dp(36)); sendBtn.setMinimumHeight(dp(36));
        sendBtn.setMinWidth(0); sendBtn.setPadding(dp(12), dp(4), dp(12), dp(4));
        sendBtn.setEnabled(!sending && target != null);
        BoardAppearance.attachPressFeedback(sendBtn);
        sendBtn.setOnClickListener(v -> sendReply(ci, target));
        inputRow.addView(sendBtn);
        composer.addView(inputRow);

        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        metaRow.setPadding(0, dp(4), 0, 0);
        Button copyDraft = miniAction("复制", () -> copyToClipboard(replyDraft));
        Button pasteDraft = miniAction("粘贴", () -> {
            String p = readClipboard();
            if (!p.isEmpty() && replyInput != null) {
                String combined = replyDraft.isEmpty() ? p : (replyDraft + p);
                if (combined.length() > 300) combined = combined.substring(0, 300);
                replyInput.setText(combined);
                replyInput.setSelection(combined.length());
            }
        });
        metaRow.addView(copyDraft);
        metaRow.addView(pasteDraft);
        View spacer = new View(this);
        metaRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1));
        charCountView = makeText(metaRow, replyDraft.length() + " / 300", 12, ui.subtle, false);
        composer.addView(metaRow);

        convStatusView = makeText(composer, convStatus, 12,
                convStatusTone == 1 ? ui.noticeSuccess : (convStatusTone == 2 ? ui.noticeError : ui.noticeProgress), false);
        convStatusView.setVisibility(convStatus.isEmpty() ? View.GONE : View.VISIBLE);

        root.addView(composer, clp);
        setContentView(root);
        convScroll.post(() -> convScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void renderConversationBodyOnly() {
        if (openClassroom == null || convMessagesBox == null) return;
        populateConversationMessages(openClassroom);
    }

    private void populateConversationMessages(ClassroomInbox ci) {
        convMessagesBox.removeAllViews();
        if (ci.entries == null) makeText(convMessagesBox, "未能读取该班消息", 13, ui.muted, false);
        if (ci.replies == null) makeText(convMessagesBox, "未能读取该班回复记录", 13, ui.muted, false);
        ArrayList<ConvMsg> items = ci.conversation();
        if (items.isEmpty() && ci.entries != null && ci.replies != null) {
            TextView empty = makeText(convMessagesBox, "暂无对话", 14, ui.muted, false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(32), 0, dp(32));
            return;
        }
        boolean canExpandRemote = !ci.complete && ci.entries != null && ci.replies != null
                && (ci.entries.size() >= 30 || ci.replies.size() >= 50);
        if (canExpandRemote || items.size() > visibleCount) {
            Button more = makeBtn(convMessagesBox, expanding ? "正在加载更早消息…" : "… 加载更早消息", false, () -> {
                if (items.size() > visibleCount) {
                    visibleCount += 30;
                    populateConversationMessages(ci);
                } else {
                    expandHistory(ci);
                }
            });
            more.setEnabled(!expanding);
        }
        int start = Math.max(0, items.size() - visibleCount);
        DateFormat df = DateFormat.getDateTimeInstance();
        for (int i = start; i < items.size(); i++) {
            ConvMsg msg = items.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
            rlp.topMargin = dp(8);

            if (msg.outgoing) {
                row.addView(new View(this), new LinearLayout.LayoutParams(dp(40), 1));
            }
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(msg.outgoing ? Gravity.END : Gravity.START);
            row.addView(col, new LinearLayout.LayoutParams(0, -2, 1));
            if (!msg.outgoing) {
                row.addView(new View(this), new LinearLayout.LayoutParams(dp(40), 1));
            }

            makeText(col, msg.outgoing ? "已发送" : "收到", 11, ui.subtle, true);
            LinearLayout bubble = new LinearLayout(this);
            bubble.setOrientation(LinearLayout.VERTICAL);
            bubble.setPadding(dp(12), dp(10), dp(12), dp(10));
            int bubbleBg = msg.outgoing ? BoardAppearance.withAlpha(ui.accent, ui.dark ? 0x44 : 0x26) : ui.surface;
            bubble.setBackground(ui.rounded(this, bubbleBg, 14));

            TextView body = new TextView(this);
            body.setText(msg.text);
            body.setTextColor(ui.ink);
            body.setTextSize(15);
            body.setTextIsSelectable(true);
            body.setAutoLinkMask(Linkify.WEB_URLS);
            body.setLinkTextColor(ui.accent);
            ui.styleText(body, false);
            bubble.addView(body);

            if (!msg.outgoing && msg.incoming != null) {
                final BoardApi.InboxItem entry = msg.incoming;
                LinearLayout actRow = new LinearLayout(this);
                actRow.setOrientation(LinearLayout.HORIZONTAL);
                actRow.setPadding(0, dp(6), 0, 0);
                if (entry.hasImage) {
                    actRow.addView(miniAction(tr("查看图片"), () -> openImagePreview(entry)));
                }
                actRow.addView(miniAction("引用", () -> {
                    quotedEntry = entry;
                    pendingNonce = null;
                    renderConversation();
                    if (replyInput != null) replyInput.requestFocus();
                }));
                actRow.addView(miniAction("复制", () -> copyToClipboard(entry.text)));
                actRow.addView(miniAction("删除", () -> confirmDelete(ci, entry)));
                bubble.addView(actRow);
            } else if (msg.outgoingRecord != null) {
                BoardApi.ReplyRecord rec = msg.outgoingRecord;
                makeText(bubble, rec.deliveryLabel() + " · 原消息 #" + rec.sourceId, 11, ui.muted, false);
            }
            col.addView(bubble);
            makeText(col, df.format(new Date(msg.timeSec * 1000L)), 11, ui.subtle, false);
            convMessagesBox.addView(row, rlp);
        }
    }

    private void expandHistory(ClassroomInbox ci) {
        if (expanding || ci.entries == null || ci.replies == null) return;
        expanding = true;
        populateConversationMessages(ci);
        final int version = historyVersion;
        final Long inCursor = ci.entries.isEmpty() ? null : ci.entries.get(ci.entries.size() - 1).id;
        final Long outCursor = ci.replies.isEmpty() ? null : ci.replies.get(ci.replies.size() - 1).id;
        executor.execute(() -> {
            try {
                ArrayList<BoardApi.InboxItem> inMore = inCursor != null ? BoardApi.inboxEntries(ci.source, 0, true, inCursor) : new ArrayList<>();
                ArrayList<BoardApi.ReplyRecord> outMore = outCursor != null ? BoardApi.replyHistory(ci.source, true, outCursor) : new ArrayList<>();
                runOnUiThread(() -> {
                    expanding = false;
                    if (version != historyVersion || openClassroom != ci) return;
                    ci.entries.addAll(inMore);
                    ci.replies.addAll(outMore);
                    ci.complete = inMore.size() < 30 && outMore.size() < 50;
                    visibleCount += 30;
                    populateConversationMessages(ci);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    expanding = false;
                    convStatusTone = 2;
                    convStatus = "无法读取更早的历史记录";
                    renderConversation();
                });
            }
        });
    }

    private void sendReply(ClassroomInbox ci, BoardApi.InboxItem target) {
        if (sending || target == null) return;
        String clean = replyDraft.replaceAll("[\\p{Cc}]", " ").trim();
        if (clean.isEmpty() || clean.length() > 300) return;
        if (pendingNonce == null) pendingNonce = UUID.randomUUID().toString().replace("-", "").toLowerCase(Locale.US);
        final String nonce = pendingNonce;
        final String originalDraft = replyDraft;
        final boolean fs = fullScreenReply;
        sending = true;
        replyDraft = "";
        convStatus = "正在发送…";
        convStatusTone = 0;
        renderConversation();
        executor.execute(() -> {
            try {
                BoardApi.sendReply(ci.source, target.id, nonce, clean, fs);
                ArrayList<BoardApi.ReplyRecord> fresh = null;
                try { fresh = BoardApi.replyHistory(ci.source, true, null); } catch (Exception ignored) {}
                final ArrayList<BoardApi.ReplyRecord> finalFresh = fresh;
                runOnUiThread(() -> {
                    sending = false;
                    quotedEntry = null;
                    pendingNonce = null;
                    fullScreenReply = false;
                    convStatusTone = 1;
                    convStatus = fs ? "白板已确认全屏展示。" : "回复已保存，白板联网后可在发件窗口查看。";
                    if (finalFresh != null) mergeReplies(ci, finalFresh);
                    renderConversation();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    sending = false;
                    replyDraft = originalDraft;
                    if (e instanceof BoardApi.Failure && "source-missing".equals(((BoardApi.Failure) e).rawBody)) {
                        quotedEntry = null;
                        pendingNonce = null;
                    }
                    convStatusTone = 2;
                    convStatus = e.getMessage() == null ? "回复未获确认，请重试。" : e.getMessage();
                    renderConversation();
                });
            }
        });
    }

    private void confirmDelete(ClassroomInbox ci, BoardApi.InboxItem entry) {
        new AlertDialog.Builder(this)
                .setTitle("删除这条消息？")
                .setMessage("消息将从当前学校账号的收件箱移除。")
                .setNegativeButton(tr("取消"), null)
                .setPositiveButton(tr("删除"), (d, w) -> executor.execute(() -> {
                    try {
                        BoardApi.deleteInboxItem(entry.source, entry.id);
                        runOnUiThread(() -> {
                            historyVersion++;
                            hiddenIds.add(entry.id);
                            if (ci.entries != null) ci.entries.removeIf(item -> item.id == entry.id);
                            if (quotedEntry != null && quotedEntry.id == entry.id) quotedEntry = null;
                            renderConversation();
                        });
                    } catch (Exception e) {
                        runOnUiThread(() -> Toast.makeText(this, "无法删除消息，请检查连接或更新服务器。", Toast.LENGTH_SHORT).show());
                    }
                })).show();
    }

    private void confirmClear() {
        final ClassroomInbox ci = openClassroom;
        if (ci == null || sending || ci.entries == null || ci.replies == null) return;
        final long inMax = ci.latestIncomingId();
        final long outMax = ci.latestOutgoingId();
        if (inMax == 0 && outMax == 0) return;
        new AlertDialog.Builder(this)
                .setTitle(tr("清空对话"))
                .setMessage("当前班级的对话会从此账号的所有设备移除，白板和其他账号保留记录。")
                .setNegativeButton(tr("取消"), null)
                .setPositiveButton(tr("清空对话"), (d, w) -> {
                    sending = true;
                    renderConversation();
                    executor.execute(() -> {
                        try {
                            BoardApi.clearConversation(ci.source, inMax, outMax);
                            runOnUiThread(() -> {
                                sending = false;
                                historyVersion++;
                                if (ci.entries != null) ci.entries.removeIf(e -> e.id <= inMax);
                                if (ci.replies != null) ci.replies.removeIf(r -> r.id <= outMax);
                                quotedEntry = null;
                                pendingNonce = null;
                                convStatus = "";
                                renderConversation();
                                refreshAll(ci.source.base);
                            });
                        } catch (Exception e) {
                            runOnUiThread(() -> {
                                sending = false;
                                convStatusTone = 2;
                                convStatus = "清空失败，请检查连接或更新学校服务器。";
                                renderConversation();
                            });
                        }
                    });
                }).show();
    }

    private void openImagePreview(BoardApi.InboxItem entry) {
        Toast.makeText(this, "正在读取原图…", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            try {
                byte[] bytes = BoardApi.inboxImage(entry.source, entry.id);
                Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                if (bmp == null) throw new IOException("图片格式无效。");
                runOnUiThread(() -> showZoomablePhotoDialog(entry.id, bytes, bmp));
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "无法加载图片，请重试。", Toast.LENGTH_SHORT).show());
            }
        });
    }

    // 支持双指缩放与单指拖动的原图预览弹窗，并提供一键保存原图。
    private void showZoomablePhotoDialog(long seq, byte[] bytes, Bitmap bmp) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.BLACK);
        final ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.MATRIX);
        iv.setImageBitmap(bmp);
        final float[] state = new float[]{1f, 0f, 0f, 0f, 0f}; // zoom, panX, panY, lastX, lastY
        Runnable applyMatrix = () -> {
            int vw = iv.getWidth(), vh = iv.getHeight();
            if (vw <= 0 || vh <= 0) return;
            float baseScale = Math.min((float) vw / bmp.getWidth(), (float) vh / bmp.getHeight());
            float sc = baseScale * state[0];
            float dw = bmp.getWidth() * sc, dh = bmp.getHeight() * sc;
            float maxX = Math.max(0, (dw - vw) / 2f), maxY = Math.max(0, (dh - vh) / 2f);
            state[1] = Math.max(-maxX, Math.min(maxX, state[1]));
            state[2] = Math.max(-maxY, Math.min(maxY, state[2]));
            Matrix m = new Matrix();
            m.setScale(sc, sc);
            m.postTranslate((vw - dw) / 2f + state[1], (vh - dh) / 2f + state[2]);
            iv.setImageMatrix(m);
        };
        ScaleGestureDetector sgd = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                state[0] = Math.max(1f, Math.min(8f, state[0] * d.getScaleFactor()));
                applyMatrix.run();
                return true;
            }
        });
        iv.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> applyMatrix.run());
        attachZoomImageTouch(iv, sgd, state, applyMatrix);
        int h = (int) (getResources().getDisplayMetrics().heightPixels * 0.65f);
        box.addView(iv, new LinearLayout.LayoutParams(-1, h));
        new AlertDialog.Builder(this)
                .setTitle("白板图片 #" + seq)
                .setView(box)
                .setPositiveButton(tr("关闭"), null)
                .setNeutralButton(tr("保存到相册"), (d, w) -> {
                    savingPhotoBytes = bytes;
                    savingPhotoSeq = seq;
                    boolean png = bytes.length > 0 && (bytes[0] & 255) == 137;
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE)
                            .setType(png ? "image/png" : "image/jpeg")
                            .putExtra(Intent.EXTRA_TITLE, "ClassBoard-" + seq + (png ? ".png" : ".jpg"));
                    try { startActivityForResult(intent, REQ_SAVE_PHOTO); }
                    catch (ActivityNotFoundException ex) { Toast.makeText(this, "没有可用的文件保存器", Toast.LENGTH_SHORT).show(); }
                }).show();
    }

    @SuppressLint("ClickableViewAccessibility")
    private void attachZoomImageTouch(ImageView iv, ScaleGestureDetector sgd, float[] state, Runnable applyMatrix) {
        final float[] down = new float[2];
        final boolean[] moved = new boolean[1];
        final int slop = ViewConfiguration.get(this).getScaledTouchSlop();
        iv.setOnTouchListener((v, e) -> {
            sgd.onTouchEvent(e);
            int act = e.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                down[0] = state[3] = e.getX();
                down[1] = state[4] = e.getY();
                moved[0] = false;
            } else if (act == MotionEvent.ACTION_POINTER_DOWN) {
                moved[0] = true;
            } else if (act == MotionEvent.ACTION_MOVE) {
                if (!moved[0] && Math.hypot(e.getX() - down[0], e.getY() - down[1]) > slop) moved[0] = true;
                if (!sgd.isInProgress() && e.getPointerCount() == 1 && state[0] > 1f) {
                    state[1] += e.getX() - state[3];
                    state[2] += e.getY() - state[4];
                    state[3] = e.getX();
                    state[4] = e.getY();
                    applyMatrix.run();
                }
            } else if (act == MotionEvent.ACTION_UP && !moved[0] && !sgd.isInProgress()) {
                v.performClick();
            }
            return true;
        });
    }

    private void startDictation() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERM_DICTATE);
            return;
        }
        OfflineAsrManager.showDictateDialog(this, tr("请说出要回复的内容"), "", this::applyDictatedReply);
    }

    private void applyDictatedReply(String spoken) {
        if (spoken == null || replyInput == null) return;
        String trimmed = spoken.trim();
        if (trimmed.isEmpty()) return;
        String next = replyDraft.trim().isEmpty() ? trimmed : (replyDraft.trim() + " " + trimmed);
        if (next.length() > 300) next = next.substring(0, 300);
        replyInput.setText(next);
        replyInput.setSelection(next.length());
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == PERM_DICTATE) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
                startDictation();
            } else {
                Toast.makeText(this, tr("语音转文字需要麦克风权限"), Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_DICTATE && res == RESULT_OK && data != null) {
            ArrayList<String> list = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (list != null && !list.isEmpty()) applyDictatedReply(list.get(0));
        } else if (req == REQ_SAVE_PHOTO) {
            byte[] bytes = savingPhotoBytes;
            savingPhotoBytes = null;
            if (res == RESULT_OK && data != null && data.getData() != null && bytes != null) {
                Uri uri = data.getData();
                executor.execute(() -> {
                    try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                        if (out == null) throw new IOException("无法写入文件");
                        out.write(bytes);
                        runOnUiThread(() -> Toast.makeText(this, "原图已保存", Toast.LENGTH_SHORT).show());
                    } catch (Exception e) {
                        runOnUiThread(() -> Toast.makeText(this, "保存原图失败", Toast.LENGTH_SHORT).show());
                    }
                });
            }
        }
    }

    private void copyToClipboard(String text) {
        if (text == null || text.isEmpty()) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("classboard", text));
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
        }
    }

    private String readClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) return "";
        ClipData clip = cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return "";
        CharSequence cs = clip.getItemAt(0).coerceToText(this);
        return cs == null ? "" : cs.toString();
    }

    private LinearLayout makeCard(LinearLayout parent, String title, boolean accented) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ui.glassCard(this, 14, accented));
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        ui.applyCardElevation(this, card, accented);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        parent.addView(card, lp);
        if (!title.isEmpty()) {
            TextView h = makeText(card, title, 14, ui.ink, true);
            h.setPadding(0, 0, 0, dp(4));
        }
        return card;
    }

    private TextView makeText(LinearLayout parent, String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        ui.styleText(t, bold);
        parent.addView(t);
        return t;
    }

    private Button makeBtn(LinearLayout parent, String label, boolean primary, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(13);
        b.setTextColor(primary ? Color.WHITE : ui.accent);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        ui.styleText(b, true);
        b.setBackground(ui.buttonSkin(this, primary ? ui.family.action : ui.accentSoft, 10, 0));
        b.setMinHeight(dp(35)); b.setMinimumHeight(dp(35));
        BoardAppearance.attachPressFeedback(b);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(5);
        parent.addView(b, lp);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private Button miniAction(String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(12);
        b.setTextColor(label.equals("删除") ? ui.red : ui.accent);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        ui.styleText(b, true);
        b.setBackground(ui.buttonSkin(this, label.equals("删除") ? ui.redSoft : ui.accentSoft, 8, 0));
        b.setMinHeight(dp(30)); b.setMinimumHeight(dp(30));
        b.setMinWidth(0); b.setMinimumWidth(0);
        b.setPadding(dp(8), dp(2), dp(8), dp(2));
        BoardAppearance.attachPressFeedback(b);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = dp(6);
        b.setLayoutParams(lp);
        b.setOnClickListener(v -> action.run());
        return b;
    }
}
