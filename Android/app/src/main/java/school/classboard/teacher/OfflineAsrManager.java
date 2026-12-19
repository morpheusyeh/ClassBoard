// 应用内离线语音转文字管理（基于 sherpa-onnx，无需 Google 语音服务，下载一次模型后全程离线可用）。
// 模型包复用学校服务端 GET <origin>/downloads/asr（ClassBoard-ASR-Model.zip），也支持纯局域网用户从本机导入 ZIP。
package school.classboard.teacher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult;
import com.k2fsa.sherpa.onnx.OfflineStream;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class OfflineAsrManager {
    interface Callback {
        void onResult(String text);
    }

    private static final int SAMPLE_RATE = 16000;
    private static final int MAX_SECONDS = 60;
    private static final int MAX_SAMPLES = SAMPLE_RATE * MAX_SECONDS;
    private static final int MIN_SAMPLES = SAMPLE_RATE / 4; // 至少 0.25 秒，避免误触空转写
    private static final String[] MODEL_NAMES = {
            "sensevoice.onnx", "model.int8.onnx", "model.onnx", "paraformer.onnx"
    };

    private static final long MAX_ARCHIVE = 512L * 1024 * 1024;
    private static final long MAX_UNPACKED = 1024L * 1024 * 1024;
    // 原生识别器从初始化到释放，以及目录切换和删除，都只能在同一队列中执行。
    private static final ExecutorService ASR_EXEC = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static OfflineRecognizer recognizer;
    private static String loadedKey = "";

    private OfflineAsrManager() {}

    static File modelDir(Context ctx) {
        return AsrModelStore.current(ctx.getFilesDir());
    }

    private static File findModelFile(File dir) {
        for (String name : MODEL_NAMES) {
            File f = new File(dir, name);
            if (f.isFile() && f.length() > 0) return f;
        }
        return null;
    }

    static boolean isModelReady(Context ctx) {
        File dir = modelDir(ctx);
        File tokens = new File(dir, "tokens.txt");
        return tokens.isFile() && tokens.length() > 0 && findModelFile(dir) != null;
    }

    static String modelSummary(Context ctx) {
        File dir = modelDir(ctx);
        File tokens = new File(dir, "tokens.txt");
        File model = findModelFile(dir);
        if (!tokens.isFile() || tokens.length() <= 0 || model == null) {
            return BoardSession.tr(ctx, "未下载");
        }
        long bytes = tokens.length() + model.length();
        String kind = "paraformer.onnx".equals(model.getName()) ? "Paraformer" : "SenseVoice";
        return String.format(Locale.US, "%s（%.1f MB）", kind, bytes / (1024.0 * 1024.0));
    }

    static String resolveSchoolOrigin(Context ctx, String preferred) {
        if (preferred != null && !preferred.trim().isEmpty()) {
            return trimSlash(preferred.trim());
        }
        String saved = BoardSession.prefs(ctx).getString("origin", "");
        if (saved != null && !saved.trim().isEmpty()) {
            return trimSlash(saved.trim());
        }
        BoardSession.RoomStore st = BoardSession.load(ctx);
        for (BoardSession.Connection c : st.rooms) {
            if (c.isSchool() && c.serverOrigin() != null && !c.serverOrigin().trim().isEmpty()) {
                return trimSlash(c.serverOrigin().trim());
            }
        }
        return "";
    }

    private static String trimSlash(String s) {
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static void releaseRecognizer() {
        if (recognizer != null) {
            try { recognizer.release(); } catch (RuntimeException | LinkageError error) {
                android.util.Log.w("OfflineAsr", "释放识别器失败", error);
            } finally {
                recognizer = null;
                loadedKey = "";
            }
        }
    }

    private static boolean alive(Activity activity) {
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    static void deleteModel(Activity activity, Runnable refresh) {
        File root = activity.getFilesDir();
        ASR_EXEC.execute(() -> {
            releaseRecognizer();
            boolean deleted = AsrModelStore.delete(root);
            MAIN.post(() -> {
                if (!alive(activity)) return;
                String message = deleted ? "离线语音模型已删除" : "删除模型失败，请重试。";
                Toast.makeText(activity, BoardSession.tr(activity, message), Toast.LENGTH_SHORT).show();
                refresh.run();
            });
        });
    }

    private static OfflineRecognizer ensureRecognizer(File dir) throws IOException {
        File tokens = new File(dir, "tokens.txt");
        File model = findModelFile(dir);
        if (!tokens.isFile() || tokens.length() <= 0 || model == null) {
            throw new IOException("离线语音模型不完整，请重新下载。");
        }
        String key = model.getAbsolutePath() + ":" + model.length() + ":" + model.lastModified() + ":" + tokens.length();
        if (recognizer != null && key.equals(loadedKey)) {
            return recognizer;
        }
        releaseRecognizer();
        FeatureConfig feat = new FeatureConfig();
        feat.setSampleRate(SAMPLE_RATE);
        feat.setFeatureDim(80);

        OfflineModelConfig modelConfig = new OfflineModelConfig();
        if ("paraformer.onnx".equals(model.getName())) {
            modelConfig.getParaformer().setModel(model.getAbsolutePath());
            modelConfig.setModelType("paraformer");
        } else {
            modelConfig.getSenseVoice().setModel(model.getAbsolutePath());
            modelConfig.getSenseVoice().setLanguage("zh");
            modelConfig.getSenseVoice().setUseInverseTextNormalization(true);
        }
        modelConfig.setTokens(tokens.getAbsolutePath());
        modelConfig.setNumThreads(2);
        modelConfig.setProvider("cpu");
        modelConfig.setDebug(false);

        OfflineRecognizerConfig config = new OfflineRecognizerConfig();
        config.setFeatConfig(feat);
        config.setModelConfig(modelConfig);
        config.setDecodingMethod("greedy_search");

        try {
            recognizer = new OfflineRecognizer(null, config);
            loadedKey = key;
            return recognizer;
        } catch (Throwable t) {
            recognizer = null;
            loadedKey = "";
            throw new IOException("初始化离线语音引擎失败：" + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()), t);
        }
    }

    /**
     * 打开应用内离线语音转文字弹窗。调用前需由 Activity 确保已获得 RECORD_AUDIO 权限。
     */
    static void showDictateDialog(AppearanceActivity activity, String prompt, String preferredOrigin, Callback callback) {
        if (!alive(activity)) return;
        final int epoch = activity.dictationEpoch;
        if (!isModelReady(activity)) {
            String origin = resolveSchoolOrigin(activity, preferredOrigin);
            AlertDialog.Builder b = new AlertDialog.Builder(activity)
                    .setTitle(BoardSession.tr(activity, "下载离线语音识别模型"));
            if (!origin.isEmpty()) {
                b.setMessage(BoardSession.tr(activity,
                        "首次使用应用内语音转文字，需从学校服务器下载一次识别模型（无需 Google 语音服务，下载后全程离线可用）。"))
                        .setPositiveButton(BoardSession.tr(activity, "立即下载"), (d, w) ->
                                downloadModelWithDialog(activity, origin, () -> {
                                    if (epoch == activity.dictationEpoch) startRecordingDialog(activity, prompt, callback);
                                }))
                        .setNegativeButton(BoardSession.tr(activity, "取消"), null);
            } else {
                b.setMessage(BoardSession.tr(activity,
                        "当前未连接学校服务器。请前往「设置 → 离线语音识别」登录学校服务器下载模型，或从本机导入 ClassBoard-ASR-Model.zip。"))
                        .setPositiveButton(BoardSession.tr(activity, "知道了"), null);
            }
            b.show();
            return;
        }
        startRecordingDialog(activity, prompt, callback);
    }

    static void downloadModelWithDialog(Activity activity, String schoolOrigin, Runnable onSuccess) {
        if (!alive(activity)) return;
        String origin = resolveSchoolOrigin(activity, schoolOrigin);
        if (origin.isEmpty()) {
            Toast.makeText(activity, BoardSession.tr(activity, "请先登录学校服务器或从本机导入模型 ZIP。"), Toast.LENGTH_LONG).show();
            return;
        }

        int pad = BoardAppearance.dp(activity, 20);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, BoardAppearance.dp(activity, 14), pad, BoardAppearance.dp(activity, 6));

        TextView status = new TextView(activity);
        status.setText(BoardSession.tr(activity, "正在连接学校服务器…"));
        status.setTextSize(14);
        box.addView(status);

        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        bar.setMax(100);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, -2);
        blp.topMargin = BoardAppearance.dp(activity, 12);
        box.addView(bar, blp);

        AtomicBoolean cancelled = new AtomicBoolean(false);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(BoardSession.tr(activity, "下载离线语音模型"))
                .setView(box)
                .setCancelable(false)
                .setNegativeButton(BoardSession.tr(activity, "取消"), (d, w) -> cancelled.set(true))
                .show();

        final Context appCtx = activity.getApplicationContext();
        ASR_EXEC.execute(() -> {
            File tmpZip = new File(appCtx.getCacheDir(), "classboard-asr-download.zip.tmp");
            HttpURLConnection conn = null;
            try {
                URL url = new URL(origin + "/downloads/asr");
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(60_000);
                conn.setInstanceFollowRedirects(true);
                int code = conn.getResponseCode();
                if (code == 404) {
                    throw new IOException("学校服务端尚未上传离线语音识别模型（ClassBoard-ASR-Model.zip），请联系管理员在学校后台上传。");
                }
                if (code < 200 || code >= 300) {
                    throw new IOException("下载模型失败（HTTP " + code + "）");
                }
                long total = conn.getContentLengthLong();
                try (InputStream in = new BufferedInputStream(conn.getInputStream());
                     FileOutputStream out = new FileOutputStream(tmpZip)) {
                    byte[] buf = new byte[32768];
                    long received = 0;
                    long lastUi = 0;
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (cancelled.get()) throw new IOException("CANCELLED");
                        received += n;
                        if (received > MAX_ARCHIVE) throw new IOException("模型压缩包超过 512 MiB。");
                        out.write(buf, 0, n);
                        long now = System.currentTimeMillis();
                        if (now - lastUi >= 150) {
                            lastUi = now;
                            final long got = received;
                            MAIN.post(() -> {
                                if (!alive(activity) || cancelled.get() || !dialog.isShowing()) return;
                                if (total > 0) {
                                    int pct = (int) Math.min(100, (got * 100L) / total);
                                    bar.setIndeterminate(false);
                                    bar.setProgress(pct);
                                    status.setText(String.format(Locale.US, "正在下载… %.1f MB / %.1f MB (%d%%)",
                                            got / (1024.0 * 1024.0), total / (1024.0 * 1024.0), pct));
                                } else {
                                    bar.setIndeterminate(true);
                                    status.setText(String.format(Locale.US, "正在下载… %.1f MB", got / (1024.0 * 1024.0)));
                                }
                            });
                        }
                    }
                }
                if (total >= 0 && tmpZip.length() != total) throw new IOException("模型下载不完整。");
                if (cancelled.get()) throw new IOException("CANCELLED");
                MAIN.post(() -> {
                    if (!alive(activity) || cancelled.get() || !dialog.isShowing()) return;
                    bar.setIndeterminate(true);
                    status.setText(BoardSession.tr(activity, "正在校验并解压模型…"));
                });
                extractZipToModelDir(appCtx, tmpZip, cancelled);
                MAIN.post(() -> {
                    if (!alive(activity)) return;
                    if (dialog.isShowing()) dialog.dismiss();
                    if (!cancelled.get()) {
                        Toast.makeText(activity, BoardSession.tr(activity, "离线语音模型已就绪"), Toast.LENGTH_SHORT).show();
                        if (onSuccess != null) onSuccess.run();
                    }
                });
            } catch (Exception e) {
                MAIN.post(() -> {
                    if (!alive(activity)) return;
                    if (dialog.isShowing()) dialog.dismiss();
                    if (!cancelled.get()) {
                        String msg = e.getMessage();
                        if (msg == null || msg.trim().isEmpty()) msg = e.getClass().getSimpleName();
                        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show();
                    }
                });
            } finally {
                if (conn != null) conn.disconnect();
                //noinspection ResultOfMethodCallIgnored
                tmpZip.delete();
            }
        });
    }

    static void importModelFromUri(Activity activity, Uri uri, Runnable onSuccess) {
        if (!alive(activity) || uri == null) return;
        int pad = BoardAppearance.dp(activity, 20);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, BoardAppearance.dp(activity, 14), pad, BoardAppearance.dp(activity, 6));

        TextView status = new TextView(activity);
        status.setText(BoardSession.tr(activity, "正在读取并解压离线语音模型…"));
        status.setTextSize(14);
        box.addView(status);

        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, -2);
        blp.topMargin = BoardAppearance.dp(activity, 12);
        box.addView(bar, blp);

        AtomicBoolean cancelled = new AtomicBoolean(false);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(BoardSession.tr(activity, "导入离线语音模型"))
                .setView(box)
                .setCancelable(false)
                .setNegativeButton(BoardSession.tr(activity, "取消"), (d, w) -> cancelled.set(true))
                .show();

        final Context appCtx = activity.getApplicationContext();
        ASR_EXEC.execute(() -> {
            File tmpZip = new File(appCtx.getCacheDir(), "classboard-asr-import.zip.tmp");
            try {
                try (InputStream in = appCtx.getContentResolver().openInputStream(uri);
                     FileOutputStream out = new FileOutputStream(tmpZip)) {
                    if (in == null) throw new IOException("无法读取所选文件。");
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (cancelled.get()) throw new IOException("CANCELLED");
                        if (out.getChannel().position() + n > MAX_ARCHIVE) throw new IOException("模型压缩包超过 512 MiB。");
                        out.write(buf, 0, n);
                    }
                }
                extractZipToModelDir(appCtx, tmpZip, cancelled);
                MAIN.post(() -> {
                    if (!alive(activity)) return;
                    if (dialog.isShowing()) dialog.dismiss();
                    if (!cancelled.get()) {
                        Toast.makeText(activity, BoardSession.tr(activity, "离线语音模型导入成功"), Toast.LENGTH_SHORT).show();
                        if (onSuccess != null) onSuccess.run();
                    }
                });
            } catch (Exception e) {
                MAIN.post(() -> {
                    if (!alive(activity)) return;
                    if (dialog.isShowing()) dialog.dismiss();
                    if (!cancelled.get()) {
                        String msg = e.getMessage();
                        if (msg == null || msg.trim().isEmpty()) msg = e.getClass().getSimpleName();
                        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show();
                    }
                });
            } finally {
                //noinspection ResultOfMethodCallIgnored
                tmpZip.delete();
            }
        });
    }

    private static boolean isWantedModelEntry(String baseName) {
        if ("tokens.txt".equals(baseName)) return true;
        for (String name : MODEL_NAMES) {
            if (name.equals(baseName)) return true;
        }
        return false;
    }

    private static void extractZipToModelDir(Context ctx, File zipFile, AtomicBoolean cancelled) throws IOException {
        File staging = new File(ctx.getFilesDir(), "asr_staging");
        AsrModelStore.remove(staging);
        if (!staging.mkdirs()) throw new IOException("无法创建模型临时目录。");

        boolean ok = false;
        try {
            try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
                byte[] buf = new byte[32768];
                ZipEntry entry;
                long unpacked = 0;
                int entries = 0;
                while ((entry = zis.getNextEntry()) != null) {
                    if (cancelled.get()) throw new IOException("CANCELLED");
                    if (++entries > 256) throw new IOException("模型包文件过多。");
                    String rawName = entry.getName().replace('\\', '/');
                    String baseName = rawName.substring(rawName.lastIndexOf('/') + 1);
                    // 仅按白名单文件名写入。跳过的条目也计入解压上限，读到末尾校验 CRC。
                    File output = !entry.isDirectory() && isWantedModelEntry(baseName)
                            ? new File(staging, baseName) : null;
                    if (output != null && output.exists()) throw new IOException("模型包文件重复。");
                    try (FileOutputStream stream = output == null ? null : new FileOutputStream(output)) {
                        int count;
                        while ((count = zis.read(buf)) != -1) {
                            if (cancelled.get()) throw new IOException("CANCELLED");
                            unpacked += count;
                            if (unpacked > MAX_UNPACKED) throw new IOException("解压模型超过 1 GiB。");
                            if (stream != null) stream.write(buf, 0, count);
                        }
                    }
                    zis.closeEntry();
                }
            }
            File tokens = new File(staging, "tokens.txt");
            File model = findModelFile(staging);
            if (!tokens.isFile() || tokens.length() <= 0 || model == null) {
                throw new IOException("模型包缺少 tokens.txt 或识别模型文件（.onnx）。");
            }
            if (cancelled.get()) throw new IOException("CANCELLED");
            // 加载候选模型并创建识别流后才切换目录；取消或初始化失败均保留旧包。
            releaseRecognizer();
            try {
                ensureRecognizer(staging).createStream().release();
            } catch (Throwable error) {
                throw new IOException("模型加载验证失败。", error);
            } finally {
                releaseRecognizer();
            }
            if (cancelled.get()) throw new IOException("CANCELLED");
            AsrModelStore.install(ctx.getFilesDir(), staging);
            ok = true;
        } finally {
            if (!ok) AsrModelStore.remove(staging);
        }
    }

    private static void startRecordingDialog(AppearanceActivity activity, String prompt, Callback callback) {
        if (!alive(activity) || activity.cancelDictation != null) return;

        int minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) {
            Toast.makeText(activity, BoardSession.tr(activity, "当前设备不支持 16kHz 麦克风录音。"), Toast.LENGTH_LONG).show();
            return;
        }
        int bufBytes = Math.max(minBuf * 2, SAMPLE_RATE * 2 / 5); // 约 200ms 缓冲
        AudioRecord recorder;
        try {
            recorder = new AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes);
        } catch (SecurityException se) {
            Toast.makeText(activity, BoardSession.tr(activity, "语音转文字需要麦克风权限"), Toast.LENGTH_SHORT).show();
            return;
        } catch (Exception e) {
            Toast.makeText(activity, BoardSession.tr(activity, "无法打开麦克风，请检查是否被其他应用占用。"), Toast.LENGTH_LONG).show();
            return;
        }
        if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
            recorder.release();
            Toast.makeText(activity, BoardSession.tr(activity, "麦克风初始化失败，请重试。"), Toast.LENGTH_LONG).show();
            return;
        }

        int pad = BoardAppearance.dp(activity, 20);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(pad, BoardAppearance.dp(activity, 14), pad, BoardAppearance.dp(activity, 6));

        TextView status = new TextView(activity);
        status.setText(BoardSession.tr(activity, "正在聆听… 0.0 秒"));
        status.setTextSize(15);
        box.addView(status);

        ProgressBar levelBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        levelBar.setMax(100);
        levelBar.setProgress(0);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, -2);
        blp.topMargin = BoardAppearance.dp(activity, 12);
        box.addView(levelBar, blp);

        TextView hint = new TextView(activity);
        hint.setText(BoardSession.tr(activity, "说完后点击「完成识别」（本地离线转文字，最长 60 秒）"));
        hint.setTextSize(12);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-1, -2);
        hlp.topMargin = BoardAppearance.dp(activity, 10);
        box.addView(hint, hlp);

        AtomicBoolean recording = new AtomicBoolean(true);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        ByteArrayOutputStream pcmOut = new ByteArrayOutputStream(SAMPLE_RATE * 2 * 8);

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(prompt != null && !prompt.trim().isEmpty() ? prompt : BoardSession.tr(activity, "语音转文字"))
                .setView(box)
                .setCancelable(false)
                .setPositiveButton(BoardSession.tr(activity, "完成识别"), null)
                .setNegativeButton(BoardSession.tr(activity, "取消"), (d, w) -> {
                    cancelled.set(true);
                    recording.set(false);
                })
                .show();

        // 主线程负责失效和关闭弹窗，录音线程独占 AudioRecord，避免跨线程重复释放。
        Runnable cancel = () -> {
            cancelled.set(true);
            recording.set(false);
            if (dialog.isShowing()) dialog.dismiss();
        };
        activity.cancelDictation = cancel;
        dialog.setOnDismissListener(d -> {
            recording.set(false);
            if (activity.cancelDictation == cancel) activity.cancelDictation = null;
        });

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            recording.set(false);
            v.setEnabled(false);
            status.setText(BoardSession.tr(activity, "正在本地识别…"));
            levelBar.setIndeterminate(true);
        });

        final Context appCtx = activity.getApplicationContext();
        Thread recThread = new Thread(() -> {
            int totalSamples = 0;
            try {
                if (cancelled.get()) return;
                recorder.startRecording();
                short[] chunk = new short[1600]; // 100ms @ 16kHz
                byte[] byteChunk = new byte[chunk.length * 2];
                while (recording.get() && totalSamples < MAX_SAMPLES) {
                    int n = recorder.read(chunk, 0, chunk.length, AudioRecord.READ_NON_BLOCKING);
                    if (n <= 0) {
                        if (n < 0) throw new IOException("AudioRecord.read: " + n);
                        Thread.sleep(20);
                        continue;
                    }
                    int take = Math.min(n, MAX_SAMPLES - totalSamples);
                    double sumSq = 0;
                    for (int i = 0; i < take; i++) {
                        short s = chunk[i];
                        byteChunk[i * 2] = (byte) (s & 0xff);
                        byteChunk[i * 2 + 1] = (byte) ((s >> 8) & 0xff);
                        sumSq += (double) s * s;
                    }
                    pcmOut.write(byteChunk, 0, take * 2);
                    totalSamples += take;

                    double rms = Math.sqrt(sumSq / Math.max(1, take));
                    int level = (int) Math.min(100, (rms / 6000.0) * 100.0);
                    float secs = totalSamples / (float) SAMPLE_RATE;
                    MAIN.post(() -> {
                        if (!alive(activity) || !recording.get() || !dialog.isShowing()) return;
                        status.setText(String.format(Locale.US, "正在聆听… %.1f 秒", secs));
                        levelBar.setProgress(level);
                    });
                }
            } catch (Exception error) {
                MAIN.post(() -> {
                    if (cancelled.get() || !alive(activity)) return;
                    dialog.dismiss();
                    Toast.makeText(activity, BoardSession.tr(activity, "录音失败，请重试。"), Toast.LENGTH_SHORT).show();
                });
                return;
            } finally {
                try { recorder.stop(); } catch (Throwable ignored) {}
                try { recorder.release(); } catch (Throwable ignored) {}
            }

            if (cancelled.get()) return;

            final byte[] raw = pcmOut.toByteArray();
            final int sampleCount = raw.length / 2;
            if (sampleCount < MIN_SAMPLES) {
                MAIN.post(() -> {
                    if (!alive(activity)) return;
                    if (dialog.isShowing()) dialog.dismiss();
                    if (!cancelled.get()) {
                        Toast.makeText(activity, BoardSession.tr(activity, "录音时间太短，请重试。"), Toast.LENGTH_SHORT).show();
                    }
                });
                return;
            }

            MAIN.post(() -> {
                if (alive(activity) && !cancelled.get() && dialog.isShowing()) {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
                    status.setText(BoardSession.tr(activity, "正在本地识别…"));
                    levelBar.setIndeterminate(true);
                }
            });

            ASR_EXEC.execute(() -> {
                if (cancelled.get()) return;
                try {
                    float[] samples = new float[sampleCount];
                    for (int i = 0; i < sampleCount; i++) {
                        int lo = raw[i * 2] & 0xff;
                        int hi = raw[i * 2 + 1];
                        short s = (short) ((hi << 8) | lo);
                        samples[i] = s / 32768.0f;
                    }
                    OfflineRecognizer rec = ensureRecognizer(modelDir(appCtx));
                    if (cancelled.get()) return;
                    OfflineStream stream = rec.createStream();
                    String text = "";
                    try {
                        stream.acceptWaveform(samples, SAMPLE_RATE);
                        rec.decode(stream);
                        OfflineRecognizerResult res = rec.getResult(stream);
                        if (res != null && res.getText() != null) {
                            text = res.getText().trim();
                        }
                    } finally {
                        try { stream.release(); } catch (Throwable ignored) {}
                    }
                    final String finalText = text;
                    MAIN.post(() -> {
                        if (!alive(activity)) return;
                        if (dialog.isShowing()) dialog.dismiss();
                        if (cancelled.get()) return;
                        if (finalText.isEmpty()) {
                            Toast.makeText(activity, BoardSession.tr(activity, "未识别到有效语音，请重试。"), Toast.LENGTH_SHORT).show();
                        } else if (callback != null) {
                            callback.onResult(finalText);
                        }
                    });
                } catch (Throwable t) {
                    final String err = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                    MAIN.post(() -> {
                        if (!alive(activity)) return;
                        if (dialog.isShowing()) dialog.dismiss();
                        if (!cancelled.get()) {
                            Toast.makeText(activity, err, Toast.LENGTH_LONG).show();
                        }
                    });
                }
            });
        }, "classboard-asr-rec");
        recThread.start();
    }
}
