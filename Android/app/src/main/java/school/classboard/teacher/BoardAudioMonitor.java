package school.classboard.teacher;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Base64;
import java.io.IOException;

/** Plays actual PCM after a short prebuffer and refills after an underrun. */
final class BoardAudioMonitor {
    interface Listener {
        void onState(int mask);
        void onError(String message);
    }

    private int mask;
    private int seq;
    private BoardApi activeApi;
    private String activeRoom;
    private AudioTrack track;
    private static final int SAMPLE_RATE=16000;
    private static final int MAX_BACKLOG=SAMPLE_RATE*2;
    private long writtenSamples,bufferingSince;
    private int prebufferSamples=4800;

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
                    resetBufferLocked();
                } catch (IOException | IllegalStateException ex) {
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

    private void runLoop(int runSeq, BoardApi api, String room, Listener listener) {
        int errCount = 0;
        while (true) {
            int curMask;
            synchronized (this) {
                if (runSeq != seq || mask == 0) return;
                curMask = mask;
            }
            long started=android.os.SystemClock.elapsedRealtime();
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
                if("A1|stopped".equals(r))throw new IOException("白板声音监听已停止。");
                errCount=0;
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
