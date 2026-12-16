package school.classboard.teacher;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Base64;
import java.io.IOException;

/**
 * 白板双路音频监听（电脑声音 bit=1，教室麦克风 bit=2，混音 mask=3）。
 * 支持学校 HTTPS 与同网直连，短时断网自动重连最多 45 秒，缓冲不足时预留 300 ms 防止卡顿。
 */
final class BoardAudioMonitor {
    interface Listener {
        void onState(int mask);
        void onError(String message);
    }

    private int mask;
    private int seq;
    private BoardSession.Connection activeConn;
    private AudioTrack track;
    private static final int SAMPLE_RATE=16000;
    private static final int MAX_BACKLOG=SAMPLE_RATE*2;
    private long writtenSamples,bufferingSince;
    private int prebufferSamples=4800;

    synchronized int getMask() {
        return mask;
    }

    void toggle(int bit, BoardSession.Connection conn, Listener listener) {
        if (conn == null) return;
        int mySeq = 0;
        BoardSession.Connection prevConn = null;
        boolean startLoop = false;
        synchronized (this) {
            if (activeConn != null && !activeConn.base.equals(conn.base)) {
                prevConn = activeConn;
                seq++;
                mask = 0;
                closeTrackLocked();
            }
            mask ^= bit;
            if (mask == 0) {
                prevConn = conn;
                seq++;
                activeConn = null;
                closeTrackLocked();
                if (listener != null) listener.onState(0);
            } else {
                try {
                    ensureTrackLocked();
                    resetBufferLocked();
                } catch (IOException | IllegalStateException ex) {
                    mask = 0;
                    activeConn = null;
                    closeTrackLocked();
                    if (listener != null) {
                        listener.onState(0);
                        listener.onError(ex.getMessage());
                    }
                    return;
                }
                if (activeConn == null) {
                    activeConn = conn;
                    mySeq = ++seq;
                    startLoop = true;
                } else {
                    mySeq = seq;
                }
                if (listener != null) listener.onState(mask);
            }
        }
        if (prevConn != null) {
            notifyStopAsync(prevConn);
        }
        if (startLoop) {
            final int runSeq = mySeq;
            Thread t = new Thread(() -> runLoop(runSeq, conn, listener), "ClassBoard-audmon");
            t.setDaemon(true);
            t.start();
        }
    }

    void stop(boolean notifyBoard) {
        BoardSession.Connection prevConn;
        boolean wasActive;
        synchronized (this) {
            wasActive = mask != 0 && activeConn != null;
            prevConn = activeConn;
            mask = 0;
            seq++;
            activeConn = null;
            closeTrackLocked();
        }
        if (notifyBoard && wasActive) {
            notifyStopAsync(prevConn);
        }
    }

    private static void notifyStopAsync(BoardSession.Connection conn) {
        Thread t = new Thread(() -> {
            try { BoardApi.callText(conn, "plan", BoardApi.bytes("audmon|0"), null, true, true); } catch (Exception ignored) {}
        }, "ClassBoard-audmon-stop");
        t.setDaemon(true);
        t.start();
    }

    private void ensureTrackLocked() throws IOException {
        if (track != null) return;
        int rate = SAMPLE_RATE, format = AudioFormat.ENCODING_PCM_16BIT;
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
        track = at;
    }

    private void closeTrackLocked() {
        if (track != null) {
            try { track.pause(); track.flush(); } catch (IllegalStateException ignored) {}
            track.release();
            track = null;
        }
        writtenSamples = 0;
    }

    private void resetBufferLocked(){
        track.stop();
        track.flush();
        writtenSamples=0;
        bufferingSince=0;
        prebufferSamples=4800;
    }

    private synchronized void playPcm(int runSeq,int source,byte[] pcm) throws IOException {
        AudioTrack at=track;
        if(at==null||runSeq!=seq||mask!=source)return;
        long head=at.getPlaybackHeadPosition()&0xffffffffL;
        long buffered=Math.max(0,writtenSamples-head);
        if(buffered==0&&at.getPlayState()==AudioTrack.PLAYSTATE_PLAYING){
            at.pause();
            bufferingSince=0;
            prebufferSamples=Math.min(12800,prebufferSamples+1600);
        }
        if(pcm!=null&&buffered<MAX_BACKLOG){
            int size=Math.min(pcm.length,(int)(MAX_BACKLOG-buffered)*2)&~1;
            int count=at.write(pcm,0,size,AudioTrack.WRITE_NON_BLOCKING);
            if(count<0)throw new IOException("无法播放白板声音。");
            if(count>0){
                writtenSamples+=count/2;
                buffered+=count/2;
                if(bufferingSince==0)bufferingSince=android.os.SystemClock.elapsedRealtime();
            }
        }
        if(buffered>0&&at.getPlayState()!=AudioTrack.PLAYSTATE_PLAYING&&
           (buffered>=prebufferSamples||android.os.SystemClock.elapsedRealtime()-bufferingSince>=prebufferSamples*1000/SAMPLE_RATE)){
            at.play();
        }
    }

    private void runLoop(int runSeq, BoardSession.Connection conn, Listener listener) {
        long reconnectSince = 0L;
        while (true) {
            int curMask;
            synchronized (this) {
                if (runSeq != seq || mask == 0) return;
                curMask = mask;
            }
            long started=android.os.SystemClock.elapsedRealtime();
            try {
                String r = BoardApi.callText(conn, "plan", BoardApi.bytes("audmon|" + curMask), null, true, true);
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
                if("A1|stopped".equals(r))throw new IOException("白板声音监听已停止。");
                if (reconnectSince != 0L) {
                    reconnectSince = 0L;
                    if (listener != null) listener.onError("");
                }
                byte[] pcm=r.length()>3?Base64.decode(r.substring(3),Base64.DEFAULT):null;
                playPcm(runSeq,curMask,pcm);
                long remaining=(pcm==null?120:100)-(android.os.SystemClock.elapsedRealtime()-started);
                if(remaining>0)Thread.sleep(remaining);
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                synchronized (this) {
                    if (runSeq != seq || mask == 0) return;
                }
                long now = android.os.SystemClock.elapsedRealtime();
                if (reconnectSince == 0L) {
                    reconnectSince = now;
                    synchronized (this) { if (track != null) resetBufferLocked(); }
                }
                if (now - reconnectSince >= 45_000L) {
                    stop(false);
                    if (listener != null) {
                        listener.onState(0);
                        String msg = e.getMessage();
                        listener.onError(msg != null && !msg.isEmpty() ? msg : "白板声音连接中断");
                    }
                    return;
                }
                if (listener != null) listener.onError("正在恢复白板声音…");
                try { Thread.sleep(1000); } catch (InterruptedException ie) { return; }
            }
        }
    }
}
