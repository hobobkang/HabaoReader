package com.kang.watermelonreader;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class SyncOperationTest {
    static int checks = 0;
    static void check(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        // Inactivity timeout: due only after 60s with no progress;
        // a heartbeat (transfer chunk / scan file) pushes it out.
        SyncOperation.Control c = new SyncOperation.Control("同步");
        c.beginStep("列舉雲端同步資料夾…");
        long now = System.currentTimeMillis();
        check(!c.timeoutDue(now + 59_000L), "not due at 59s silent");
        check(c.timeoutDue(now + 61_000L), "due at 61s silent");
        c.heartbeat();
        long afterBeat = System.currentTimeMillis();
        check(!c.timeoutDue(afterBeat + 59_000L),
                "heartbeat pushes deadline out");
        check(c.timeoutDue(afterBeat + 61_000L),
                "due again after heartbeat + 61s");

        // User cancel: closes registered resources, runs cancel
        // actions, interrupts the worker, checkpoint throws with
        // the exact step. First reason wins over a later timeout.
        SyncOperation.Control c2 = new SyncOperation.Control("同步");
        c2.beginStep("讀取雲端進度檔「habao-progress-x.json」…");
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicBoolean actionRan = new AtomicBoolean(false);
        c2.register(() -> closed.set(true));
        c2.registerCancelAction(() -> actionRan.set(true));
        AtomicBoolean interrupted = new AtomicBoolean(false);
        Thread worker = new Thread(() -> {
            try {
                Thread.sleep(30_000L);
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
        });
        worker.setDaemon(true);
        c2.attachWorker(worker);
        worker.start();
        check(c2.cancel(false), "first cancel wins");
        check(!c2.cancel(true), "second cancel is a no-op");
        check(!c2.isTimedOut(), "user cancel stays user cancel");
        check(closed.get(), "registered resource closed on cancel");
        check(actionRan.get(), "cancel action ran");
        worker.join(3000L);
        check(interrupted.get(), "worker interrupted");
        try {
            c2.checkpoint();
            check(false, "checkpoint must throw after cancel");
        } catch (SyncOperation.CancelledException e) {
            check(!e.timedOut, "checkpoint timedOut=false");
            check(e.step.contains("讀取雲端進度檔"),
                    "checkpoint names step: " + e.step);
        }
        // Registering after cancel closes immediately.
        AtomicBoolean lateClosed = new AtomicBoolean(false);
        c2.register(() -> lateClosed.set(true));
        check(lateClosed.get(), "late register closes immediately");
        String cancelled = SyncOperation.cancelledStatus(c2, false);
        check(cancelled.startsWith("同步已取消"), "cancel status: " + cancelled);
        check(cancelled.contains("讀取雲端進度檔")
                && cancelled.contains("立即同步"),
                "cancel status names step + retry");

        // Timeout: first reason wins the other way; status names
        // the stuck step, silent seconds and retry path; abandoned
        // wording does not claim the cloud side stopped.
        SyncOperation.Control c3 = new SyncOperation.Control("同步");
        c3.beginStep("列舉雲端 books/ 資料夾…");
        check(c3.cancel(true), "timeout cancel");
        check(!c3.cancel(false), "later user cancel no-op");
        check(c3.isTimedOut(), "timeout flag kept");
        try {
            c3.checkpoint();
            check(false, "checkpoint must throw after timeout");
        } catch (SyncOperation.CancelledException e) {
            check(e.timedOut, "checkpoint timedOut=true");
            check(e.step.contains("books/"), "timeout step named");
        }
        String timedOut = SyncOperation.cancelledStatus(c3, true);
        check(timedOut.contains("逾時") && timedOut.contains("books/")
                && timedOut.contains("立即同步")
                && timedOut.contains("關閉重開"),
                "timeout status: " + timedOut);

        // Abandon due only after the grace period with the worker
        // still alive; once the worker ends it is no longer due.
        SyncOperation.Control c4 = new SyncOperation.Control("同步");
        c4.beginStep("上傳書籍 1/2《範例》…");
        Thread stuck = new Thread(() -> {
            long end = System.currentTimeMillis() + 30_000L;
            while (System.currentTimeMillis() < end) {
                try {
                    Thread.sleep(100L);
                } catch (InterruptedException ignored) {
                    // Provider call ignoring interruption.
                }
            }
        });
        stuck.setDaemon(true);
        c4.attachWorker(stuck);
        stuck.start();
        c4.cancel(true);
        long at = c4.cancelRequestedAt();
        check(at > 0, "cancel time recorded");
        check(!c4.abandonDue(at + SyncOperation.CANCEL_GRACE_MS - 1),
                "not abandon-due before grace");
        check(c4.abandonDue(at + SyncOperation.CANCEL_GRACE_MS),
                "abandon-due at grace with worker alive");
        c4.markFinished();
        check(!c4.timeoutDue(System.currentTimeMillis() + 120_000L),
                "finished operation never times out");

        // Busy status names the previous operation's stuck step.
        String busy = SyncOperation.busyStatus(c4.info(),
                System.currentTimeMillis());
        check(busy.contains("上一個同步尚未結束")
                && busy.contains("上傳書籍")
                && busy.contains("立即同步"),
                "busy status: " + busy);
        check(SyncOperation.busyStatus(null,
                System.currentTimeMillis()).contains("尚未結束"),
                "busy status without info");


        // ---- OperationGate ownership (v1.29 crash regression) ----
        // Caller acquires, worker releases: with a ReentrantLock
        // this threw IllegalMonitorStateException at worker exit
        // (SyncManager.java:1177). The permit must transfer.
        SyncOperation.OperationGate gate =
                new SyncOperation.OperationGate();
        SyncOperation.OperationGate.Permit p1 = gate.tryAcquire();
        check(p1 != null && gate.isHeld(), "gate acquired by caller");
        check(gate.tryAcquire() == null,
                "second acquire busy while held");
        check(gate.tryAcquire(50L, TimeUnit.MILLISECONDS) == null,
                "timed acquire busy while held");
        Thread releaser = new Thread(() -> p1.close());
        releaser.start();
        releaser.join(3000L);
        check(p1.isReleased() && !gate.isHeld(),
                "worker thread released caller-acquired permit");
        // Double close must not mint an extra permit.
        p1.close();
        SyncOperation.OperationGate.Permit p2 = gate.tryAcquire();
        check(p2 != null, "reacquire after release");
        check(gate.tryAcquire() == null,
                "double close did not create a second permit");
        p2.close();

        // Timeout path: worker blocked, caller cancels as timeout,
        // worker checkpoint throws and its finally releases the
        // permit, so the next sync can acquire immediately.
        SyncOperation.OperationGate gate2 =
                new SyncOperation.OperationGate();
        SyncOperation.Control c5 = new SyncOperation.Control("同步");
        c5.beginStep("列舉雲端同步資料夾…");
        SyncOperation.OperationGate.Permit p3 = gate2.tryAcquire();
        check(p3 != null, "timeout-path permit acquired");
        CountDownLatch workerStarted = new CountDownLatch(1);
        AtomicReference<Throwable> workerError = new AtomicReference<>();
        Thread timeoutWorker = new Thread(() -> {
            try {
                workerStarted.countDown();
                // Blocked provider call; interrupt wakes it, then
                // the checkpoint observes the timeout.
                Thread.sleep(30_000L);
                c5.checkpoint();
            } catch (Throwable t) {
                try {
                    c5.checkpoint();
                } catch (Throwable checkpointError) {
                    workerError.set(checkpointError);
                }
            } finally {
                p3.close();
                c5.markFinished();
            }
        });
        timeoutWorker.setDaemon(true);
        c5.attachWorker(timeoutWorker);
        timeoutWorker.start();
        check(workerStarted.await(3L, TimeUnit.SECONDS),
                "timeout worker started");
        check(gate2.tryAcquire() == null,
                "gate held while timeout worker runs");
        check(c5.cancel(true), "timeout cancel requested");
        timeoutWorker.join(3000L);
        check(!timeoutWorker.isAlive(), "timeout worker unwound");
        check(workerError.get() instanceof
                        SyncOperation.CancelledException
                && ((SyncOperation.CancelledException)
                        workerError.get()).timedOut,
                "timeout worker saw timed-out checkpoint");
        SyncOperation.OperationGate.Permit p4 = gate2.tryAcquire();
        check(p4 != null, "next sync acquires after timeout release");
        p4.close();

        // Abandoned path: worker ignores interrupt (provider call
        // never answers). Caller gives up after grace, but the
        // permit must stay held until the worker truly unwinds,
        // otherwise two syncs could interleave cloud writes.
        SyncOperation.OperationGate gate3 =
                new SyncOperation.OperationGate();
        SyncOperation.Control c6 = new SyncOperation.Control("同步");
        c6.beginStep("讀取雲端進度檔…");
        SyncOperation.OperationGate.Permit p5 = gate3.tryAcquire();
        CountDownLatch providerGate = new CountDownLatch(1);
        CountDownLatch stuckStarted = new CountDownLatch(1);
        Thread stuckWorker = new Thread(() -> {
            try {
                stuckStarted.countDown();
                boolean released = false;
                while (!released) {
                    try {
                        providerGate.await();
                        released = true;
                    } catch (InterruptedException ignored) {
                        // Provider ignoring cancellation.
                    }
                }
                c6.checkpoint();
            } catch (Throwable ignored) {
                // CancelledException after finally releasing.
            } finally {
                p5.close();
                c6.markFinished();
            }
        });
        stuckWorker.setDaemon(true);
        c6.attachWorker(stuckWorker);
        stuckWorker.start();
        check(stuckStarted.await(3L, TimeUnit.SECONDS),
                "stuck worker started");
        check(c6.cancel(false), "user cancel requested");
        long cancelAt = c6.cancelRequestedAt();
        check(c6.abandonDue(cancelAt + SyncOperation.CANCEL_GRACE_MS),
                "caller may abandon stuck worker after grace");
        check(gate3.isHeld() && gate3.tryAcquire() == null,
                "permit still held by abandoned worker");
        providerGate.countDown();
        stuckWorker.join(3000L);
        check(!stuckWorker.isAlive(), "abandoned worker unwound");
        SyncOperation.OperationGate.Permit p6 = gate3.tryAcquire();
        check(p6 != null, "gate free after abandoned worker unwinds");
        p6.close();

        System.out.println("SyncOperationTest OK (" + checks + " checks)");
    }
}
