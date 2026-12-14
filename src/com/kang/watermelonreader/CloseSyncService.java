package com.kang.watermelonreader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Immediate close-time progress writer.
 *
 * MainActivity starts this while it is still in the foreground,
 * then finishes without waiting. The foreground service keeps
 * the process alive long enough to write this device's progress
 * file through SAF. If it fails or the process is killed, the
 * persisted pending marker, CloseSyncJobService retry and the
 * full sync on next open still carry the change to the cloud.
 */
public class CloseSyncService extends Service {
    private static final int NOTIFICATION_ID = 7302;
    private static final String CHANNEL_ID = "close-sync";

    private final Object stateLock = new Object();
    private boolean running;
    private boolean runAgain;
    private int latestStartId;
    private volatile SyncManager.SyncHandle currentHandle;

    static boolean start(Context context) {
        try {
            Intent intent = new Intent(context,
                    CloseSyncService.class);
            if (Build.VERSION.SDK_INT >= 26)
                context.startForegroundService(intent);
            else
                context.startService(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    @Override public int onStartCommand(Intent intent,
            int flags, int startId) {
        synchronized (stateLock) {
            latestStartId = startId;
            if (running) {
                runAgain = true;
                return START_STICKY;
            }
            running = true;
        }
        if (!startForegroundQuietly()) {
            synchronized (stateLock) { running = false; }
            CloseSyncScheduler.schedule(this, 0);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        new Thread(this::runLoop, "habao-close-sync").start();
        return START_STICKY;
    }

    private void runLoop() {
        while (true) {
            boolean settled = false;
            try {
                BookStore store = new BookStore(this);
                SyncManager sync = new SyncManager(this, store);
                SyncManager.SyncHandle handle =
                        sync.newSyncHandle("關閉進度同步");
                currentHandle = handle;
                SyncManager.Result result =
                        sync.syncProgressOnly(handle);
                currentHandle = null;
                settled = !result.cancelled && !result.timedOut
                        && !result.busy && !result.abandoned
                        && !SyncCore.closeSyncNeedsRetry(
                                result.ok,
                                sync.hasPendingProgressChanges());
            } catch (Exception ignored) {
                settled = false;
            }
            if (settled) {
                CloseSyncScheduler.cancel(this);
            } else {
                // Provider offline / permission hiccup / a newer
                // local change landed during the write: persisted
                // job retries, next open full-syncs as well.
                CloseSyncScheduler.schedule(this, 30_000L);
            }
            synchronized (stateLock) {
                if (runAgain) {
                    runAgain = false;
                    continue;
                }
                running = false;
            }
            try {
                stopForeground(true);
            } catch (Exception ignored) {}
            stopSelf(latestStartId);
            return;
        }
    }

    @Override public void onDestroy() {
        SyncManager.SyncHandle handle = currentHandle;
        if (handle != null) handle.cancel();
        super.onDestroy();
    }

    private boolean startForegroundQuietly() {
        try {
            NotificationManager manager = (NotificationManager)
                    getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && manager != null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID, "閱讀進度保存",
                        NotificationManager.IMPORTANCE_LOW);
                channel.setDescription(
                        "關閉軟體後在背景保存閱讀進度到雲端");
                channel.setShowBadge(false);
                manager.createNotificationChannel(channel);
            }
            Intent open = new Intent(this, MainActivity.class);
            int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23)
                pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent contentIntent = PendingIntent.getActivity(
                    this, 0, open, pendingFlags);
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CHANNEL_ID)
                    : new Notification.Builder(this);
            Notification notification = builder
                    .setSmallIcon(android.R.drawable.stat_sys_upload)
                    .setContentTitle("哈寶寶閱讀器")
                    .setContentText("正在背景保存閱讀進度到雲端…")
                    .setContentIntent(contentIntent)
                    .setOngoing(true)
                    .setShowWhen(false)
                    .build();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
