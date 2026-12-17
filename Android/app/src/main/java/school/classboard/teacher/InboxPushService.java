// 实时信息推送前台服务：应用退到后台或锁屏后持续低开销轮询 /account/inbox-heads，
// 有新白板消息或定时任务反馈时秒级弹出系统通知。
package school.classboard.teacher;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

public final class InboxPushService extends Service {
    private volatile boolean running;
    private Thread worker;

    @Override public void onCreate() {
        super.onCreate();
        InboxPushManager.ensureChannels(this);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!BoardSession.isPushEnabled(this) || BoardSession.schoolRooms(this).isEmpty()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            Notification notif = buildForegroundNotification();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(InboxPushManager.SERVICE_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(InboxPushManager.SERVICE_NOTIF_ID, notif);
            }
            InboxPushManager.lastServiceError = "";
        } catch (Exception e) {
            InboxPushManager.lastServiceError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            InboxPushManager.ensureBackgroundSchedule(this);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!running || worker == null || !worker.isAlive()) {
            running = true;
            InboxPushManager.serviceRunning = true;
            worker = new Thread(this::loop, "ClassBoard-push-service");
            worker.setDaemon(true);
            worker.start();
        }
        return START_STICKY;
    }

    private Notification buildForegroundNotification() {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 1001, open, flags);
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, InboxPushManager.CHANNEL_SERVICE)
                : new Notification.Builder(this);
        return nb.setSmallIcon(R.drawable.teacher_icon)
                 .setContentTitle("课堂白板消息推送运行中")
                 .setContentText("正在接收授权教室的白板消息与学生反馈")
                 .setOngoing(true)
                 .setContentIntent(pi)
                 .build();
    }

    private void loop() {
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                if (!BoardSession.isPushEnabled(this) || BoardSession.schoolRooms(this).isEmpty()) {
                    stopSelf();
                    return;
                }
                // 应用在前台时交由 MainActivity 弹窗提示，避免后台服务抢先推进游标。
                if (!InboxPushManager.appInForeground) {
                    PowerManager.WakeLock wl = null;
                    try {
                        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                        if (pm != null) {
                            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ClassBoard:InboxSvc");
                            wl.setReferenceCounted(false);
                            wl.acquire(20_000L);
                        }
                        InboxPushManager.poll(this, true, true);
                    } finally {
                        if (wl != null) {
                            try {
                                if (wl.isHeld()) wl.release();
                            } catch (Exception ignored) {}
                        }
                    }
                }
                Thread.sleep(12_000L);
            } catch (InterruptedException e) {
                return;
            } catch (Exception ignored) {
                try { Thread.sleep(20_000L); } catch (InterruptedException ie) { return; }
            }
        }
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        InboxPushManager.ensureBackgroundSchedule(this);
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        running = false;
        InboxPushManager.serviceRunning = false;
        if (worker != null) worker.interrupt();
        InboxPushManager.ensureBackgroundSchedule(this);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
