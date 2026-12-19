// 全屏白板画面预览/远程操控与现场实时通话页面。
// 预览模式使用 hdframe5/hdframe4 差分帧与双指缩放平移；操控模式支持单指点击/拖拽与双指缩放并存；
// 离开页面或切后台时立即停止轮询、释放音频采集/播放、销毁 WebView 并通知白板结束监听。
package school.classboard.teacher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class CallActivity extends AppearanceActivity {
    private static final int ROUTE_AUTO = 0;
    private static final int ROUTE_HTTPS = 1;
    private static final int ROUTE_WEBRTC = 2;

    private final Object devices = new Object();
    private final Object pollWake = new Object();
    private final BoardAudioMonitor boardAudio = new BoardAudioMonitor();
    // 串行发送远程输入包，队列过满时丢弃新包并在切换模式/错误时通过 inputGeneration 失效旧请求。
    private final ThreadPoolExecutor inputExec = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4));

    private volatile boolean running;
    private volatile boolean micEnabled;
    private volatile boolean outputMuted;
    private volatile boolean remoteCtrl;
    private volatile boolean originalQuality;
    private volatile int inputGeneration;

    private boolean foreground;
    private boolean working;
    private boolean landscape;
    private boolean previewOnly;
    private boolean autoStart;
    private boolean previewReady;
    private boolean toolbarHidden;
    private boolean supportsOriginal;
    private boolean pendingVideo;
    private boolean pendingRtc;
    private int callRoute = ROUTE_AUTO;

    private BoardSession.Connection conn;
    private BoardApi api;
    private String roomId;
    private AudioRecord recorder;
    private AudioTrack speaker;

    private FrameLayout stageBox;
    private WebView webCall;
    private Uri trustedCallOrigin;
    private ImageView screen;
    private float browseDownX, browseDownY;
    private boolean browseMoved;
    private LinearLayout rootLayout;
    private LinearLayout topBar;
    private LinearLayout bottomPanel;
    private LinearLayout callRouteRow;
    private LinearLayout callOptRow;
    private LinearLayout callBarRow;
    private TextView callRouteLbl;
    private Button showToolbarBtn;
    private TextView status;
    private TextView txBadge;
    private CheckBox micToggle;
    private CheckBox muteToggle;
    private Button videoBtn;
    private Button audioBtn;
    private Button endBtn;
    private Button rotateBtn;
    private Button ctrlBtn;
    private Button qualityBtn;
    private Button sysAudBtn;
    private Button micAudBtn;
    private Button hideBarBtn;
    private final Button[] routeBtns = new Button[3];
    private final Button[] modeBtns = new Button[3];
    private final int[] modeVals = new int[]{76, 68, 82};
    private int clickMode = 76;

    private HorizontalScrollView remoteScroll;
    private LinearLayout zoomDeck;
    private ScaleGestureDetector zoomGesture;
    private float zoom = 1f;
    private float panX;
    private float panY;
    private float browseX;
    private float browseY;
    private float multiPrevX;
    private float multiPrevY;
    private boolean multiTouchActive;
    private int[] downPt;
    private int[] lastRemotePt;
    private RectF visibleViewport = new RectF(0f, 0f, 1f, 1f);
    private float downX;
    private float downY;
    private boolean dragMoved;
    private boolean edgeSwipeTracking;
    private float edgeDownX;
    private float edgeDownY;
    private String remoteError = "";
    private Bitmap lastPreviewBitmap;

    private int dp(int n) {
        return BoardAppearance.dp(this, n);
    }

    private Drawable skin(int color, int rad) {
        return new RippleDrawable(ColorStateList.valueOf(0x40ffffff), pill(color, rad), pill(0xff000000, rad));
    }

    private GradientDrawable pill(int color, int rad) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(rad));
        return d;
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

    private static byte[] textPkt(String s) {
        if (s == null || s.isEmpty()) return null;
        String clean = s.replace("\r\n", "\n").replace("\r", "\n");
        StringBuilder sb = new StringBuilder();
        int used = 0;
        for (int i = 0; i < clean.length(); ) {
            int cp = clean.codePointAt(i);
            i += Character.charCount(cp);
            if (cp < 32 && cp != '\n') continue;
            String piece = new String(Character.toChars(cp));
            int len = piece.getBytes(StandardCharsets.UTF_8).length;
            if (used + len > 400) break;
            sb.append(piece);
            used += len;
        }
        if (used == 0) return null;
        byte[] utf = sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[2 + utf.length];
        out[0] = 77;
        out[1] = 84;
        System.arraycopy(utf, 0, out, 2, utf.length);
        return out;
    }

    private void wakePoll() {
        synchronized (pollWake) {
            pollWake.notifyAll();
        }
    }

    private void updateModeButtons() {
        for (int i = 0; i < modeBtns.length; i++) {
            if (modeBtns[i] != null) {
                modeBtns[i].setBackground(skin(modeVals[i] == clickMode ? 0xff007aff : 0xff2c2c2e, 9));
            }
        }
    }

    private void updateRouteButtons() {
        for (int i = 0; i < routeBtns.length; i++) {
            if (routeBtns[i] != null) {
                routeBtns[i].setBackground(skin(callRoute == i ? 0xff007aff : 0xff2c2c2e, 9));
            }
        }
    }

    private void setToolbarHidden(boolean hidden) {
        toolbarHidden = hidden;
        BoardAppearance.beginLayoutTransition(rootLayout);
        if (topBar != null) topBar.setVisibility(hidden ? View.GONE : View.VISIBLE);
        if (bottomPanel != null) bottomPanel.setVisibility(hidden ? View.GONE : View.VISIBLE);
        if (showToolbarBtn != null) showToolbarBtn.setVisibility(hidden ? View.VISIBLE : View.GONE);
        screen.post(this::refreshPictureMatrix);
    }

    private void setRemoteCtrl(boolean on) {
        if (on && !previewReady) {
            status.setText(tr("请等待白板画面加载"));
            return;
        }
        if (on && conn != null && conn.isLan()) {
            status.setText(tr("局域网直连暂不支持远程操控，请使用学校服务器连接。"));
            return;
        }
        remoteCtrl = on;
        inputGeneration++;
        inputExec.getQueue().clear();
        remoteError = "";
        downPt = null;
        if (!on) {
            lastRemotePt = null;
        }
        BoardAppearance.beginLayoutTransition(bottomPanel);
        if (ctrlBtn != null) {
            ctrlBtn.setText(tr(on ? "切回浏览" : "操控白板"));
            ctrlBtn.setBackground(skin(on ? 0xff34c759 : 0xff3a3a3c, 10));
        }
        if (remoteScroll != null) remoteScroll.setVisibility(on ? View.VISIBLE : View.GONE);
        if (zoomDeck != null) zoomDeck.setVisibility(on ? View.GONE : View.VISIBLE);
        if (on) {
            status.setText(tr("远程操控已开启 · 单指操控，双指缩放"));
            wakePoll();
        } else if (running) {
            status.setText(tr("白板主屏幕 · 可双指缩放"));
        }
    }

    private void updateBoardAudioButtons(int mask) {
        if (sysAudBtn != null) {
            boolean on = (mask & 1) != 0;
            sysAudBtn.setText(tr(on ? "电脑声音：开" : "电脑声音：关"));
            sysAudBtn.setBackground(skin(on ? 0xff34c759 : 0xff3a3a3c, 10));
        }
        if (micAudBtn != null) {
            boolean on = (mask & 2) != 0;
            micAudBtn.setText(tr(on ? "教室麦：开" : "教室麦：关"));
            micAudBtn.setBackground(skin(on ? 0xff34c759 : 0xff3a3a3c, 10));
        }
    }

    private void toggleBoardAudio(int bit) {
        if (conn == null) return;
        boardAudio.toggle(bit, conn, new BoardAudioMonitor.Listener() {
            @Override public void onState(int mask) {
                runOnUiThread(() -> {
                    if (!isDestroyed()) updateBoardAudioButtons(mask);
                });
            }

            @Override public void onError(String message) {
                runOnUiThread(() -> {
                    if (!isDestroyed() && status != null && message != null) status.setText(message);
                });
            }
        });
    }

    private void sendRemoteInput(byte[] pkt) {
        if (pkt == null || !running || !remoteCtrl || !previewReady || conn == null) return;
        final int requestGeneration = inputGeneration;
        final long queuedAt = SystemClock.elapsedRealtime();
        try {
            inputExec.execute(() -> {
                if (!running || requestGeneration != inputGeneration || SystemClock.elapsedRealtime() - queuedAt > 3000) return;
                try {
                    BoardApi.remoteInput(conn, pkt);
                    wakePoll();
                    runOnUiThread(() -> {
                        if (!isDestroyed() && requestGeneration == inputGeneration) {
                            remoteError = "";
                            status.setText(tr("远程操控中 · 单指操控，双指缩放"));
                        }
                    });
                } catch (Exception ex) {
                    final String msg = ex.getMessage() == null ? tr("发送操作失败。") : ex.getMessage();
                    runOnUiThread(() -> {
                        if (isDestroyed() || requestGeneration != inputGeneration) return;
                        if (msg.contains("已停止远程桌面操控") || (ex instanceof BoardApi.Failure && ((BoardApi.Failure) ex).code == 403)) {
                            setRemoteCtrl(false);
                        } else {
                            inputGeneration++;
                            inputExec.getQueue().clear();
                        }
                        remoteError = msg;
                        status.setText(msg);
                    });
                }
            });
        } catch (RejectedExecutionException ex) {
            if (!isDestroyed()) status.setText(tr("操作较多，请稍候"));
        }
    }

    private RectF pictureRect() {
        Drawable picture = screen.getDrawable();
        int width = screen.getWidth();
        int height = screen.getHeight();
        if (picture == null || width < 1 || height < 1 || picture.getIntrinsicWidth() < 1 || picture.getIntrinsicHeight() < 1) {
            return null;
        }
        float scale = Math.min((float) width / picture.getIntrinsicWidth(), (float) height / picture.getIntrinsicHeight()) * zoom;
        float dw = picture.getIntrinsicWidth() * scale;
        float dh = picture.getIntrinsicHeight() * scale;
        float maxX = Math.max(0, (dw - width) / 2f);
        float maxY = Math.max(0, (dh - height) / 2f);
        panX = Math.min(maxX, Math.max(-maxX, panX));
        panY = Math.min(maxY, Math.max(-maxY, panY));
        float x = (width - dw) / 2f + panX;
        float y = (height - dh) / 2f + panY;
        return new RectF(x, y, x + dw, y + dh);
    }

    private void refreshPictureMatrix() {
        RectF picture = pictureRect();
        if (picture == null) return;
        Drawable image = screen.getDrawable();
        if (image == null || image.getIntrinsicWidth() < 1 || image.getIntrinsicHeight() < 1) return;
        Matrix transform = new Matrix();
        transform.setScale(picture.width() / image.getIntrinsicWidth(), picture.height() / image.getIntrinsicHeight());
        transform.postTranslate(picture.left, picture.top);
        screen.setImageMatrix(transform);
        float rw = picture.width(), rh = picture.height();
        if (rw > 0f && rh > 0f) {
            float l = Math.max(0f, Math.min(1f, (0f - picture.left) / rw));
            float t = Math.max(0f, Math.min(1f, (0f - picture.top) / rh));
            float ri = Math.max(0f, Math.min(1f, (screen.getWidth() - picture.left) / rw));
            float b = Math.max(0f, Math.min(1f, (screen.getHeight() - picture.top) / rh));
            if (ri > l && b > t) visibleViewport = new RectF(l, t, ri, b);
            else visibleViewport = new RectF(0f, 0f, 1f, 1f);
        }
    }

    private int[] scrollTarget() {
        if (lastRemotePt != null) {
            float nx = lastRemotePt[0] / 65535f;
            float ny = lastRemotePt[1] / 65535f;
            if (nx >= visibleViewport.left && nx <= visibleViewport.right
                    && ny >= visibleViewport.top && ny <= visibleViewport.bottom) {
                return lastRemotePt;
            }
        }
        float cx = Math.max(0f, Math.min(1f, visibleViewport.centerX()));
        float cy = Math.max(0f, Math.min(1f, visibleViewport.centerY()));
        return new int[]{Math.round(cx * 65535f), Math.round(cy * 65535f)};
    }

    private void changeZoom(float next) {
        zoom = Math.min(4f, Math.max(1f, next));
        if (zoom <= 1.01f) {
            panX = 0f;
            panY = 0f;
        }
        refreshPictureMatrix();
    }

    private boolean browsePicture(MotionEvent event) {
        zoomGesture.onTouchEvent(event);
        int act = event.getActionMasked();
        if (event.getPointerCount() >= 2) {
            float cx = (event.getX(0) + event.getX(1)) * 0.5f;
            float cy = (event.getY(0) + event.getY(1)) * 0.5f;
            if (!multiTouchActive || act == MotionEvent.ACTION_POINTER_DOWN) {
                multiTouchActive = true;
                multiPrevX = cx;
                multiPrevY = cy;
            } else if (act == MotionEvent.ACTION_MOVE) {
                if (zoom > 1.01f) {
                    panX += cx - multiPrevX;
                    panY += cy - multiPrevY;
                    refreshPictureMatrix();
                }
                multiPrevX = cx;
                multiPrevY = cy;
            }
            return true;
        }
        int slop = ViewConfiguration.get(this).getScaledTouchSlop();
        switch (act) {
            case MotionEvent.ACTION_DOWN:
                multiTouchActive = false;
                browseMoved = false;
                browseDownX = browseX = event.getX();
                browseDownY = browseY = event.getY();
                break;
            case MotionEvent.ACTION_POINTER_UP:
                int remaining = event.getActionIndex() == 0 ? 1 : 0;
                if (remaining < event.getPointerCount()) {
                    browseX = event.getX(remaining);
                    browseY = event.getY(remaining);
                }
                browseMoved = true;
                multiTouchActive = false;
                break;
            case MotionEvent.ACTION_MOVE:
                if (!browseMoved && Math.hypot(event.getX() - browseDownX, event.getY() - browseDownY) > slop) {
                    browseMoved = true;
                }
                if (!zoomGesture.isInProgress() && !multiTouchActive && event.getPointerCount() == 1 && zoom > 1.01f) {
                    panX += event.getX() - browseX;
                    panY += event.getY() - browseY;
                    refreshPictureMatrix();
                }
                browseX = event.getX();
                browseY = event.getY();
                break;
            case MotionEvent.ACTION_UP:
                // 仅在纯轻点（未拖动、未双指缩放）时通知无障碍点击，不误触拖拽或缩放。
                if (!browseMoved && !multiTouchActive && screen != null) screen.performClick();
                multiTouchActive = false;
                break;
            case MotionEvent.ACTION_CANCEL:
                multiTouchActive = false;
                break;
            default:
                break;
        }
        return true;
    }

    private int[] mapScreenPoint(float x, float y, boolean clamp) {
        RectF picture = pictureRect();
        if (picture == null) return null;
        float nx = (x - picture.left) / picture.width();
        float ny = (y - picture.top) / picture.height();
        if (!clamp && (nx < 0 || nx > 1 || ny < 0 || ny > 1)) return null;
        return new int[]{
                Math.round(Math.max(0f, Math.min(1f, nx)) * 65535f),
                Math.round(Math.max(0f, Math.min(1f, ny)) * 65535f)
        };
    }

    // 远程操控下支持单指点击/拖拽，同时允许双指缩放和平移画面而不误触白板点击。
    private boolean handleRemoteTouch(MotionEvent e) {
        int act = e.getActionMasked();
        if (e.getPointerCount() >= 2) {
            zoomGesture.onTouchEvent(e);
            float cx = (e.getX(0) + e.getX(1)) * 0.5f;
            float cy = (e.getY(0) + e.getY(1)) * 0.5f;
            if (!multiTouchActive || act == MotionEvent.ACTION_POINTER_DOWN) {
                multiTouchActive = true;
                downPt = null;
                multiPrevX = cx;
                multiPrevY = cy;
            } else if (act == MotionEvent.ACTION_MOVE) {
                if (zoom > 1f) {
                    panX += cx - multiPrevX;
                    panY += cy - multiPrevY;
                    refreshPictureMatrix();
                }
                multiPrevX = cx;
                multiPrevY = cy;
            }
            return true;
        }
        if (multiTouchActive) {
            zoomGesture.onTouchEvent(e);
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                multiTouchActive = false;
            }
            return true;
        }
        if (act == MotionEvent.ACTION_DOWN) {
            downPt = mapScreenPoint(e.getX(), e.getY(), false);
            downX = e.getX();
            downY = e.getY();
            dragMoved = false;
            if (downPt != null && screen.getParent() != null) {
                screen.getParent().requestDisallowInterceptTouchEvent(true);
            }
            return downPt != null;
        }
        if (act == MotionEvent.ACTION_MOVE) {
            if (downPt != null && Math.hypot(e.getX() - downX, e.getY() - downY) > dp(10)) {
                dragMoved = true;
            }
            return downPt != null;
        }
        if (act == MotionEvent.ACTION_CANCEL) {
            downPt = null;
            if (screen.getParent() != null) screen.getParent().requestDisallowInterceptTouchEvent(false);
            return true;
        }
        if (act == MotionEvent.ACTION_UP) {
            if (screen.getParent() != null) screen.getParent().requestDisallowInterceptTouchEvent(false);
            if (downPt == null) return false;
            int[] start = downPt;
            downPt = null;
            int[] end = mapScreenPoint(e.getX(), e.getY(), true);
            if (end == null) end = start;
            if (clickMode == 76 && dragMoved) {
                sendRemoteInput(dragPkt(start[0], start[1], end[0], end[1]));
                lastRemotePt = end;
                return true;
            }
            sendRemoteInput(mousePkt(clickMode, end[0], end[1]));
            lastRemotePt = end;
            if (!dragMoved && screen != null) screen.performClick();
            return true;
        }
        return false;
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        // 非缩放、非远程操控时支持左边缘右滑返回，符合大屏单手操作习惯。
        if (!remoteCtrl && zoom <= 1.01f && ev.getPointerCount() == 1) {
            int act = ev.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                edgeSwipeTracking = ev.getRawX() <= dp(24);
                edgeDownX = ev.getRawX();
                edgeDownY = ev.getRawY();
            } else if (act == MotionEvent.ACTION_MOVE && edgeSwipeTracking) {
                float dx = ev.getRawX() - edgeDownX;
                float dy = Math.abs(ev.getRawY() - edgeDownY);
                if (dy > dp(42) && dx < dy) edgeSwipeTracking = false;
            } else if (act == MotionEvent.ACTION_UP && edgeSwipeTracking) {
                edgeSwipeTracking = false;
                float dx = ev.getRawX() - edgeDownX;
                float dy = Math.abs(ev.getRawY() - edgeDownY);
                if (dx > dp(76) && dx > dy * 1.4f) {
                    hangup();
                    finish();
                    return true;
                }
            } else if (act == MotionEvent.ACTION_CANCEL) {
                edgeSwipeTracking = false;
            }
        } else {
            edgeSwipeTracking = false;
        }
        return super.dispatchTouchEvent(ev);
    }


    private void promptRemoteText() {
        android.widget.ScrollView wrap = new android.widget.ScrollView(this);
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
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(tr("发送到白板输入框"))
                .setView(wrap)
                .setPositiveButton(tr("发送"), (d, w) -> {
                    byte[] pkt = textPkt(input.getText().toString());
                    if (pkt != null) sendRemoteInput(pkt);
                })
                .setNegativeButton(tr("取消"), null)
                .create();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        dlg.show();
    }

    private Button deckPill(LinearLayout row, String label, int bg, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(0xffffffff);
        b.setTextSize(11);
        b.setAllCaps(false);
        ui.styleText(b, true);
        b.setStateListAnimator(null);
        b.setBackground(skin(bg, 8));
        BoardAppearance.attachPressFeedback(b);
        b.setPadding(dp(9), dp(2), dp(9), dp(2));
        b.setMinHeight(dp(28));
        b.setMinimumHeight(dp(28));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(dp(2), dp(1), dp(2), dp(1));
        row.addView(b, lp);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private Button actionButton(LinearLayout layout, String label, int bg, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(0xffffffff);
        b.setTextSize(12);
        b.setAllCaps(false);
        ui.styleText(b, true);
        b.setStateListAnimator(null);
        b.setBackground(skin(bg, 9));
        b.setMinHeight(dp(34));
        b.setMinimumHeight(dp(34));
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setPadding(dp(6), 0, dp(6), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.setMargins(dp(3), dp(2), dp(3), 0);
        BoardAppearance.attachPressFeedback(b);
        layout.addView(b, lp);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        previewOnly = getIntent().getBooleanExtra("previewOnly", false);
        autoStart = previewOnly;
        landscape = previewOnly;
        if (previewOnly) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        }

        String roomBase = getIntent().getStringExtra("roomBase");
        if (roomBase != null && !roomBase.isEmpty()) {
            conn = BoardSession.findByBase(this, roomBase);
        }
        if (conn == null) {
            conn = BoardSession.activeConnection(this);
        }
        roomId = conn != null && conn.roomId() != null ? conn.roomId() : getIntent().getStringExtra("room");
        api = BoardApi.forConnection(conn);
        String label = getIntent().getStringExtra("label");
        if (label == null || label.isEmpty()) {
            label = conn != null ? conn.label() : tr("教室");
        }

        getWindow().setStatusBarColor(0xff000000);
        getWindow().setNavigationBarColor(0xff000000);

        LinearLayout layout = new LinearLayout(this);
        rootLayout = layout;
        layout.setBackgroundColor(0xff000000);
        layout.setPadding(dp(4), dp(2), dp(4), dp(4));
        layout.setOrientation(LinearLayout.VERTICAL);
        setContentView(layout);

        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(4), dp(1), dp(4), dp(2));

        Button backBtn = deckPill(topBar, tr("返回"), 0xff2c2c2e, () -> {
            hangup();
            finish();
        });
        backBtn.setMinHeight(dp(26));
        backBtn.setMinimumHeight(dp(26));

        TextView title = new TextView(this);
        title.setTextSize(13);
        title.setTextColor(0xfff5f5f7);
        ui.styleText(title, true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(dp(6), 0, dp(6), 0);
        title.setText(String.format(java.util.Locale.getDefault(), "%s%s", label, tr(previewOnly ? " · 白板画面" : " · 实时通话")));
        topBar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));

        txBadge = new TextView(this);
        txBadge.setTextSize(10);
        txBadge.setSingleLine(true);
        ui.styleText(txBadge, true);
        txBadge.setPadding(dp(6), dp(1), dp(6), dp(1));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-2, -2);
        blp.setMargins(dp(3), 0, dp(4), 0);
        txBadge.setVisibility(View.GONE);
        topBar.addView(txBadge, blp);

        status = new TextView(this);
        status.setTextColor(0xffaeaeb2);
        status.setTextSize(11);
        ui.styleText(status, false);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        status.setText(tr(previewOnly ? "正在连接白板画面…" : "默认关闭手机麦克风"));
        topBar.addView(status);
        layout.addView(topBar, new LinearLayout.LayoutParams(-1, -2));

        stageBox = new FrameLayout(this);
        stageBox.setBackgroundColor(0xff000000);
        screen = new ImageView(this);
        screen.setScaleType(ImageView.ScaleType.FIT_CENTER);
        screen.setBackgroundColor(0xff000000);
        if (previewOnly) {
            screen.setScaleType(ImageView.ScaleType.MATRIX);
            zoomGesture = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector gesture) {
                    changeZoom(zoom * gesture.getScaleFactor());
                    return true;
                }
            });
            screen.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> refreshPictureMatrix());
            attachPreviewTouchHandler(screen);
        } else {
            // 实时通话中轻点画面可快速隐藏或显示工具栏，横屏下获得最大视频视野。
            screen.setOnClickListener(v -> setToolbarHidden(!toolbarHidden));
        }
        screen.setContentDescription(tr("白板现场画面区域"));
        stageBox.addView(screen, new FrameLayout.LayoutParams(-1, -1));

        showToolbarBtn = new Button(this);
        showToolbarBtn.setText(tr("显示工具栏"));
        showToolbarBtn.setTextColor(0xffffffff);
        showToolbarBtn.setTextSize(11);
        showToolbarBtn.setAllCaps(false);
        ui.styleText(showToolbarBtn, true);
        showToolbarBtn.setStateListAnimator(null);
        showToolbarBtn.setBackground(skin(0xcc2c2c2e, 14));
        showToolbarBtn.setPadding(dp(11), dp(4), dp(11), dp(4));
        showToolbarBtn.setMinHeight(dp(28));
        showToolbarBtn.setMinimumHeight(dp(28));
        BoardAppearance.attachPressFeedback(showToolbarBtn);
        showToolbarBtn.setOnClickListener(v -> setToolbarHidden(false));
        showToolbarBtn.setVisibility(View.GONE);
        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
        flp.setMargins(dp(10), dp(10), dp(10), dp(10));
        stageBox.addView(showToolbarBtn, flp);

        layout.addView(stageBox, new LinearLayout.LayoutParams(-1, 0, 1));

        bottomPanel = new LinearLayout(this);
        bottomPanel.setOrientation(LinearLayout.VERTICAL);
        bottomPanel.setPadding(dp(2), dp(2), dp(2), 0);

        if (previewOnly) {
            zoomDeck = new LinearLayout(this);
            zoomDeck.setOrientation(LinearLayout.HORIZONTAL);
            deckPill(zoomDeck, tr("缩小"), 0xff2c2c2e, () -> changeZoom(zoom / 1.25f));
            deckPill(zoomDeck, tr("适应"), 0xff2c2c2e, () -> changeZoom(1f));
            deckPill(zoomDeck, tr("放大"), 0xff2c2c2e, () -> changeZoom(zoom * 1.25f));
            qualityBtn = deckPill(zoomDeck, tr("高清"), 0xff2c2c2e, this::toggleQuality);
            qualityBtn.setVisibility(View.GONE);
            hideBarBtn = deckPill(zoomDeck, tr("隐藏工具栏"), 0xff2c2c2e, () -> setToolbarHidden(true));
            bottomPanel.addView(zoomDeck, new LinearLayout.LayoutParams(-1, -2));

            remoteScroll = new HorizontalScrollView(this);
            remoteScroll.setHorizontalScrollBarEnabled(false);
            remoteScroll.setVisibility(View.GONE);
            LinearLayout remoteDeck = new LinearLayout(this);
            remoteDeck.setOrientation(LinearLayout.HORIZONTAL);
            String[] modeLabels = {tr("左键"), tr("双击"), tr("右键")};
            for (int i = 0; i < modeVals.length; i++) {
                final int mode = modeVals[i];
                modeBtns[i] = deckPill(remoteDeck, modeLabels[i], mode == clickMode ? 0xff007aff : 0xff2c2c2e, () -> {
                    clickMode = mode;
                    updateModeButtons();
                });
            }
            deckPill(remoteDeck, tr("向下滚动"), 0xff2c2c2e, () -> { int[] pt = scrollTarget(); sendRemoteInput(wheelPkt(pt[0], pt[1], -240)); });
            deckPill(remoteDeck, tr("向上滚动"), 0xff2c2c2e, () -> { int[] pt = scrollTarget(); sendRemoteInput(wheelPkt(pt[0], pt[1], 240)); });
            deckPill(remoteDeck, tr("上一页"), 0xff2c2c2e, () -> sendRemoteInput(keyPkt(37, 0)));
            deckPill(remoteDeck, tr("下一页"), 0xff2c2c2e, () -> sendRemoteInput(keyPkt(39, 0)));
            deckPill(remoteDeck, tr("回车"), 0xff2c2c2e, () -> sendRemoteInput(keyPkt(13, 0)));
            deckPill(remoteDeck, "Esc", 0xff2c2c2e, () -> sendRemoteInput(keyPkt(27, 0)));
            deckPill(remoteDeck, tr("输入文字"), 0xff2c2c2e, this::promptRemoteText);
            // 全屏操控条直接平铺不重复的辅助键，移除与工具条重叠的「更多键」折叠入口。
            deckPill(remoteDeck, tr("空格"), 0xff2c2c2e, () -> sendRemoteInput(keyPkt(32, 0)));
            deckPill(remoteDeck, "F5", 0xff2c2c2e, () -> sendRemoteInput(keyPkt(116, 0)));
            deckPill(remoteDeck, "Tab", 0xff2c2c2e, () -> sendRemoteInput(keyPkt(9, 0)));
            deckPill(remoteDeck, tr("退格"), 0xff2c2c2e, () -> sendRemoteInput(keyPkt(8, 0)));
            deckPill(remoteDeck, tr("隐藏工具栏"), 0xff2c2c2e, () -> setToolbarHidden(true));
            remoteScroll.addView(remoteDeck);
            bottomPanel.addView(remoteScroll, new LinearLayout.LayoutParams(-1, -2));

            LinearLayout bar = new LinearLayout(this);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            videoBtn = actionButton(bar, tr("重新连接"), 0xff007aff, () -> start(true));
            ctrlBtn = actionButton(bar, tr("操控白板"), 0xff3a3a3c, () -> setRemoteCtrl(!remoteCtrl));
            sysAudBtn = actionButton(bar, tr("电脑声音：关"), 0xff3a3a3c, () -> toggleBoardAudio(1));
            micAudBtn = actionButton(bar, tr("教室麦：关"), 0xff3a3a3c, () -> toggleBoardAudio(2));
            endBtn = actionButton(bar, tr("结束预览"), 0xffff3b30, () -> {
                hangup();
                finish();
            });
            endBtn.setEnabled(false);
            bottomPanel.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        } else {
            // 实时通话控制条：通话线路选择（自动/HTTPS/WebRTC）放在视频画面下方，附麦克风/静音/横竖屏开关。
            LinearLayout routeRow = new LinearLayout(this);
            callRouteRow = routeRow;
            routeRow.setOrientation(LinearLayout.HORIZONTAL);
            routeRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView routeLbl = new TextView(this);
            callRouteLbl = routeLbl;
            routeLbl.setText(tr("线路"));
            routeLbl.setTextColor(0xffaeaeb2);
            routeLbl.setTextSize(11);
            ui.styleText(routeLbl, false);
            routeLbl.setPadding(dp(4), 0, dp(6), 0);
            routeRow.addView(routeLbl);
            String[] routeLabels = {tr("自动"), "HTTPS", "WebRTC"};
            for (int i = 0; i < routeLabels.length; i++) {
                final int idx = i;
                routeBtns[i] = deckPill(routeRow, routeLabels[i], callRoute == idx ? 0xff007aff : 0xff2c2c2e, () -> {
                    if (working) return;
                    callRoute = idx;
                    updateRouteButtons();
                });
            }
            View spacer = new View(this);
            routeRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1));
            rotateBtn = deckPill(routeRow, tr("横屏观看"), 0xff2c2c2e, () -> {
                landscape = !landscape;
                setRequestedOrientation(landscape ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                rotateBtn.setText(tr(landscape ? "竖屏观看" : "横屏观看"));
            });
            hideBarBtn = deckPill(routeRow, tr("隐藏"), 0xff2c2c2e, () -> setToolbarHidden(true));
            bottomPanel.addView(routeRow, new LinearLayout.LayoutParams(-1, -2));

            LinearLayout optRow = new LinearLayout(this);
            callOptRow = optRow;
            optRow.setOrientation(LinearLayout.HORIZONTAL);
            optRow.setGravity(Gravity.CENTER_VERTICAL);
            micToggle = new CheckBox(this);
            micToggle.setText(tr("开启手机麦克风"));
            micToggle.setTextColor(0xfff5f5f7);
            micToggle.setTextSize(12);
            ui.styleText(micToggle, false);
            micToggle.setChecked(false);
            micToggle.setOnCheckedChangeListener((v, checked) -> onMicToggle(checked));
            optRow.addView(micToggle, new LinearLayout.LayoutParams(0, -2, 1));

            muteToggle = new CheckBox(this);
            muteToggle.setText(tr("静音接收"));
            muteToggle.setTextColor(0xfff5f5f7);
            muteToggle.setTextSize(12);
            ui.styleText(muteToggle, false);
            muteToggle.setChecked(false);
            muteToggle.setOnCheckedChangeListener((v, checked) -> {
                outputMuted = checked;
                status.setText(tr(checked ? "已静音教室扬声器输出" : "已恢复教室声音接收"));
            });
            optRow.addView(muteToggle, new LinearLayout.LayoutParams(-2, -2));
            bottomPanel.addView(optRow, new LinearLayout.LayoutParams(-1, -2));

            LinearLayout bar = new LinearLayout(this);
            callBarRow = bar;
            bar.setOrientation(LinearLayout.HORIZONTAL);
            videoBtn = actionButton(bar, tr("视频通话"), 0xff007aff, () -> {
                if (working) hangup();
                else startByRoute(true);
            });
            audioBtn = actionButton(bar, tr("语音通话"), 0xff34c759, () -> {
                if (working) hangup();
                else startByRoute(false);
            });
            bottomPanel.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        }
        layout.addView(bottomPanel, new LinearLayout.LayoutParams(-1, -2));
        applyOrientationLayout(getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE);
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean isLand = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE;
        landscape = isLand;
        if (rotateBtn != null) rotateBtn.setText(tr(isLand ? "竖屏" : "横屏"));
        applyOrientationLayout(isLand);
        if (screen != null) screen.post(this::refreshPictureMatrix);
    }

    // 横屏时收紧顶栏和底栏占用高度，避免视频画面被多层按钮挤压过小。
    private void applyOrientationLayout(boolean isLand) {
        if (rootLayout != null) {
            rootLayout.setPadding(isLand ? 0 : dp(4), isLand ? 0 : dp(2), isLand ? 0 : dp(4), isLand ? 0 : dp(4));
        }
        if (topBar != null) {
            topBar.setPadding(dp(4), isLand ? 0 : dp(1), dp(4), isLand ? 0 : dp(2));
        }
        if (bottomPanel != null) {
            bottomPanel.setPadding(dp(2), isLand ? 0 : dp(2), dp(2), 0);
        }
        if (!previewOnly && bottomPanel != null && callRouteRow != null && callOptRow != null && callBarRow != null) {
            bottomPanel.setOrientation(isLand ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            bottomPanel.setGravity(Gravity.CENTER_VERTICAL);
            if (callRouteLbl != null) callRouteLbl.setVisibility(isLand ? View.GONE : View.VISIBLE);
            if (micToggle != null) micToggle.setText(tr(isLand ? "麦" : "开启手机麦克风"));
            if (muteToggle != null) muteToggle.setText(tr(isLand ? "静音" : "静音接收"));
            if (isLand) {
                callRouteRow.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
                callOptRow.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
                if (micToggle != null) micToggle.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
                callBarRow.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            } else {
                callRouteRow.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
                callOptRow.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
                if (micToggle != null) micToggle.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
                callBarRow.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
            }
        }
    }

    private void toggleQuality() {
        originalQuality = !originalQuality;
        if (qualityBtn != null) {
            qualityBtn.setText(tr(originalQuality ? "原画" : "高清"));
            qualityBtn.setBackground(skin(originalQuality ? 0xff007aff : 0xff2c2c2e, 9));
        }
        wakePoll();
    }

    private void startByRoute(boolean withVideo) {
        if (conn == null || !conn.isSchool() || roomId == null) {
            status.setText(tr("实时通话需要通过学校服务器连接教室。"));
            return;
        }
        if (callRoute == ROUTE_WEBRTC) {
            askWebRtc();
        } else {
            // 自动与 HTTPS 模式在 Android 原生层优先走低延迟 HTTPS 双通道，WebRTC 模式通过内嵌网页协商。
            askHttps(withVideo);
        }
    }

    private void lockModeButtons(Button active) {
        if (previewOnly) {
            videoBtn.setEnabled(false);
            if (endBtn != null) endBtn.setEnabled(true);
            return;
        }
        for (Button rb : routeBtns) {
            if (rb != null) rb.setEnabled(false);
        }
        for (Button b : new Button[]{videoBtn, audioBtn}) {
            if (b == null) continue;
            if (b == active) {
                b.setText(tr("结束通话"));
                b.setBackground(skin(0xffff3b30, 10));
                b.setEnabled(true);
                b.setVisibility(View.VISIBLE);
            } else {
                b.setVisibility(View.GONE);
            }
        }
    }

    private void restoreModeButtons() {
        if (endBtn != null) endBtn.setEnabled(false);
        if (previewOnly) {
            videoBtn.setEnabled(true);
            return;
        }
        for (Button rb : routeBtns) {
            if (rb != null) rb.setEnabled(true);
        }
        if (videoBtn != null) {
            videoBtn.setText(tr("视频通话"));
            videoBtn.setBackground(skin(0xff007aff, 10));
            videoBtn.setEnabled(true);
            videoBtn.setVisibility(View.VISIBLE);
        }
        if (audioBtn != null) {
            audioBtn.setText(tr("语音通话"));
            audioBtn.setBackground(skin(0xff34c759, 10));
            audioBtn.setEnabled(true);
            audioBtn.setVisibility(View.VISIBLE);
        }
    }

    private void setTxBadge(String text, int bg, int fg) {
        if (txBadge == null) return;
        if (text == null || text.isEmpty()) {
            txBadge.setVisibility(View.GONE);
            return;
        }
        txBadge.setText(text);
        txBadge.setTextColor(fg);
        txBadge.setBackground(pill(bg, 10));
        txBadge.setVisibility(View.VISIBLE);
    }

    @SuppressLint("ClickableViewAccessibility")
    private void attachPreviewTouchHandler(ImageView target) {
        target.setOnTouchListener((v, e) -> remoteCtrl ? handleRemoteTouch(e) : browsePicture(e));
    }

    private static int effectivePort(Uri uri) {
        int p = uri.getPort();
        if (p > 0) return p;
        String scheme = uri.getScheme();
        if ("https".equalsIgnoreCase(scheme)) return 443;
        if ("http".equalsIgnoreCase(scheme)) return 80;
        return -1;
    }

    private static boolean isSameOrigin(Uri a, Uri b) {
        if (a == null || b == null) return false;
        String sa = a.getScheme(), sb = b.getScheme();
        String ha = a.getHost(), hb = b.getHost();
        if (sa == null || sb == null || ha == null || hb == null) return false;
        return sa.equalsIgnoreCase(sb) && ha.equalsIgnoreCase(hb) && effectivePort(a) == effectivePort(b);
    }

    private void closeWebCall() {
        trustedCallOrigin = null;
        if (webCall != null) {
            try {
                webCall.stopLoading();
                webCall.setWebChromeClient(null);
                webCall.setWebViewClient(new WebViewClient());
                webCall.loadUrl("about:blank");
                webCall.clearHistory();
                stageBox.removeView(webCall);
                webCall.destroy();
            } catch (Exception ignored) {
            }
            webCall = null;
        }
    }

    @Override protected void onDestroy() {
        boardAudio.stop(true);
        closeWebCall();
        inputExec.shutdownNow();
        super.onDestroy();
    }

    private void askWebRtc() {
        if (working) return;
        boolean wantMic = micToggle != null && micToggle.isChecked();
        if (wantMic && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingRtc = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 15);
            return;
        }
        startWebRtc();
    }

    // WebRTC 实时通话依赖服务端 /call 页的信令与媒体脚本，此处严格限制来源、跳转和媒体权限范围。
    @SuppressLint("SetJavaScriptEnabled")
    private void startWebRtc() {
        if (!foreground || working || roomId == null) return;
        working = true;
        running = true;
        lockModeButtons(videoBtn);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setTxBadge("WebRTC / TURN", 0x44007aff, 0xff64d2ff);
        status.setText(tr("WebRTC 模式（自动协商 P2P / TURN / HTTPS）"));
        closeWebCall();
        trustedCallOrigin = Uri.parse(api.base);
        webCall = new WebView(this);
        final WebView session = webCall;
        WebSettings ws = webCall.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setMediaPlaybackRequiresUserGesture(false);
        webCall.setBackgroundColor(0xff000000);
        webCall.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri target = req != null ? req.getUrl() : null;
                if (target == null) return true;
                if ("about:blank".equals(target.toString())) return false;
                return !isSameOrigin(target, trustedCallOrigin);
            }
        });
        webCall.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    // 只响应本次前台通话，扫码授权不能转授给网页。每次请求只答复一次。
                    if (isDestroyed() || !foreground || !running || webCall != session || request == null
                            || !isSameOrigin(request.getOrigin(), trustedCallOrigin)) {
                        if (request != null) request.deny();
                        return;
                    }
                    boolean wantMic = micToggle != null && micToggle.isChecked();
                    boolean hasAudio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
                    java.util.ArrayList<String> granted = new java.util.ArrayList<>();
                    for (String res : request.getResources()) {
                        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res) && wantMic && hasAudio) {
                            granted.add(res);
                        }
                    }
                    if (granted.isEmpty()) {
                        request.deny();
                    } else {
                        request.grant(granted.toArray(new String[0]));
                    }
                });
            }
        });
        stageBox.addView(webCall, new FrameLayout.LayoutParams(-1, -1));
        webCall.loadUrl(api.base + "/call#" + roomId + "/room/" + api.token);
    }

    private void askHttps(boolean wantVideo) {
        if (working) return;
        boolean wantMic = micToggle != null && micToggle.isChecked();
        micEnabled = wantMic;
        if (wantMic && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingVideo = wantVideo;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 13);
            return;
        }
        start(wantVideo);
    }

    private void onMicToggle(boolean checked) {
        micEnabled = checked;
        if (!working || !running || previewOnly || webCall != null) return;
        if (!checked) {
            new Thread(this::stopRecorder, "ClassBoard-mic-off").start();
            status.setText(tr("已关闭手机麦克风（仍可听见白板端声音）"));
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 14);
            return;
        }
        new Thread(() -> {
            try {
                openRecorder();
            } catch (IOException ex) {
                micEnabled = false;
                runOnUiThread(() -> {
                    if (!isDestroyed()) {
                        micToggle.setChecked(false);
                        status.setText(String.format(java.util.Locale.getDefault(), "%s%s", tr("无法开启手机麦克风："), ex.getMessage()));
                    }
                });
            }
        }, "ClassBoard-mic-on").start();
    }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] grant) {
        super.onRequestPermissionsResult(request, names, grant);
        boolean granted = grant.length > 0 && grant[0] == PackageManager.PERMISSION_GRANTED;
        if (request == 15) {
            pendingRtc = false;
            if (granted && foreground) startWebRtc();
            else status.setText(tr("需要麦克风权限，或先取消勾选“开启手机麦克风”。"));
        } else if (request == 13) {
            if (granted && foreground) start(pendingVideo);
            else status.setText(tr("需要手机麦克风权限，或先取消勾选“开启手机麦克风”。"));
        } else if (request == 14) {
            if (granted && foreground && working && running) {
                new Thread(() -> {
                    try {
                        openRecorder();
                    } catch (IOException ex) {
                        micEnabled = false;
                        runOnUiThread(() -> {
                            if (!isDestroyed()) {
                                micToggle.setChecked(false);
                                status.setText(String.format(java.util.Locale.getDefault(), "%s%s", tr("无法开启手机麦克风："), ex.getMessage()));
                            }
                        });
                    }
                }, "ClassBoard-mic-on").start();
            } else {
                micEnabled = false;
                if (micToggle != null) micToggle.setChecked(false);
                if (working && running) status.setText(tr("未授予麦克风权限，将继续收听/观看。"));
            }
        }
    }

    private void start(boolean withVideo) {
        if (!foreground || working || conn == null) return;
        working = true;
        running = true;
        lockModeButtons(withVideo ? videoBtn : audioBtn);
        if (!previewOnly) setTxBadge(tr("连接中…"), 0xff2c2c2e, 0xffaeaeb2);
        status.setText(tr("正在连接教室…"));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        new Thread(() -> runCall(withVideo), "ClassBoard-call").start();
    }

    private void openRecorder() throws IOException {
        synchronized (devices) {
            if (!running || !micEnabled || recorder != null) return;
            int rate = 16000;
            int format = AudioFormat.ENCODING_PCM_16BIT;
            int in = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, format);
            if (in <= 0) throw new IOException(tr("手机不支持通话录音格式。"));
            // 仅在成功启动后将录音器交给通话线程，失败时不能留下占用麦克风的实例。
            AudioRecord rec = null;
            try {
                rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        rate, AudioFormat.CHANNEL_IN_MONO, format, Math.max(16000, in));
                if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                    throw new IOException(tr("手机麦克风未就绪。"));
                }
                rec.startRecording();
                if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IOException(tr("无法开始通话录音。"));
                }
                recorder = rec;
            } catch (SecurityException denied) {
                throw new IOException(tr("请允许麦克风权限后重试。"), denied);
            } finally {
                if (rec != null && recorder != rec) rec.release();
            }
        }
    }

    private void stopRecorder() {
        synchronized (devices) {
            if (recorder != null) {
                try { recorder.stop(); } catch (IllegalStateException ignored) {}
                recorder.release();
                recorder = null;
            }
        }
    }

    private void openDevices() throws IOException {
        synchronized (devices) {
            if (!running) return;
            int rate = 16000;
            int format = AudioFormat.ENCODING_PCM_16BIT;
            int out = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, format);
            if (out <= 0) throw new IOException(tr("手机不支持通话音频格式。"));
            speaker = new AudioTrack(AudioManager.STREAM_MUSIC, rate, AudioFormat.CHANNEL_OUT_MONO,
                    format, Math.max(out, 32000), AudioTrack.MODE_STREAM);
            if (speaker.getState() != AudioTrack.STATE_INITIALIZED) {
                throw new IOException(tr("手机扬声器未就绪。"));
            }
            speaker.play();
        }
        if (micEnabled) openRecorder();
    }

    private void closeDevices() {
        synchronized (devices) {
            if (recorder != null) {
                try { recorder.stop(); } catch (IllegalStateException ignored) {}
                recorder.release();
                recorder = null;
            }
            if (speaker != null) {
                try {
                    speaker.pause();
                    speaker.flush();
                } catch (IllegalStateException ignored) {
                }
                speaker.release();
                speaker = null;
            }
        }
    }

    private void hangup() {
        boolean wasWeb = (webCall != null);
        boardAudio.stop(true);
        updateBoardAudioButtons(0);
        closeWebCall();
        running = false;
        previewReady = false;
        lastPreviewBitmap = null;
        setRemoteCtrl(false);
        wakePoll();
        closeDevices();
        screen.setImageDrawable(null);
        if (endBtn != null) endBtn.setEnabled(false);
        setTxBadge("", 0, 0);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (wasWeb) {
            working = false;
            restoreModeButtons();
            status.setText(tr("WebRTC 通话已结束。"));
        } else if (working) {
            for (Button b : new Button[]{videoBtn, audioBtn}) {
                if (b != null && !previewOnly) b.setEnabled(false);
            }
            status.setText(tr("正在结束通话…"));
        }
    }

    @Override public void onStart() {
        super.onStart();
        foreground = true;
        if (autoStart) {
            autoStart = false;
            start(true);
        }
    }

    @Override public void onStop() {
        foreground = false;
        hangup();
        super.onStop();
    }

    private void runCall(boolean withVideo) {
        String sid = null;
        String message = tr("通话已结束。");
        try {
            if (!running || conn == null) return;
            if (previewOnly) {
                if (conn.isSchool()) {
                    supportsOriginal = BoardApi.supportsOriginalPreview(conn);
                    runOnUiThread(() -> {
                        if (!isDestroyed() && qualityBtn != null && supportsOriginal) {
                            qualityBtn.setVisibility(View.VISIBLE);
                        }
                    });
                }
                String lastHash = "00000000";
                PreviewPacer pacer = new PreviewPacer();
                boolean lastOriginal = false;
                while (running) {
                    if (pacer.pendingDisplay) {
                        SystemClock.sleep(16);
                        continue;
                    }
                    long delay = 750;
                    long started = SystemClock.elapsedRealtime();
                    try {
                        boolean wantOrig = supportsOriginal && originalQuality;
                        if (wantOrig != lastOriginal) lastHash = "00000000";
                        lastOriginal = wantOrig;
                        BoardApi.PreviewResult res = BoardApi.previewFrame(conn, lastHash, wantOrig, lastPreviewBitmap);
                        if (!running) break;
                        if (res.kind != BoardApi.PreviewResult.KIND_IDLE) {
                            delay = pacer.delay(BoardApi.hasDirectPreview(conn), remoteCtrl, false, wantOrig,
                                    res.kind == BoardApi.PreviewResult.KIND_UNCHANGED, SystemClock.elapsedRealtime() - started);
                        }
                        if (res.kind == BoardApi.PreviewResult.KIND_STOPPED) {
                            message = tr("白板端已结束预览。");
                            break;
                        }
                        if (res.kind == BoardApi.PreviewResult.KIND_IDLE) {
                            lastHash = "00000000";
                            lastPreviewBitmap = null;
                            runOnUiThread(() -> {
                                if (isDestroyed() || !foreground || !running) return;
                                previewReady = false;
                                screen.setImageDrawable(null);
                                setTxBadge(res.elapsedMs + "ms", 0x33007aff, 0xff64d2ff);
                                status.setText(tr("白板当前没有展示内容"));
                            });
                        } else if (res.kind == BoardApi.PreviewResult.KIND_IMAGE && res.bitmap != null) {
                            lastHash = res.hash != null ? res.hash : "00000000";
                            lastPreviewBitmap = res.bitmap;
                            final Bitmap frame = res.bitmap;
                            final String tag = (wantOrig ? tr("原画") : tr("高清")) + " · " + res.elapsedMs + "ms";
                            pacer.pendingDisplay = true;
                            runOnUiThread(() -> {
                                pacer.pendingDisplay = false;
                                if (isDestroyed() || !foreground || !running) return;
                                screen.setImageBitmap(frame);
                                refreshPictureMatrix();
                                previewReady = screen.getDrawable() != null;
                                setTxBadge(tag, 0x33007aff, 0xff64d2ff);
                                status.setText(!remoteError.isEmpty() ? remoteError
                                        : tr(remoteCtrl ? "远程操控中 · 单指操控，双指缩放" : "白板主屏幕 · 可双指缩放"));
                            });
                        } else if (res.kind == BoardApi.PreviewResult.KIND_UNCHANGED) {
                            final String tag = (wantOrig ? tr("原画") : tr("高清")) + " · " + res.elapsedMs + "ms";
                            runOnUiThread(() -> {
                                if (isDestroyed() || !foreground || !running) return;
                                setTxBadge(tag, 0x33007aff, 0xff64d2ff);
                            });
                        }
                    } catch (Exception ex) {
                        if (!running) break;
                        lastHash = "00000000";
                        final String em = ex.getMessage() == null ? tr("正在重连白板画面…") : ex.getMessage();
                        if (em.contains("白板端已结束预览") || em.contains("白板端已停止共享")) {
                            message = em;
                            break;
                        }
                        runOnUiThread(() -> {
                            if (!isDestroyed() && running) {
                                previewReady = false;
                                status.setText(String.format(java.util.Locale.getDefault(), "%s%s", em, tr(" · 重试中")));
                            }
                        });
                    }
                    synchronized (pollWake) {
                        if (running) {
                            try { pollWake.wait(delay); } catch (InterruptedException ignored) { break; }
                        }
                    }
                }
                return;
            }

            if (roomId == null) throw new IOException(tr("教室编号无效。"));
            String assigned = new String(api.call(roomId, "start", BoardApi.bytes(withVideo ? "V" : "A"), null), StandardCharsets.US_ASCII);
            if (!assigned.matches("[0-9a-f]{32}")) throw new IOException(tr("服务器返回的会话无效。"));
            sid = assigned;
            openDevices();
            final String callSid = sid;
            // 音视频线程和主线程共享回退状态，切回单通道后丢弃旧通道的晚到画面。
            class VideoState {
                volatile boolean split = true;
                volatile long lastFrame;
                volatile String turnTag = "";
            }
            final VideoState video = new VideoState();

            runOnUiThread(() -> {
                if (running) setTxBadge(tr("HTTPS 双通道"), 0x33ff9500, 0xffffb340);
            });
            new Thread(() -> {
                try {
                    String ice = new String(api.call(roomId, "ice", new byte[0], callSid), StandardCharsets.UTF_8);
                    video.turnTag = (ice.contains("\"turn:") || ice.contains("\"turns:")) ? " (TURN)" : "";
                    runOnUiThread(() -> {
                        if (running) setTxBadge(tr(video.split ? "HTTPS 双通道" : "HTTPS 通道") + video.turnTag, 0x33ff9500, 0xffffb340);
                    });
                } catch (Exception ignored) {
                }
            }, "ClassBoard-ice-check").start();


            Thread videoThread = null;
            if (withVideo) {
                videoThread = new Thread(() -> {
                    PreviewPacer videoPacer = new PreviewPacer();
                    while (running && video.split) {
                        if (videoPacer.pendingDisplay) {
                            SystemClock.sleep(16);
                            continue;
                        }
                        try {
                            long videoStart = SystemClock.elapsedRealtime();
                            byte[] jpg = api.call(roomId, "video", new byte[0], callSid);
                            if (!running || !video.split) break;
                            if (jpg.length > 0) {
                                BitmapFactory.Options bounds = new BitmapFactory.Options();
                                bounds.inJustDecodeBounds = true;
                                BitmapFactory.decodeByteArray(jpg, 0, jpg.length, bounds);
                                if (bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outWidth <= 2048 && bounds.outHeight <= 2048) {
                                    BitmapFactory.Options dec = new BitmapFactory.Options();
                                    dec.inPreferredConfig = Bitmap.Config.ARGB_8888;
                                    final Bitmap frame = BitmapFactory.decodeByteArray(jpg, 0, jpg.length, dec);
                                    if (frame != null) {
                                        video.lastFrame = SystemClock.elapsedRealtime();
                                        videoPacer.pendingDisplay = true;
                                        runOnUiThread(() -> {
                                            videoPacer.pendingDisplay = false;
                                            if (running && foreground && video.split) {
                                                screen.setImageBitmap(frame);
                                                status.setText(String.format(java.util.Locale.getDefault(), "%s%s", tr("[HTTPS 双通道] 现场视频通话中"), micEnabled ? "" : tr("（手机已静音）")));
                                            }
                                        });
                                    }
                                }
                            } else if (video.lastFrame > 0 && SystemClock.elapsedRealtime() - video.lastFrame > 3000) {
                                runOnUiThread(() -> {
                                    if (running && foreground && video.split) {
                                        screen.setImageDrawable(null);
                                        status.setText(String.format(java.util.Locale.getDefault(), "%s%s", tr("[HTTPS 双通道] 等待白板共享画面…"), micEnabled ? "" : tr("（手机已静音）")));
                                    }
                                });
                            }
                            // 视频长轮询已计入周期，空响应单独退让以免忙轮询。
                            Thread.sleep(jpg.length == 0 ? 40 : Math.max(3, 40 - (SystemClock.elapsedRealtime() - videoStart)));
                        } catch (BoardApi.Failure f) {
                            if (f.code == 404) {
                                video.split = false;
                                runOnUiThread(() -> {
                                    if (running) setTxBadge(tr("HTTPS 通道") + video.turnTag, 0x33ff9500, 0xffffb340);
                                });
                                break;
                            }
                            if (!running) break;
                            try { Thread.sleep(350); } catch (InterruptedException ignored) { break; }
                        } catch (InterruptedException ignored) {
                            break;
                        } catch (Exception ignored) {
                            if (!running) break;
                            try { Thread.sleep(350); } catch (InterruptedException ignored2) { break; }
                        }
                    }
                }, "ClassBoard-call-video");
                videoThread.setDaemon(true);
                videoThread.start();
            }

            byte[] pcm = new byte[16002];
            long nextTick = SystemClock.elapsedRealtime();
            while (running) {
                int n = 0;
                if (micEnabled) {
                    synchronized (devices) {
                        if (!running) break;
                        if (recorder != null) n = recorder.read(pcm, 2, 16000, AudioRecord.READ_NON_BLOCKING);
                    }
                }
                if (n < 0) throw new IOException(tr("手机麦克风已断开。"));
                pcm[0] = (byte) (n >> 8);
                pcm[1] = (byte) n;
                byte[] payload = Arrays.copyOf(pcm, n + 2);
                byte[] result;
                if (video.split) {
                    try {
                        result = api.call(roomId, "audio", payload, callSid);
                    } catch (BoardApi.Failure f) {
                        if (f.code == 404) {
                            video.split = false;
                            runOnUiThread(() -> {
                                if (running) setTxBadge(tr("HTTPS 通道") + video.turnTag, 0x33ff9500, 0xffffb340);
                            });
                            result = api.call(roomId, "media", payload, callSid);
                        } else {
                            throw f;
                        }
                    }
                } else {
                    result = api.call(roomId, "media", payload, callSid);
                }
                if (!running) break;
                if (result.length < 3 || result[0] != (withVideo ? 'V' : 'A')) {
                    throw new IOException(tr("通话响应无效。"));
                }
                int size = ((result[1] & 255) << 8) | (result[2] & 255);
                int offset = size + 3;
                if ((size & 1) != 0 || size > 16000 || offset > result.length || result.length - offset > 360000) {
                    throw new IOException(tr("通话数据无效。"));
                }
                if (!outputMuted) {
                    synchronized (devices) {
                        if (running && speaker != null && size > 0 && speaker.write(result, 3, size, AudioTrack.WRITE_NON_BLOCKING) < 0) {
                            throw new IOException(tr("扬声器播放失败。"));
                        }
                    }
                }
                if (!video.split) {
                    Bitmap image = null;
                    if (withVideo && result.length > offset) {
                        BitmapFactory.Options bounds = new BitmapFactory.Options();
                        bounds.inJustDecodeBounds = true;
                        BitmapFactory.decodeByteArray(result, offset, result.length - offset, bounds);
                        if (bounds.outWidth < 1 || bounds.outHeight < 1 || bounds.outWidth > 2048 || bounds.outHeight > 2048) {
                            throw new IOException(tr("画面尺寸无效。"));
                        }
                        image = BitmapFactory.decodeByteArray(result, offset, result.length - offset);
                        if (image == null) throw new IOException(tr("画面解码失败。"));
                        video.lastFrame = SystemClock.elapsedRealtime();
                    }
                    final Bitmap frame = image;
                    final boolean stale = video.lastFrame == 0 || SystemClock.elapsedRealtime() - video.lastFrame > 2500;
                    final String micTag = micEnabled ? "" : tr("（手机已静音）");
                    runOnUiThread(() -> {
                        if (!running || !foreground) return;
                        if (frame != null) screen.setImageBitmap(frame);
                        else if (stale) screen.setImageDrawable(null);
                        String stateText = !withVideo ? tr("语音通话中") : stale ? tr("等待白板共享画面…") : tr("视频通话中");
                        status.setText(String.format(java.util.Locale.getDefault(), "%s%s%s", tr("[HTTPS 通道] "), stateText, micTag));
                    });
                } else if (!withVideo || video.lastFrame == 0) {
                    final String micTag = micEnabled ? "" : tr("（手机已静音）");
                    runOnUiThread(() -> {
                        if (running && foreground) {
                            String dualText = !withVideo ? tr("语音通话中") : tr("语音已接通 · 摄像头启动中");
                            status.setText(String.format(java.util.Locale.getDefault(), "%s%s%s", tr("[HTTPS 双通道] "), dualText, micTag));
                        }
                    });
                }
                long nowT = SystemClock.elapsedRealtime();
                nextTick = Math.max(nowT, nextTick + 80);
                long wait = nextTick - nowT;
                if (wait > 4) Thread.sleep(wait);
            }
            if (videoThread != null) videoThread.interrupt();
        } catch (Exception ex) {
            if (running) message = ex.getMessage() == null ? tr("通话中断。") : ex.getMessage();
        } finally {
            running = false;
            closeDevices();
            final String reason = message;
            runOnUiThread(() -> {
                if (!isDestroyed()) {
                    previewReady = false;
                    setRemoteCtrl(false);
                    setTxBadge("", 0, 0);
                    screen.setImageDrawable(null);
                    status.setText(reason);
                    if (endBtn != null) endBtn.setEnabled(false);
                }
            });
            if (sid != null && roomId != null) {
                try { api.call(roomId, "end", new byte[0], sid); } catch (Exception ignored) {}
            }
            runOnUiThread(() -> {
                working = false;
                if (!isDestroyed()) {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    restoreModeButtons();
                }
            });
        }
    }
}
