// 安卓原生信息推送调度与轮询核心：统一管理通知渠道、实时前台服务与定时 JobScheduler，
// 与前台弹窗共用同步锁与游标，避免重复提醒或漏报历史消息。
package school.classboard.teacher;

import android.Manifest;
import android.app.*;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.*;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.*;

final class InboxPushManager {
    static final String CHANNEL_MESSAGES = "classboard_messages_v2";
    private static final String LEGACY_CHANNEL_MESSAGES = "classboard_messages";
    static final String CHANNEL_SERVICE = "classboard_push_service_v2";
    private static final String LEGACY_CHANNEL_SERVICE = "classboard_push_service";
    static final int SERVICE_NOTIF_ID = 1001;
    static final int JOB_ID = 2001;
    static final int WAKE_ALARM_REQ = 2002;
    static final long WAKE_ALARM_INTERVAL_MS = 60_000L;
    static final Object POLL_LOCK = new Object();

    static volatile boolean appInForeground = false;
    static volatile boolean serviceRunning = false;
    static volatile long lastPollAtMs = 0L;
    static volatile String lastPollError = "";
    static volatile String lastServiceError = "";

    static void ensureChannels(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        try { nm.deleteNotificationChannel(LEGACY_CHANNEL_MESSAGES); } catch (Exception ignored) {}
        try { nm.deleteNotificationChannel(LEGACY_CHANNEL_SERVICE); } catch (Exception ignored) {}
        NotificationChannel msg = new NotificationChannel(CHANNEL_MESSAGES, "白板消息推送", NotificationManager.IMPORTANCE_HIGH);
        msg.setDescription("接收各授权教室的白板发件与学生反馈通知");
        msg.enableVibration(true);
        msg.setVibrationPattern(new long[]{0, 220, 120, 220});
        msg.enableLights(true);
        msg.setShowBadge(true);
        msg.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        AudioAttributes aa = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
        msg.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), aa);
        nm.createNotificationChannel(msg);

        NotificationChannel svc = new NotificationChannel(CHANNEL_SERVICE, "消息推送后台服务", NotificationManager.IMPORTANCE_LOW);
        svc.setDescription("保持课堂白板实时消息推送连接");
        svc.setShowBadge(false);
        svc.setSound(null, null);
        svc.enableVibration(false);
        nm.createNotificationChannel(svc);
    }

    static boolean hasNotificationPermission(Context ctx) {
        if (Build.VERSION.SDK_INT >= 33
                && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    static boolean isIgnoringBatteryOptimizations(Context ctx) {
        if (Build.VERSION.SDK_INT < 23) return true;
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
    }

    static void syncPushState(Context ctx) {
        Context app = ctx.getApplicationContext();
        ensureChannels(app);
        boolean enabled = BoardSession.isPushEnabled(app) && !BoardSession.schoolRooms(app).isEmpty();
        String mode = BoardSession.getPushMode(app);
        JobScheduler scheduler = (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (!enabled) {
            stopRealtimeService(app);
            cancelWakeAlarm(app);
            if (scheduler != null) scheduler.cancel(JOB_ID);
            return;
        }
        if ("realtime".equals(mode)) {
            // 实时模式同时保留低功耗定时唤醒与 JobScheduler 兜底，避免系统休眠或杀后台导致断推。
            scheduleNextWakeAlarm(app);
            schedulePeriodicJob(app);
            if (!serviceRunning) {
                startRealtimeService(app);
            }
        } else {
            stopRealtimeService(app);
            cancelWakeAlarm(app);
            schedulePeriodicJob(app);
        }
    }

    // 仅刷新后台唤醒兜底（不触发 startForegroundService），供退后台时安全调用。
    static void ensureBackgroundSchedule(Context ctx) {
        Context app = ctx.getApplicationContext();
        if (!BoardSession.isPushEnabled(app) || BoardSession.schoolRooms(app).isEmpty()) return;
        if ("realtime".equals(BoardSession.getPushMode(app))) {
            scheduleNextWakeAlarm(app);
        }
        schedulePeriodicJob(app);
    }

    private static void startRealtimeService(Context ctx) {
        Intent intent = new Intent(ctx, InboxPushService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent);
            else ctx.startService(intent);
            lastServiceError = "";
        } catch (Exception e) {
            // Android 12+ 在受限后台无法启动前台服务时自动回退到 JobScheduler。
            lastServiceError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            scheduleNextWakeAlarm(ctx);
            schedulePeriodicJob(ctx);
        }
    }

    static void scheduleNextWakeAlarm(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = wakeAlarmPendingIntent(ctx);
        long triggerAt = SystemClock.elapsedRealtime() + WAKE_ALARM_INTERVAL_MS;
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            }
        } catch (Exception ignored) {}
    }

    static void cancelWakeAlarm(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        try {
            am.cancel(wakeAlarmPendingIntent(ctx));
        } catch (Exception ignored) {}
    }

    private static PendingIntent wakeAlarmPendingIntent(Context ctx) {
        Intent i = new Intent(ctx, InboxWakeReceiver.class).setAction(InboxWakeReceiver.ACTION_WAKE_POLL);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        return PendingIntent.getBroadcast(ctx, WAKE_ALARM_REQ, i, flags);
    }

    // 登录后立即在后台初始化各教室收件游标，避免刚登录时的新消息被首次轮询当作历史跳过。
    static void seedCursorsAsync(Context ctx) {
        final Context app = ctx.getApplicationContext();
        Thread t = new Thread(() -> poll(app, false, false), "ClassBoard-seed-inbox");
        t.setDaemon(true);
        t.start();
    }

    private static void stopRealtimeService(Context ctx) {
        try { ctx.stopService(new Intent(ctx, InboxPushService.class)); } catch (Exception ignored) {}
    }

    private static void schedulePeriodicJob(Context ctx) {
        JobScheduler scheduler = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler == null) return;
        ComponentName cn = new ComponentName(ctx, InboxPollJobService.class);
        JobInfo.Builder b = new JobInfo.Builder(JOB_ID, cn)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(15 * 60 * 1000L)
                .setPersisted(true);
        try { scheduler.schedule(b.build()); } catch (Exception ignored) {}
    }

    // 增量同步学校账号新增授权教室（不恢复本机已手动移除的班级）。
    static boolean syncNewAuthorizedRooms(Context ctx, BoardSession.Connection source, Map<String, Long> heads) {
        if (source == null || !source.isSchool() || heads == null || heads.isEmpty()) return false;
        String origin = source.serverOrigin();
        if (origin == null) return false;
        BoardSession.RoomStore store = BoardSession.load(ctx);
        HashSet<String> existing = new HashSet<>();
        for (BoardSession.Connection c : store.rooms) existing.add(c.base);
        boolean hasNew = false;
        for (String id : heads.keySet()) {
            String base = origin + "/b/" + id;
            if (!existing.contains(base) && !store.removed.contains(base)) {
                hasNew = true;
                break;
            }
        }
        if (!hasNew) return false;
        try {
            ArrayList<BoardSession.Connection> allowed = BoardApi.fetchRooms(origin, source.token, store.aliases);
            BoardSession.RoomStore latest = BoardSession.load(ctx);
            boolean stillSignedIn = false;
            HashSet<String> latestExisting = new HashSet<>();
            for (BoardSession.Connection c : latest.rooms) {
                latestExisting.add(c.base);
                if (origin.equals(c.serverOrigin()) && source.token.equals(c.token)) stillSignedIn = true;
            }
            if (!stillSignedIn) return false;
            boolean changed = false;
            for (BoardSession.Connection c : allowed) {
                if (!latestExisting.contains(c.base) && !latest.removed.contains(c.base)) {
                    latest.rooms.add(c);
                    changed = true;
                }
            }
            if (changed) BoardSession.save(ctx, latest);
            return changed;
        } catch (Exception ignored) {
            return false;
        }
    }

    static final class PollOutcome {
        final ArrayList<BoardApi.InboxItem> newItems = new ArrayList<>();
        final LinkedHashMap<String, Long> pendingCursors = new LinkedHashMap<>();
        boolean roomsUpdated;
    }

    // 按学校会话汇总最新收件序号并增量拉取。commitNow=true 时直接推进游标并弹出系统通知。
    static PollOutcome poll(Context ctx, boolean commitNow, boolean postSystemNotification) {
        PollOutcome outcome = new PollOutcome();
        synchronized (POLL_LOCK) {
            List<BoardSession.Connection> rooms = BoardSession.schoolRooms(ctx);
            if (rooms.isEmpty()) return outcome;
            SharedPreferences prefs = BoardSession.prefs(ctx);
            String firstErr = "";
            LinkedHashMap<String, ArrayList<BoardSession.Connection>> groups = new LinkedHashMap<>();
            for (BoardSession.Connection r : rooms) {
                String k = r.serverOrigin() + "|" + r.token;
                ArrayList<BoardSession.Connection> list = groups.get(k);
                if (list == null) { list = new ArrayList<>(); groups.put(k, list); }
                list.add(r);
            }
            for (ArrayList<BoardSession.Connection> group : groups.values()) {
                BoardSession.Connection source = group.get(0);
                String origin = source.serverOrigin();
                if (origin == null) continue;
                Map<String, Long> heads;
                try {
                    heads = BoardApi.inboxHeads(origin, source.token);
                } catch (Exception e) {
                    if (firstErr.isEmpty() && e.getMessage() != null) firstErr = e.getMessage();
                    continue;
                }
                if (heads != null && syncNewAuthorizedRooms(ctx, source, heads)) {
                    outcome.roomsUpdated = true;
                }
                for (BoardSession.Connection room : group) {
                    if (!BoardSession.stillAuthorized(ctx, room)) continue;
                    String key = room.inboxKey();
                    long previous = prefs.getLong(key, -1L);
                    if (heads != null) {
                        Long head = heads.get(room.roomId());
                        if (head == null || head == previous) continue;
                        if (previous < 0 || head < previous) {
                            prefs.edit().putLong(key, head).apply();
                            continue;
                        }
                    }
                    ArrayList<BoardApi.InboxItem> entries;
                    try {
                        entries = BoardApi.inboxEntries(room, Math.max(0L, previous), false, null);
                    } catch (Exception e) {
                        if (firstErr.isEmpty() && e.getMessage() != null) firstErr = e.getMessage();
                        continue;
                    }
                    long latest = 0L;
                    for (BoardApi.InboxItem item : entries) latest = Math.max(latest, item.id);
                    if (previous < 0 || latest <= previous) {
                        if (latest != previous) prefs.edit().putLong(key, latest).apply();
                        continue;
                    }
                    outcome.pendingCursors.put(key, latest);
                    for (int i = entries.size() - 1; i >= 0; i--) {
                        BoardApi.InboxItem item = entries.get(i);
                        if (item.id > previous) outcome.newItems.add(item);
                    }
                }
            }
            if (commitNow && !outcome.newItems.isEmpty()) {
                // 无系统通知权限时不提前推进游标，确保回到前台后仍可通过应用内弹窗提醒。
                if (!postSystemNotification) {
                    commitCursors(ctx, outcome.pendingCursors);
                } else if (hasNotificationPermission(ctx)) {
                    postNotifications(ctx, outcome.newItems);
                    commitCursors(ctx, outcome.pendingCursors);
                }
            }
            lastPollAtMs = System.currentTimeMillis();
            lastPollError = firstErr;
        }
        return outcome;
    }

    static void commitCursors(Context ctx, Map<String, Long> cursors) {
        if (cursors == null || cursors.isEmpty()) return;
        SharedPreferences.Editor ed = BoardSession.prefs(ctx).edit();
        for (Map.Entry<String, Long> e : cursors.entrySet()) ed.putLong(e.getKey(), e.getValue());
        ed.apply();
    }

    static void postNotifications(Context ctx, List<BoardApi.InboxItem> items) {
        if (items == null || items.isEmpty() || !hasNotificationPermission(ctx)) return;
        ensureChannels(ctx);
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        LinkedHashMap<String, ArrayList<BoardApi.InboxItem>> byRoom = new LinkedHashMap<>();
        for (BoardApi.InboxItem item : items) {
            ArrayList<BoardApi.InboxItem> list = byRoom.get(item.source.base);
            if (list == null) { list = new ArrayList<>(); byRoom.put(item.source.base, list); }
            list.add(item);
        }
        for (Map.Entry<String, ArrayList<BoardApi.InboxItem>> e : byRoom.entrySet()) {
            ArrayList<BoardApi.InboxItem> list = e.getValue();
            BoardSession.Connection room = list.get(0).source;
            StringBuilder body = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) body.append('\n');
                BoardApi.InboxItem it = list.get(i);
                body.append(it.hasImage ? "[图片] " : "").append(it.text);
            }
            String title = room.label() + " · 新白板消息";
            Intent open = new Intent(ctx, InboxActivity.class)
                    .putExtra("roomBase", room.base)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
            int notifId = 3000 + Math.abs(room.base.hashCode() % 10000);
            PendingIntent pi = PendingIntent.getActivity(ctx, notifId, open, flags);
            Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, CHANNEL_MESSAGES)
                    : new Notification.Builder(ctx);
            nb.setSmallIcon(R.drawable.teacher_icon)
              .setContentTitle(title)
              .setContentText(body.toString())
              .setTicker(title + "：" + body)
              .setStyle(new Notification.BigTextStyle().bigText(body.toString()))
              .setCategory(Notification.CATEGORY_MESSAGE)
              .setVisibility(Notification.VISIBILITY_PUBLIC)
              .setShowWhen(true)
              .setWhen(System.currentTimeMillis())
              .setAutoCancel(true)
              .setOnlyAlertOnce(false)
              .setContentIntent(pi)
              .setDefaults(Notification.DEFAULT_ALL)
              .setVibrate(new long[]{0, 220, 120, 220});
            nb.setPriority(Notification.PRIORITY_HIGH);
            // 先清除同教室旧通知再发布，确保连续多条消息均能重新触发横幅与提示音。
            nm.cancel(notifId);
            nm.notify(notifId, nb.build());
        }
    }

    static void sendTestNotification(Context ctx) {
        ensureChannels(ctx);
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        Intent open = new Intent(ctx, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(ctx, 2999, open, flags);
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, CHANNEL_MESSAGES)
                : new Notification.Builder(ctx);
        nb.setSmallIcon(R.drawable.teacher_icon)
          .setContentTitle("课堂白板 · 推送测试")
          .setContentText("信息推送已启用，收到白板来信和学生反馈时将在此提醒。")
          .setTicker("课堂白板 · 推送测试")
          .setCategory(Notification.CATEGORY_MESSAGE)
          .setVisibility(Notification.VISIBILITY_PUBLIC)
          .setShowWhen(true)
          .setWhen(System.currentTimeMillis())
          .setPriority(Notification.PRIORITY_HIGH)
          .setAutoCancel(true)
          .setContentIntent(pi)
          .setDefaults(Notification.DEFAULT_ALL)
          .setVibrate(new long[]{0, 220, 120, 220});
        nm.notify(2999, nb.build());
    }
}
