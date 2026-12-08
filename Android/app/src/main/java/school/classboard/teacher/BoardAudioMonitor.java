package school.classboard.teacher;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Base64;
import java.io.IOException;

/** Polls board audio (audmon|mask) on its own thread with a 250ms jitter pre-buffer and 1.2s latency cap. */
final class BoardAudioMonitor {
    interface Listener {
        void onState(int mask);
        void onError(String message);
    }

    private final Object lock = new Object();
    private int mask;
    private int seq;
    private BoardApi activeApi;
    private String activeRoom;
    private AudioTrack track;
    private long writtenSamples;

    synchronized int getMask() {
        return mask;
    }

    void toggle(int bit, BoardApi api, String room, Listener listener) {
        if (api == null || room == null || room.isEmpty()) return;
        int mySeq = 0;
        String prevRoom = null;
        BoardApi prevApi = null;
        boolean startLoop = false;
        synchronized (this) {
            if (activeRoom != null && !activeRoom.equals(room)) {
                prevApi = activeApi;
                prevRoom = activeRoom;
                seq++;
                mask = 0;
                closeTrackLocked();
            }
            mask ^= bit;
            if (mask == 0) {
                prevApi = api;
                prevRoom = room;
                seq++;
                activeApi = null;
                activeRoom = null;
                closeTrackLocked();
                if (listener != null) listener.onState(0);
            } else {
                try {
                    ensureTrackLocked();
                } catch (IOException ex) {
                    mask = 0;
                    activeApi = null;
                    activeRoom = null;
                    closeTrackLocked();
                    if (listener != null) {
                        listener.onState(0);
                        listener.onError(ex.getMessage());
                    }
                    return;
                }
                if (activeRoom == null) {
                    activeApi = api;
                    activeRoom = room;
                    mySeq = ++seq;
                    startLoop = true;
                } else {
                    mySeq = seq;
                }
                if (listener != null) listener.onState(mask);
            }
        }
        if (prevApi != null && prevRoom != null) {
            notifyStopAsync(prevApi, prevRoom);
        }
        if (startLoop) {
            final int runSeq = mySeq;
            Thread t = new Thread(() -> runLoop(runSeq, api, room, listener), "ClassBoard-audmon");
            t.setDaemon(true);
            t.start();
        }
    }

    void stop(boolean notifyBoard) {
        BoardApi prevApi;
        String prevRoom;
        boolean wasActive;
        synchronized (this) {
            wasActive = mask != 0 && activeApi != null && activeRoom != null;
            prevApi = activeApi;
            prevRoom = activeRoom;
            mask = 0;
            seq++;
            activeApi = null;
            activeRoom = null;
            closeTrackLocked();
        }
        if (notifyBoard && wasActive) {
            notifyStopAsync(prevApi, prevRoom);
        }
    }

    private static void notifyStopAsync(BoardApi api, String room) {
        Thread t = new Thread(() -> {
            try { api.plan(room, "audmon|0"); } catch (Exception ignored) {}
        }, "ClassBoard-audmon-stop");
        t.setDaemon(true);
        t.start();
    }

    private void ensureTrackLocked() throws IOException {
        if (track != null) return;
        int rate = 16000, format = AudioFormat.ENCODING_PCM_16BIT;
        int out = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, format);
        if (out <= 0) throw new IOException("手机不支持白板音频播放格式。");
        AudioTrack at = new AudioTrack.Builder()
            .setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            .setAudioFormat(new AudioFormat.Builder()
                .setSampleRate(rate)
                .setEncoding(format)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build())
            .setBufferSizeInBytes(Math.max(out, 64000))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build();
        if (at.getState() != AudioTrack.STATE_INITIALIZED) {
            at.release();
            throw new IOException("手机扬声器未就绪。");
        }
        at.play();
        track = at;
        writtenSamples = 0;
    }

    private void closeTrackLocked() {
        if (track != null) {
            try { track.pause(); track.flush(); } catch (IllegalStateException ignored) {}
            track.release();
            track = null;
        }
        writtenSamples = 0;
    }

    private void playPcm(byte[] pcm) {
        if (pcm == null || pcm.length < 2) return;
        AudioTrack at;
        synchronized (this) {
            at = track;
            if (at == null || mask == 0) return;
            long head = at.getPlaybackHeadPosition() & 0xffffffffL;
            long buffered = Math.max(0L, writtenSamples - head);
            if (buffered > 19200L) return; // > 1.2s backlog: drop to keep latency bounded
            if (buffered < 480L) {
                byte[] lead = new byte[8000]; // 250ms @ 16kHz 16-bit mono
                int n = at.write(lead, 0, lead.length, AudioTrack.WRITE_NON_BLOCKING);
                if (n > 0) writtenSamples += n / 2;
            }
            int len = pcm.length & ~1;
            int n = at.write(pcm, 0, len, AudioTrack.WRITE_NON_BLOCKING);
            if (n > 0) writtenSamples += n / 2;
        }
    }

    private void runLoop(int runSeq, BoardApi api, String room, Listener listener) {
        int errCount = 0;
        while (true) {
            int curMask;
            synchronized (this) {
                if (runSeq != seq || mask == 0) return;
                curMask = mask;
            }
            try {
                String r = api.plan(room, "audmon|" + curMask);
                synchronized (this) {
                    if (runSeq != seq || mask == 0) return;
                }
                if (!r.startsWith("A1|")) {
                    stop(false);
                    if (listener != null) {
                        listener.onState(0);
                        listener.onError("请先将白板端和服务端升级至 3.6.4 及以上版本");
                    }
                    return;
                }
                errCount = 0;
                if (r.length() > 3 && !"A1|stopped".equals(r)) {
                    byte[] pcm = Base64.decode(r.substring(3), Base64.DEFAULT);
                    playPcm(pcm);
                }
                Thread.sleep(120);
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                synchronized (this) {
                    if (runSeq != seq || mask == 0) return;
                }
                errCount++;
                if (errCount >= 12) {
                    stop(false);
                    if (listener != null) {
                        listener.onState(0);
                        String msg = e.getMessage();
                        listener.onError(msg != null && !msg.isEmpty() ? msg : "白板声音连接中断");
                    }
                    return;
                }
                try { Thread.sleep(500); } catch (InterruptedException ie) { return; }
            }
        }
    }
}
