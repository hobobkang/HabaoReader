package com.kang.watermelonreader;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Crash recording + safe startup (Kang: the new version
 * sometimes crashes, and after a crash the app could only be
 * opened again by clearing its data — a startup crash loop).
 *
 * A global uncaught-exception handler writes the last crash
 * (time, version, thread, stack) to an internal file before
 * chaining to the previous handler, so the process still dies
 * as usual but the next launch can show what happened (and
 * the user can copy it from 詳細診斷).
 *
 * Startup marker: beginStartup() records "not clean" with a
 * synchronous commit; markStable() flips it back once the
 * first library + initial sync/scan have completed, and a
 * deliberate exit also marks it clean. If a launch finds the
 * marker still unclean, the previous run died during startup
 * (or was killed before stabilising) and MainActivity enters
 * safe mode: no auto scan/sync/cover loading, with a prompt
 * offering one-tap cache/corrupt-state cleanup that keeps
 * library paths, progress and settings.
 */
public final class CrashLog {
    private CrashLog() {}

    private static final String PREFS = "startup";
    private static final String KEY_CLEAN = "startupClean";
    private static final String KEY_CRASH_ACK = "crashAckAt";
    private static final String FILE_NAME = "crash-log.txt";
    private static boolean installed = false;

    public static synchronized void install(final Context ctx) {
        if (installed) return;
        installed = true;
        final Context app = ctx.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                write(app, format(new Date(), versionName(app),
                        thread.getName(), error));
            } catch (Throwable ignored) {
                // Recording must never mask the original crash.
            }
            if (previous != null)
                previous.uncaughtException(thread, error);
            else {
                android.os.Process.killProcess(
                        android.os.Process.myPid());
                System.exit(10);
            }
        });
    }

    private static String versionName(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(
                    ctx.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    /** Plain-text crash record; pure, JVM-testable. */
    static String format(Date when, String version, String thread,
                         Throwable error) {
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        pw.println("哈寶寶閱讀器異常結束記錄");
        pw.println("時間：" + new SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", Locale.TAIWAN).format(when));
        pw.println("版本：v" + version);
        pw.println("執行緒：" + thread);
        pw.println();
        error.printStackTrace(pw);
        pw.flush();
        return sw.toString();
    }

    private static File file(Context ctx) {
        return new File(ctx.getFilesDir(), FILE_NAME);
    }

    private static void write(Context ctx, String text)
            throws Exception {
        try (FileOutputStream os = new FileOutputStream(file(ctx))) {
            os.write(text.getBytes(StandardCharsets.UTF_8));
            os.getFD().sync();
        }
    }

    /** Last crash record, or "" when none. */
    public static String read(Context ctx) {
        File f = file(ctx);
        if (!f.isFile()) return "";
        try (FileInputStream is = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 64 * 1024)];
            int n = is.read(buf);
            return n <= 0 ? "" : new String(buf, 0, n,
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    public static long lastCrashAt(Context ctx) {
        File f = file(ctx);
        return f.isFile() ? f.lastModified() : 0L;
    }

    /** True when a crash was recorded since the user last
     *  acknowledged one (prompt on next launch). */
    public static boolean hasUnacknowledgedCrash(Context ctx) {
        long at = lastCrashAt(ctx);
        if (at <= 0) return false;
        long ack = prefs(ctx).getLong(KEY_CRASH_ACK, 0L);
        return at > ack;
    }

    public static void acknowledgeCrash(Context ctx) {
        prefs(ctx).edit()
                .putLong(KEY_CRASH_ACK, System.currentTimeMillis())
                .apply();
    }

    public static void clear(Context ctx) {
        try { file(ctx).delete(); } catch (Exception ignored) {}
        acknowledgeCrash(ctx);
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * Start-of-launch marker. Returns true when the previous
     * launch never reached a stable point (crash loop / killed
     * during startup) and this launch should use safe mode.
     * The marker is committed synchronously: an async apply()
     * might not reach disk before a startup crash.
     */
    public static boolean beginStartup(Context ctx) {
        SharedPreferences p = prefs(ctx);
        boolean previousClean = true;
        try {
            previousClean = p.getBoolean(KEY_CLEAN, true);
        } catch (ClassCastException e) {
            previousClean = false; // corrupt marker: safe mode
        }
        p.edit().putBoolean(KEY_CLEAN, false).commit();
        return !previousClean;
    }

    /** Startup finished (library shown, initial sync/scan
     *  done) or the user exited deliberately: next launch is
     *  a normal one. */
    public static void markStable(Context ctx) {
        prefs(ctx).edit().putBoolean(KEY_CLEAN, true).commit();
    }
}
