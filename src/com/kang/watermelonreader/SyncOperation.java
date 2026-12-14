package com.kang.watermelonreader;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Cancellation / inactivity-timeout state for one sync operation.
 *
 * Pure Java (no Android types) so the timeout decisions can be
 * unit-tested on a desktop JVM. SyncManager registers the Android
 * resources that can actually be cancelled from another thread
 * (ContentResolver CancellationSignals, cursors and streams) as
 * AutoCloseables / Runnables here.
 *
 * The timeout is an INACTIVITY timeout, not a total-duration cap:
 * a large book that keeps transferring heartbeats on every chunk
 * and may legitimately take minutes. Only a step that produces no
 * progress at all for STEP_TIMEOUT_MS is declared stuck. That is
 * the Kang screenshot case: 「同步仍在進行（雲端回應較慢，已等待
 * 245 秒）」 with no way out.
 */
final class SyncOperation {
    private SyncOperation() {}

    /** No progress at all for this long = the current step is stuck. */
    static final long STEP_TIMEOUT_MS = 60_000L;
    /** After cancel/timeout, how long the caller still waits for the
     *  worker to unwind before returning anyway. Some SAF provider
     *  calls ignore interruption; the UI must not wait on them. */
    static final long CANCEL_GRACE_MS = 5_000L;

    /**
     * One-at-a-time gate whose ownership can move from the calling
     * thread to the sync worker thread.
     *
     * A ReentrantLock cannot do this: only the thread that locked
     * it may unlock it, so caller-acquires / worker-unlocks throws
     * IllegalMonitorStateException when the worker finishes (the
     * v1.29 crash at SyncManager's worker finally block). A
     * semaphore permit has no thread owner, but a bare semaphore
     * could be over-released and silently admit two syncs, so the
     * permit token below releases exactly once no matter which
     * thread closes it or how many times close() is called.
     *
     * The permit stays held while an abandoned worker is still
     * blocked inside a provider call; it is released only when
     * that worker actually unwinds, preserving serialisation.
     */
    static final class OperationGate {
        private final Semaphore semaphore = new Semaphore(1, true);

        /** Non-blocking acquire; null when another operation holds it. */
        Permit tryAcquire() {
            return semaphore.tryAcquire() ? new Permit(this) : null;
        }

        /** Timed acquire; null on timeout. */
        Permit tryAcquire(long timeout, TimeUnit unit)
                throws InterruptedException {
            return semaphore.tryAcquire(timeout, unit)
                    ? new Permit(this) : null;
        }

        boolean isHeld() {
            return semaphore.availablePermits() == 0;
        }

        private void release() {
            semaphore.release();
        }

        /** Transferable, exactly-once ownership token. */
        static final class Permit implements AutoCloseable {
            private final OperationGate gate;
            private final AtomicBoolean released =
                    new AtomicBoolean(false);

            private Permit(OperationGate gate) {
                this.gate = gate;
            }

            boolean isReleased() { return released.get(); }

            @Override
            public void close() {
                if (released.compareAndSet(false, true))
                    gate.release();
            }
        }
    }

    /** Thrown at checkpoints once cancellation/timeout is requested. */
    static final class CancelledException extends IOException {
        final boolean timedOut;
        final String step;

        CancelledException(boolean timedOut, String step) {
            super(timedOut
                    ? "同步逾時：卡在「" + step + "」"
                    : "同步已取消（停在「" + step + "」）");
            this.timedOut = timedOut;
            this.step = step;
        }
    }

    /** Immutable snapshot for UI / busy reporting. */
    static final class Info {
        final String kind;
        final String step;
        final int percent;
        final long startedAt;
        final long lastActivityAt;
        final boolean cancelRequested;
        final boolean timedOut;
        final boolean finished;
        final boolean workerAlive;
        final long cancelRequestedAt;

        Info(String kind, String step, int percent, long startedAt,
             long lastActivityAt, boolean cancelRequested,
             boolean timedOut, boolean finished, boolean workerAlive,
             long cancelRequestedAt) {
            this.kind = kind;
            this.step = step;
            this.percent = percent;
            this.startedAt = startedAt;
            this.lastActivityAt = lastActivityAt;
            this.cancelRequested = cancelRequested;
            this.timedOut = timedOut;
            this.finished = finished;
            this.workerAlive = workerAlive;
            this.cancelRequestedAt = cancelRequestedAt;
        }

        long elapsedSeconds(long now) {
            return Math.max(0L, (now - startedAt) / 1000L);
        }

        long silentSeconds(long now) {
            return Math.max(0L, (now - lastActivityAt) / 1000L);
        }
    }

    /**
     * One operation's control handle. The UI holds the handle for
     * the operation it started and cancels exactly that operation;
     * SyncManager's worker checkpoints against it.
     */
    static final class Control {
        final String kind;
        final long startedAt = System.currentTimeMillis();
        private final AtomicLong lastActivityAt =
                new AtomicLong(startedAt);
        private final AtomicReference<String> step =
                new AtomicReference<>("準備同步…");
        private volatile int percent = 0;
        private final AtomicBoolean cancelRequested =
                new AtomicBoolean(false);
        private final AtomicBoolean timedOut =
                new AtomicBoolean(false);
        private final AtomicBoolean finished =
                new AtomicBoolean(false);
        /** True once the caller stopped waiting (cancel/timeout
         *  grace expired) while the worker may still be blocked
         *  inside a provider call. The worker must then stop at
         *  its next checkpoint and must not overwrite the
         *  timeout/cancel status the caller already reported. */
        private final AtomicBoolean abandoned =
                new AtomicBoolean(false);
        private final AtomicLong cancelRequestedAt =
                new AtomicLong(0L);
        private volatile Thread worker;
        private volatile Thread watchdog;
        private final Set<AutoCloseable> closeables =
                Collections.newSetFromMap(new ConcurrentHashMap<>());
        private final Set<Runnable> cancelActions =
                Collections.newSetFromMap(new ConcurrentHashMap<>());

        Control(String kind) {
            this.kind = kind == null || kind.isEmpty() ? "同步" : kind;
        }

        String step() { return step.get(); }
        int percent() { return percent; }
        long lastActivityAt() { return lastActivityAt.get(); }
        boolean isCancelRequested() { return cancelRequested.get(); }
        boolean isTimedOut() { return timedOut.get(); }
        boolean isFinished() { return finished.get(); }
        boolean isAbandoned() { return abandoned.get(); }
        long cancelRequestedAt() { return cancelRequestedAt.get(); }

        boolean workerAlive() {
            Thread t = worker;
            return t != null && t.isAlive();
        }

        Info info() {
            return new Info(kind, step.get(), percent, startedAt,
                    lastActivityAt.get(), cancelRequested.get(),
                    timedOut.get(), finished.get(), workerAlive(),
                    cancelRequestedAt.get());
        }

        /** Record a new step (also counts as activity). */
        void beginStep(String label) {
            if (label != null && !label.isEmpty()) step.set(label);
            heartbeat();
        }

        /** Rename the step without counting as activity (waiting
         *  for another operation: only that operation's progress
         *  may push this one's deadline out). */
        void setStep(String label) {
            if (label != null && !label.isEmpty()) step.set(label);
        }

        void beginStep(int percent, String label) {
            this.percent = Math.max(0, Math.min(100, percent));
            beginStep(label);
        }

        /** Progress within the current step (transfer chunk, scan
         *  file, cursor row batch): pushes the inactivity
         *  deadline out without changing the step label. */
        void heartbeat() {
            lastActivityAt.set(System.currentTimeMillis());
        }

        void attachWorker(Thread t) { worker = t; }

        /** Register a resource to close on cancel/timeout. If
         *  cancellation already happened, close it immediately. */
        <T extends AutoCloseable> T register(T closeable) {
            if (closeable == null) return null;
            closeables.add(closeable);
            if (cancelRequested.get()) closeQuietly(closeable);
            return closeable;
        }

        void unregister(AutoCloseable closeable) {
            if (closeable != null) closeables.remove(closeable);
        }

        /** Register a cancel action (e.g. CancellationSignal.cancel).
         *  Runs immediately if cancellation already happened. */
        Runnable registerCancelAction(Runnable action) {
            if (action == null) return null;
            cancelActions.add(action);
            if (cancelRequested.get()) runQuietly(action);
            return action;
        }

        void unregisterCancelAction(Runnable action) {
            if (action != null) cancelActions.remove(action);
        }

        /**
         * Request cancellation. Idempotent; the first request wins
         * (a user cancel stays a user cancel even if the watchdog
         * fires afterwards, and vice versa). Closes registered
         * resources and interrupts the worker; provider calls that
         * ignore both are abandoned by the caller after the grace
         * period instead of blocking the UI forever.
         */
        boolean cancel(boolean timeout) {
            if (finished.get()) return false;
            if (!cancelRequested.compareAndSet(false, true)) {
                // Already cancelling: a timeout flag arriving after
                // a user cancel must not rewrite the reason.
                return false;
            }
            timedOut.set(timeout);
            cancelRequestedAt.set(System.currentTimeMillis());
            List<Runnable> actions = new ArrayList<>(cancelActions);
            for (Runnable action : actions) runQuietly(action);
            List<AutoCloseable> resources =
                    new ArrayList<>(closeables);
            for (AutoCloseable resource : resources)
                closeQuietly(resource);
            Thread t = worker;
            if (t != null) {
                try { t.interrupt(); } catch (Exception ignored) {}
            }
            return true;
        }

        /** Checkpoint: throw once cancellation/timeout is requested. */
        void checkpoint() throws CancelledException {
            if (cancelRequested.get())
                throw new CancelledException(timedOut.get(), step.get());
        }

        boolean timeoutDue(long now) {
            return !finished.get() && !cancelRequested.get()
                    && now - lastActivityAt.get() >= STEP_TIMEOUT_MS;
        }

        /** Caller may stop waiting: cancellation was requested, the
         *  grace period expired, and the worker is still blocked. */
        boolean abandonDue(long now) {
            long at = cancelRequestedAt.get();
            return cancelRequested.get() && at > 0
                    && now - at >= CANCEL_GRACE_MS
                    && workerAlive();
        }

        void markAbandoned() { abandoned.set(true); }

        void markFinished() {
            finished.set(true);
            Thread w = watchdog;
            if (w != null && w != Thread.currentThread()) {
                try { w.interrupt(); } catch (Exception ignored) {}
            }
        }

        /**
         * Watchdog for operations whose executing thread cannot
         * also be the waiter (standalone scan / relocate /
         * duplicate check run on their caller's thread). Sync
         * operations additionally have a waiting caller applying
         * the same deadline; both paths funnel into cancel(true).
         */
        void startWatchdog() {
            if (watchdog != null) return;
            Thread t = new Thread(() -> {
                while (!finished.get()) {
                    try {
                        Thread.sleep(1000L);
                    } catch (InterruptedException e) {
                        if (finished.get()) return;
                    }
                    if (timeoutDue(System.currentTimeMillis()))
                        cancel(true);
                }
            }, "habao-sync-watchdog");
            t.setDaemon(true);
            watchdog = t;
            t.start();
        }

        private static void closeQuietly(AutoCloseable c) {
            try { c.close(); } catch (Exception ignored) {}
        }

        private static void runQuietly(Runnable r) {
            try { r.run(); } catch (Exception ignored) {}
        }
    }

    /** Plain-language terminal status for a cancelled/timed-out
     *  operation. Always names the stuck step and the retry path;
     *  never claims the cloud side definitely stopped when the
     *  worker had to be abandoned inside a provider call. */
    static String cancelledStatus(Control control, boolean abandoned) {
        Info info = control.info();
        StringBuilder sb = new StringBuilder();
        if (info.timedOut) {
            sb.append("同步失敗：逾時，卡在「").append(info.step)
              .append("」，已等待 ")
              .append(info.silentSeconds(System.currentTimeMillis()))
              .append(" 秒沒有進展，已停止等待");
        } else {
            sb.append("同步已取消：停在「").append(info.step).append("」");
        }
        sb.append("。本機進度已保存，未完成的同步下次按「立即同步」")
          .append("會再試");
        if (abandoned)
            sb.append("；雲端 App 仍未回應上一個操作，若重試仍卡住，")
              .append("請關閉重開軟體後再同步");
        return sb.toString();
    }

    /** Status when a new sync cannot start because a previous
     *  operation is still running (possibly abandoned inside a
     *  provider call that ignores cancellation). */
    static String busyStatus(Info active, long now) {
        if (active == null)
            return "同步失敗：上一個同步尚未結束，本次未開始，請稍後再試";
        StringBuilder sb = new StringBuilder();
        sb.append("同步失敗：上一個").append(active.kind)
          .append("尚未結束，卡在「").append(active.step)
          .append("」（已等待 ").append(active.elapsedSeconds(now))
          .append(" 秒），本次未開始。請稍後再按「立即同步」重試");
        if (active.cancelRequested)
            sb.append("；若一直如此，請關閉重開軟體後再同步");
        return sb.toString();
    }
}
