// 后台低功耗定时唤醒接收器：在应用切到后台、锁屏或 Doze 模式下由 AlarmManager 唤醒，
// 短暂持锁执行 /account/inbox-heads 增量轮询并续订下一次唤醒，避免后台推送被系统休眠中断。
package school.classboard.teacher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;

public final class InboxWakeReceiver extends BroadcastReceiver {
    static final String ACTION_WAKE_POLL = "school.classboard.teacher.ACTION_WAKE_POLL";

    @Override public void onReceive(Context context, Intent intent) {
        final Context app = context.getApplicationContext();
        if (!BoardSession.isPushEnabled(app) || BoardSession.schoolRooms(app).isEmpty()) {
            InboxPushManager.cancelWakeAlarm(app);
            return;
        }
        final PendingResult pending = goAsync();
        Thread worker = new Thread(() -> {
            PowerManager.WakeLock wl = null;
            try {
                PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ClassBoard:InboxWake");
                    wl.setReferenceCounted(false);
                    wl.acquire(25_000L);
                }
                if (!InboxPushManager.appInForeground) {
                    InboxPushManager.poll(app, true, true);
                }
            } catch (Exception ignored) {
            } finally {
                if (BoardSession.isPushEnabled(app)
                        && !BoardSession.schoolRooms(app).isEmpty()
                        && "realtime".equals(BoardSession.getPushMode(app))) {
                    InboxPushManager.scheduleNextWakeAlarm(app);
                }
                if (wl != null) {
                    try {
                        if (wl.isHeld()) wl.release();
                    } catch (Exception ignored) {}
                }
                pending.finish();
            }
        }, "ClassBoard-wake-poll");
        worker.setDaemon(true);
        worker.start();
    }
}
