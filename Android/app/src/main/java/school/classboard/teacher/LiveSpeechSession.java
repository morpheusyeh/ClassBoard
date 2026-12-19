// 教师端单向实时讲话会话（scene B0 / C / E 协议）。
// 队列最多保留最近 3 块音频，拖图或短时拥堵时优先发送近期声音，调整白板图片期间保持麦克风不断开。
package school.classboard.teacher;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;

final class LiveSpeechSession {
    interface Listener {
        void onSpeechStateChanged(boolean active, String note);
    }

    private static final LiveSpeechSession INSTANCE = new LiveSpeechSession();
    static LiveSpeechSession get() { return INSTANCE; }

    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private volatile boolean active;
    private volatile String note = "";
    private volatile Thread workerThread;
    private volatile Thread captureThread;

    private LiveSpeechSession() {}

    boolean isActive() { return active; }
    String getNote() { return note; }

    void addListener(Listener l) {
        if (l != null) listeners.addIfAbsent(l);
    }

    void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void publish(boolean isActive, String message) {
        this.active = isActive;
        this.note = message == null ? "" : message;
        for (Listener l : listeners) {
            try { l.onSpeechStateChanged(this.active, this.note); } catch (Exception ignored) {}
        }
    }

    synchronized void start(BoardSession.Connection room) {
        if (active || room == null) return;
        publish(true, "正在连接白板…");
        Thread t = new Thread(() -> runSession(room), "ClassBoard-live-speech");
        t.setDaemon(true);
        workerThread = t;
        t.start();
    }

    synchronized void stop() {
        if (!active && workerThread == null) return;
        active = false;
        Thread ct = captureThread;
        if (ct != null) ct.interrupt();
        Thread wt = workerThread;
        if (wt != null) wt.interrupt();
    }

    private void runSession(BoardSession.Connection room) {
        final String id = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(3);
        final byte[] sentinel = new byte[0];
        boolean opened = false;
        AudioRecord mic = null;
        String endNote = "实时讲话已结束。";
        try {
            int rate = 16000;
            int minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) throw new IOException("设备不支持 16 kHz 麦克风采样。");
            mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuf, 16000));
            if (mic.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("无法初始化麦克风。");

            BoardApi.deliver(room, "scene", BoardApi.bytes("B0" + id));
            opened = true;
            if (!active) return;

            mic.startRecording();
            if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IOException("无法开启麦克风。");
            String channel = room.isSchool() ? "HTTPS 单向通道" : "局域网 HTTP 单向通道";
            publish(true, "[" + channel + "] 正在把手机麦克风声音传到白板。");

            final AudioRecord recorder = mic;
            Thread cap = new Thread(() -> {
                byte[] chunk = new byte[12800];
                try {
                    while (active && !Thread.currentThread().isInterrupted()) {
                        int filled = 0;
                        while (filled < chunk.length && active && !Thread.currentThread().isInterrupted()) {
                            int n = recorder.read(chunk, filled, chunk.length - filled);
                            if (n < 0) return;
                            filled += n;
                        }
                        if (!active || filled <= 0) break;
                        byte[] packet = new byte[filled];
                        System.arraycopy(chunk, 0, packet, 0, filled);
                        // 队列满时丢弃最旧块，保证近期声音优先送达。
                        while (!queue.offer(packet)) { queue.poll(); }
                    }
                } finally {
                    while (!queue.offer(sentinel)) { queue.poll(); }
                }
            }, "ClassBoard-live-speech-cap");
            cap.setDaemon(true);
            captureThread = cap;
            cap.start();

            byte[] prefix = BoardApi.bytes("C" + id);
            while (active && !Thread.currentThread().isInterrupted()) {
                byte[] pcm = queue.take();
                if (pcm == sentinel || !active) break;
                byte[] body = new byte[prefix.length + pcm.length];
                System.arraycopy(prefix, 0, body, 0, prefix.length);
                System.arraycopy(pcm, 0, body, prefix.length, pcm.length);
                BoardApi.exchangeRoom(room, "scene", body, null, "api", true, true);
            }
        } catch (InterruptedException ignored) {
        } catch (SecurityException denied) {
            // 白板可能已收到开始命令，仍由 finally 关闭通道并释放麦克风。
            if (active) endNote = "请允许麦克风权限后重试。";
        } catch (Exception e) {
            if (active) endNote = e.getMessage() == null ? "实时讲话中断。" : e.getMessage();
        } finally {
            active = false;
            captureThread = null;
            if (mic != null) {
                try { if (mic.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) mic.stop(); } catch (Exception ignored) {}
                try { mic.release(); } catch (Exception ignored) {}
            }
            if (opened) {
                try { BoardApi.exchangeRoom(room, "scene", BoardApi.bytes("E" + id), null, "api", true, true); }
                catch (Exception e) { endNote += " 白板结束确认未收到。"; }
            }
            workerThread = null;
            publish(false, endNote);
        }
    }
}
