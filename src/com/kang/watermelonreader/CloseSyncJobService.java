package com.kang.watermelonreader;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Persisted background retry for close-time progress sync. */
public class CloseSyncJobService extends JobService {
    private volatile Thread worker;

    @Override public boolean onStartJob(JobParameters params) {
        worker = new Thread(() -> {
            boolean retry = true;
            try {
                BookStore store = new BookStore(this);
                SyncManager sync = new SyncManager(this, store);
                SyncManager.Result result = sync.syncProgressOnly();
                retry = SyncCore.closeSyncNeedsRetry(
                        result.ok, sync.hasPendingProgressChanges());
            } catch (Exception ignored) {
                // Keep the pending marker; JobScheduler backoff
                // and the next-open full sync both retry.
                retry = true;
            }
            jobFinished(params, retry);
        }, "habao-close-sync-job");
        worker.start();
        return true; // work continues on the worker thread
    }

    @Override public boolean onStopJob(JobParameters params) {
        // Do not interrupt a SAF write halfway; ask the system
        // to reschedule. The fingerprint check makes a duplicate
        // run harmless if this write actually completed.
        return true;
    }
}
