// 省电定时信息推送任务（JobScheduler，约每 15 分钟唤醒拉取一次新白板消息）。
package school.classboard.teacher;

import android.app.job.JobParameters;
import android.app.job.JobService;

public final class InboxPollJobService extends JobService {
    private volatile Thread worker;

    @Override public boolean onStartJob(final JobParameters params) {
        if (!BoardSession.isPushEnabled(this) || BoardSession.schoolRooms(this).isEmpty()) {
            return false;
        }
        worker = new Thread(() -> {
            try {
                if (!InboxPushManager.appInForeground) {
                    InboxPushManager.poll(getApplicationContext(), true, true);
                }
            } finally {
                jobFinished(params, false);
            }
        }, "ClassBoard-push-job");
        worker.setDaemon(true);
        worker.start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (worker != null) worker.interrupt();
        return true;
    }
}
