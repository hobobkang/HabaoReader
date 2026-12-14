package com.kang.watermelonreader;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;

/**
 * Persisted retry for a close-time progress write.
 *
 * The foreground service normally writes immediately after the
 * activity closes. This job is the second layer: it survives
 * process death and reboot, and retries with exponential
 * backoff if the cloud provider was unavailable. The pending
 * marker in SyncManager plus the full sync on next open are
 * the final fallback (for example after force-stop, which
 * cancels jobs until the user opens the app again).
 */
final class CloseSyncScheduler {
    static final int JOB_ID = 7301;

    private CloseSyncScheduler() {}

    static boolean schedule(Context context, long delayMs) {
        try {
            JobScheduler scheduler = (JobScheduler) context
                    .getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler == null) return false;
            JobInfo.Builder builder = new JobInfo.Builder(
                    JOB_ID,
                    new ComponentName(context,
                            CloseSyncJobService.class))
                    .setPersisted(true)
                    .setBackoffCriteria(30_000L,
                            JobInfo.BACKOFF_POLICY_EXPONENTIAL);
            if (delayMs > 0) builder.setMinimumLatency(delayMs);
            return scheduler.schedule(builder.build())
                    == JobScheduler.RESULT_SUCCESS;
        } catch (Exception e) {
            return false;
        }
    }

    static void cancel(Context context) {
        try {
            JobScheduler scheduler = (JobScheduler) context
                    .getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler != null) scheduler.cancel(JOB_ID);
        } catch (Exception ignored) {}
    }
}
