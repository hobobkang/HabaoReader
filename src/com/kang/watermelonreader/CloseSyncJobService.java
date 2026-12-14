package com.kang.watermelonreader;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Persisted background retry for close-time progress sync. */
public class CloseSyncJobService extends JobService {
    private volatile Thread worker;
    private volatile SyncManager.SyncHandle currentHandle;

    @Override public boolean onStartJob(JobParameters params) {
        worker = new Thread(() -> {
            boolean retry = true;
            try {
                BookStore store = new BookStore(this);
                SyncManager sync = new SyncManager(this, store);
                SyncManager.SyncHandle handle =
                        sync.newSyncHandle("關閉進度同步");
                currentHandle = handle;
                SyncManager.Result result =
                        sync.syncProgressOnly(handle);
                currentHandle = null;
                retry = result.cancelled || result.timedOut
                        || result.busy || result.abandoned
                        || SyncCore.closeSyncNeedsRetry(
                                result.ok,
                                sync.hasPendingProgressChanges());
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
        // System is stopping the job: cancel the bounded sync
        // operation (temp-file write, so no half-written progress
        // file) and ask the system to reschedule. The pending
        // marker + fingerprint check make the retry safe.
        SyncManager.SyncHandle handle = currentHandle;
        if (handle != null) handle.cancel();
        return true;
    }
}
