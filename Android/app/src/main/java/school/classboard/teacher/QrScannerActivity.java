// 教室二维码扫码页：使用后置相机预览 + ZXing 解码，识别白板 HTTPS 或局域网配对二维码。
package school.classboard.teacher;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.hardware.Camera;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import java.util.*;

@SuppressWarnings("deprecation")
public final class QrScannerActivity extends AppearanceActivity implements SurfaceHolder.Callback, Camera.PreviewCallback {
    private static final int REQ_CAMERA = 31;
    private Camera camera;
    private SurfaceView surface;
    private TextView hint;
    private boolean finished;
    private long lastDecodeAt;
    private final MultiFormatReader reader = new MultiFormatReader();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
        reader.setHints(hints);

        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(BoardAppearance.dp(this, 14), BoardAppearance.dp(this, 12), BoardAppearance.dp(this, 14), BoardAppearance.dp(this, 12));
        top.setBackgroundColor(0x99000000);

        Button cancel = new Button(this);
        cancel.setText(tr("取消"));
        cancel.setTextColor(Color.WHITE);
        cancel.setAllCaps(false);
        cancel.setStateListAnimator(null);
        cancel.setBackground(ui.buttonSkin(this, 0x55ffffff, 10, 0));
        BoardAppearance.attachPressFeedback(cancel);
        cancel.setOnClickListener(v -> finish());
        top.addView(cancel);

        TextView title = new TextView(this);
        title.setText("对准白板二维码");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17);
        ui.styleText(title, true);
        title.setPadding(BoardAppearance.dp(this, 14), 0, 0, 0);
        top.addView(title);
        root.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        hint = new TextView(this);
        hint.setText("请将相机对准白板显示的教室或配对二维码");
        hint.setTextColor(0xffeeeeee);
        hint.setTextSize(14);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(BoardAppearance.dp(this, 18), BoardAppearance.dp(this, 12), BoardAppearance.dp(this, 18), BoardAppearance.dp(this, 24));
        hint.setBackgroundColor(0x99000000);
        root.addView(hint, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        setContentView(root);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_CAMERA) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
                openCamera(surface.getHolder());
            } else {
                hint.setText("请在系统设置中允许课堂白板使用相机。");
            }
        }
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera(holder);
        }
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        releaseCamera();
    }

    @Override protected void onPause() {
        releaseCamera();
        super.onPause();
    }

    private void openCamera(SurfaceHolder holder) {
        if (camera != null || finished) return;
        try {
            camera = Camera.open();
            if (camera == null) { hint.setText("此设备没有可用的后置相机。"); return; }
            camera.setDisplayOrientation(90);
            Camera.Parameters params = camera.getParameters();
            List<String> modes = params.getSupportedFocusModes();
            if (modes != null && modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            }
            camera.setParameters(params);
            camera.setPreviewDisplay(holder);
            camera.setPreviewCallback(this);
            camera.startPreview();
        } catch (Exception e) {
            String err = e.getMessage() == null ? tr("请重试") : e.getMessage();
            hint.setText(String.format(java.util.Locale.getDefault(), "%s%s", tr("无法启动相机："), err));
            releaseCamera();
        }
    }

    private void releaseCamera() {
        if (camera != null) {
            try { camera.setPreviewCallback(null); camera.stopPreview(); } catch (Exception ignored) {}
            try { camera.release(); } catch (Exception ignored) {}
            camera = null;
        }
    }

    @Override public void onPreviewFrame(byte[] data, Camera cam) {
        if (finished || data == null || cam == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastDecodeAt < 180) return;
        lastDecodeAt = now;
        try {
            Camera.Size size = cam.getParameters().getPreviewSize();
            if (size == null) return;
            PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(data, size.width, size.height, 0, 0, size.width, size.height, false);
            BinaryBitmap bmp = new BinaryBitmap(new HybridBinarizer(src));
            Result result = reader.decodeWithState(bmp);
            if (result != null && result.getText() != null && !result.getText().isEmpty()) {
                finished = true;
                releaseCamera();
                setResult(RESULT_OK, new Intent().putExtra("qr", result.getText()));
                finish();
            }
        } catch (ReaderException ignored) {
        } catch (Exception ignored) {
        } finally {
            reader.reset();
        }
    }
}
