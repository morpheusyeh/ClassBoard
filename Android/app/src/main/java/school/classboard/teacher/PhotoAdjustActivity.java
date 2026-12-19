// 独立白板图片调整页（对齐 iOS BoardPhotoPanel）：拖动预览、方向微调、左右旋转 90°、缩放居中，
// 调整期间保持 LiveSpeechSession 实时讲话不断开，并可在顶栏一键结束讲话。
package school.classboard.teacher;

import android.annotation.SuppressLint;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.*;
import android.widget.*;
import java.util.ArrayDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PhotoAdjustActivity extends AppearanceActivity implements LiveSpeechSession.Listener {
    private BoardSession.Connection conn;
    private ImageView preview;
    private TextView noteView;
    private Button stopSpeechBtn;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService cmdExec = Executors.newSingleThreadExecutor();
    private final ExecutorService frameExec = Executors.newSingleThreadExecutor();
    private final ArrayDeque<byte[]> queue = new ArrayDeque<>();
    private volatile boolean running, workerBusy;
    private String frameHash = "00000000";
    private Bitmap lastBitmap;
    private float downX, downY, lastX, lastY;
    private boolean dragMoved;
    private int accDx, accDy;

    private int dp(int n) { return BoardAppearance.dp(this, n); }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String base = getIntent().getStringExtra("roomBase");
        conn = BoardSession.findByBase(this, base);
        if (conn == null) conn = BoardSession.activeConnection(this);
        if (conn == null) { finish(); return; }

        getWindow().setStatusBarColor(ui.bg);
        getWindow().setNavigationBarColor(ui.bg);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(ui.backdropDrawable());
        root.setPadding(dp(12), dp(10), dp(12), dp(12));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(4), dp(4), dp(4), dp(10));

        stopSpeechBtn = new Button(this);
        stopSpeechBtn.setText("结束讲话");
        stopSpeechBtn.setTextSize(12);
        stopSpeechBtn.setTextColor(Color.WHITE);
        stopSpeechBtn.setAllCaps(false);
        stopSpeechBtn.setStateListAnimator(null);
        stopSpeechBtn.setBackground(ui.buttonSkin(this, ui.stopRed, 10, 0));
        stopSpeechBtn.setPadding(dp(9), dp(3), dp(9), dp(3));
        stopSpeechBtn.setMinHeight(dp(30));
        stopSpeechBtn.setMinimumHeight(dp(30));
        BoardAppearance.attachPressFeedback(stopSpeechBtn);
        stopSpeechBtn.setOnClickListener(v -> LiveSpeechSession.get().stop());
        stopSpeechBtn.setVisibility(LiveSpeechSession.get().isActive() ? View.VISIBLE : View.GONE);
        top.addView(stopSpeechBtn);

        TextView title = new TextView(this);
        title.setText(tr("调整白板图片"));
        title.setTextColor(ui.ink);
        title.setTextSize(15);
        ui.styleText(title, true);
        title.setGravity(Gravity.CENTER);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));

        Button done = new Button(this);
        done.setText("完成");
        done.setTextSize(13);
        done.setTextColor(ui.accent);
        done.setAllCaps(false);
        done.setStateListAnimator(null);
        done.setBackground(ui.buttonSkin(this, ui.accentSoft, 10, 0));
        done.setPadding(dp(10), dp(3), dp(10), dp(3));
        done.setMinHeight(dp(30));
        done.setMinimumHeight(dp(30));
        BoardAppearance.attachPressFeedback(done);
        done.setOnClickListener(v -> finish());
        top.addView(done);
        root.addView(top, new LinearLayout.LayoutParams(-1, -2));

        preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setBackground(ui.rounded(this, Color.BLACK, 14));
        preview.setClipToOutline(true);
        preview.setContentDescription("拖动以移动白板上的图片");
        attachPreviewDrag(preview);
        root.addView(preview, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setBackground(ui.glassCard(this, 18, false));
        controls.setPadding(dp(10), dp(10), dp(10), dp(10));
        ui.applyCardElevation(this, controls, false);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, -2);
        clp.topMargin = dp(10);
        root.addView(controls, clp);

        LinearLayout dirRow = new LinearLayout(this);
        dirRow.setOrientation(LinearLayout.HORIZONTAL);
        addBtn(dirRow, "← 左移", () -> enqueueMove(-500, 0));
        addBtn(dirRow, "↑ 上移", () -> enqueueMove(0, -500));
        addBtn(dirRow, "↓ 下移", () -> enqueueMove(0, 500));
        addBtn(dirRow, "→ 右移", () -> enqueueMove(500, 0));
        controls.addView(dirRow, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout zoomRow = new LinearLayout(this);
        zoomRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams zlp = new LinearLayout.LayoutParams(-1, -2);
        zlp.topMargin = dp(6);
        addBtn(zoomRow, "左旋", () -> enqueueCmd("L"));
        addBtn(zoomRow, "右旋", () -> enqueueCmd("R"));
        addBtn(zoomRow, "缩小", () -> enqueueCmd("-"));
        addBtn(zoomRow, "居中", () -> enqueueCmd("="));
        addBtn(zoomRow, "放大", () -> enqueueCmd("+"));
        controls.addView(zoomRow, zlp);

        noteView = new TextView(this);
        noteView.setText("拖动预览或点方向键，移动白板上的图片。");
        noteView.setTextColor(ui.muted);
        noteView.setTextSize(13);
        noteView.setGravity(Gravity.CENTER);
        noteView.setPadding(0, dp(8), 0, 0);
        controls.addView(noteView);

        setContentView(root);
        LiveSpeechSession.get().addListener(this);
    }

    private void addBtn(LinearLayout row, String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(13);
        b.setTextColor(ui.accent);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        ui.styleText(b, true);
        b.setBackground(ui.buttonSkin(this, ui.accentSoft, 10, 0));
        b.setMinHeight(dp(40));
        b.setMinimumHeight(dp(40));
        b.setMinWidth(0);
        b.setPadding(dp(4), dp(6), dp(4), dp(6));
        BoardAppearance.attachPressFeedback(b);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.setMargins(dp(3), 0, dp(3), 0);
        row.addView(b, lp);
        b.setOnClickListener(v -> action.run());
    }

    @SuppressLint("ClickableViewAccessibility")
    private void attachPreviewDrag(ImageView target) {
        target.setOnTouchListener((v, e) -> handleDrag(e));
    }

    private boolean handleDrag(MotionEvent e) {
        Drawable d = preview.getDrawable();
        if (d == null) return false;
        int act = e.getActionMasked();
        int slop = ViewConfiguration.get(this).getScaledTouchSlop();
        if (act == MotionEvent.ACTION_DOWN) {
            downX = lastX = e.getX();
            downY = lastY = e.getY();
            dragMoved = false;
            return true;
        }
        if (act == MotionEvent.ACTION_MOVE || act == MotionEvent.ACTION_UP) {
            if (!dragMoved && Math.hypot(e.getX() - downX, e.getY() - downY) > slop) dragMoved = true;
            double scale = Math.min((double) preview.getWidth() / Math.max(1, d.getIntrinsicWidth()),
                    (double) preview.getHeight() / Math.max(1, d.getIntrinsicHeight()));
            accDx += (int) Math.round((e.getX() - lastX) * 10000.0 / Math.max(1.0, d.getIntrinsicWidth() * scale));
            accDy += (int) Math.round((e.getY() - lastY) * 10000.0 / Math.max(1.0, d.getIntrinsicHeight() * scale));
            lastX = e.getX(); lastY = e.getY();
            if (Math.abs(accDx) >= 40 || Math.abs(accDy) >= 40 || act == MotionEvent.ACTION_UP) {
                int x = Math.max(-10000, Math.min(10000, accDx));
                int y = Math.max(-10000, Math.min(10000, accDy));
                accDx = 0; accDy = 0;
                if (x != 0 || y != 0) enqueueMove(x, y);
            }
            if (act == MotionEvent.ACTION_UP && !dragMoved) preview.performClick();
            return true;
        }
        return true;
    }

    private void enqueueMove(int dx, int dy) {
        byte[] pkt = new byte[]{80, (byte) (dx & 255), (byte) ((dx >> 8) & 255), (byte) (dy & 255), (byte) ((dy >> 8) & 255)};
        synchronized (queue) {
            if (queue.size() < 8) queue.addLast(pkt);
        }
        kickWorker();
    }

    private void enqueueCmd(String cmd) {
        synchronized (queue) {
            if (queue.size() < 8) queue.addLast(BoardApi.bytes(cmd));
        }
        kickWorker();
    }

    private void kickWorker() {
        if (workerBusy) return;
        workerBusy = true;
        cmdExec.execute(() -> {
            try {
                String[] st = BoardApi.status(conn).split("\\|");
                if (st.length != 2 || !"photo".equals(st[0])) {
                    throw new Exception("请先确认白板正在展示图片。");
                }
                int rev = Integer.parseInt(st[1]);
                runOnUiThread(() -> noteView.setText("拖动预览或点方向键，移动白板上的图片。"));
                while (true) {
                    byte[] pkt;
                    synchronized (queue) {
                        pkt = queue.pollFirst();
                    }
                    if (pkt == null) break;
                    String reply = BoardApi.callText(conn, "scene", pkt, rev, true, true);
                    String[] parts = reply.split("\\|");
                    if (parts.length != 2 || !"photo".equals(parts[0])) {
                        throw new Exception("白板的图片展示已经改变。");
                    }
                    rev = Integer.parseInt(parts[1]);
                }
            } catch (Exception e) {
                synchronized (queue) { queue.clear(); }
                String msg = e.getMessage() == null ? "调整失败，请重试。" : e.getMessage();
                runOnUiThread(() -> noteView.setText(msg));
            } finally {
                workerBusy = false;
                synchronized (queue) {
                    if (!queue.isEmpty()) kickWorker();
                }
            }
        });
    }

    private final Runnable frameLoop = new Runnable() {
        @Override public void run() {
            if (!running) return;
            frameExec.execute(() -> {
                try {
                    BoardApi.PreviewResult res = BoardApi.previewFrame(conn, frameHash, false, lastBitmap);
                    if (!running) return;
                    if (res.kind == BoardApi.PreviewResult.KIND_IMAGE && res.bitmap != null) {
                        frameHash = res.hash != null ? res.hash : "00000000";
                        Bitmap old = lastBitmap;
                        lastBitmap = res.bitmap;
                        runOnUiThread(() -> {
                            if (running) preview.setImageBitmap(res.bitmap);
                            if (old != null && old != res.bitmap && !old.isRecycled()) old.recycle();
                        });
                    }
                    handler.postDelayed(frameLoop, 260);
                } catch (Exception e) {
                    frameHash = "00000000";
                    if (running) handler.postDelayed(frameLoop, 800);
                }
            });
        }
    };

    @Override public void onSpeechStateChanged(boolean active, String note) {
        runOnUiThread(() -> {
            if (stopSpeechBtn != null) stopSpeechBtn.setVisibility(active ? View.VISIBLE : View.GONE);
        });
    }

    @Override protected void onResume() {
        super.onResume();
        running = true;
        handler.post(frameLoop);
    }

    @Override protected void onPause() {
        running = false;
        handler.removeCallbacks(frameLoop);
        super.onPause();
    }

    @Override protected void onDestroy() {
        LiveSpeechSession.get().removeListener(this);
        running = false;
        handler.removeCallbacks(frameLoop);
        cmdExec.shutdownNow();
        frameExec.shutdownNow();
        super.onDestroy();
    }
}
