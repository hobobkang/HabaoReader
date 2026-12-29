package com.kang.watermelonreader;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.provider.DocumentsContract;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Cross-device sync of book files + reading progress via a user-chosen
 * SAF cloud folder (OpenDocumentTree). Google Drive / Dropbox / OneDrive
 * Android apps expose folders through SAF, so picking a folder inside one
 * of them syncs through that cloud service without any account/OAuth
 * integration in this app.
 *
 * Cloud layout (v1.6, per-device progress files since v1.13):
 *   <sync folder>/habao-progress-<deviceId8>.json   own progress
 *   <sync folder>/watermelon-progress-<deviceId8>.json  pre-rename,
 *                                                       read-only
 *   <sync folder>/watermelon-reader-progress.json   legacy, read-only
 * Each device writes only its own progress file and merges all of
 * them; same-file overwrites through Drive SAF served stale copies
 * in the field (v1.12), distinct names avoid that.
 *   <sync folder>/books/<title>__<hash12>.<ext>     book files
 * The write name was renamed watermelon-progress-* -> habao-progress-*
 * at Kang's request; compatibility is kept by reading/merging every
 * old-name file (never overwriting or deleting them), so no progress
 * is lost in the migration.
 * If the provider cannot create the books/ subfolder, book files go to
 * the sync folder root with a "books__" name prefix instead.
 *
 * Book identity is the SHA-256 of the file content (SyncCore); pre-v1.6
 * title+size ids are migrated via legacyId matching so existing progress
 * is preserved. Decision logic lives in pure-Java SyncCore (JVM-tested);
 * this class is the SAF/file shell executing the plan.
 *
 * Local directories (v1.8, split from the single v1.6 local book
 * directory at Kang's request so sync can never overwrite or pollute
 * the user's own collection):
 *   - Original library directory: the user's own books. READ-ONLY for
 *     this app — scanned for supported formats and read for upload,
 *     never written to (no downloads, progress, cache or marker files,
 *     no renames, no deletes).
 *   - Local sync directory: where cross-device downloads land.
 *     Default is the app's internal filesDir/books/.
 * The two must be different folders (neither may contain the other);
 * LocalDirs holds the pure decision logic. The cloud folder remains
 * the cross-device exchange point.
 */
public class SyncManager {
    public static final String FILE_NAME = SyncCore.LEGACY_PROGRESS_FILE;
    public static final String BOOKS_DIR = "books";
    private static final String FALLBACK_PREFIX = "books__";

    /** Process-wide: MainActivity, the close-sync foreground
     *  service and the retry job each own a SyncManager, but
     *  their cloud writes must never interleave (a stale
     *  progress-only snapshot must not land after a newer
     *  full-sync write). An OperationGate (not synchronized) so a
     *  new sync can see WHO holds it, how long that operation has
     *  been silent, and return a busy/timeout result instead of
     *  queueing behind a hung provider call forever (Kang:
     *  同步等待 245 秒雲端無回應). The calling thread acquires the
     *  permit and transfers it to the worker, which releases it
     *  when it unwinds; a ReentrantLock cannot be unlocked by a
     *  non-owner thread and crashed v1.29 with
     *  IllegalMonitorStateException at worker exit. */
    private static final SyncOperation.OperationGate
            SYNC_OPERATION_GATE = new SyncOperation.OperationGate();
    /** Serialises original-library scans / relocation / duplicate
     *  checks against the scan inside a full sync. */
    private static final ReentrantLock SCAN_LOCK =
            new ReentrantLock();
    private static final AtomicReference<SyncOperation.Control>
            ACTIVE_SYNC = new AtomicReference<>();
    private static final AtomicReference<SyncOperation.Control>
            ACTIVE_SCAN = new AtomicReference<>();
    private static final ThreadLocal<SyncOperation.Control>
            CURRENT_OPERATION = new ThreadLocal<>();
    private static final ThreadLocal<ProgressListener>
            CURRENT_PROGRESS = new ThreadLocal<>();
    private static volatile String lastScanFailure = "";
    private static final Object PENDING_CLEANUP_LOCK = new Object();

    private final Context ctx;
    private final BookStore store;
    private final SharedPreferences prefs;

    /**
     * Handle for one sync operation, held by whoever started it
     * (MainActivity / close-sync service / retry job) so exactly
     * that operation can be cancelled and its current step shown.
     */
    public static final class SyncHandle {
        private final SyncOperation.Control control;

        private SyncHandle(String kind) {
            control = new SyncOperation.Control(kind);
        }

        /** User pressed 取消同步. */
        public void cancel() { control.cancel(false); }

        public boolean isCancelRequested() {
            return control.isCancelRequested();
        }

        public boolean isTimedOut() { return control.isTimedOut(); }

        public SyncOperation.Info info() { return control.info(); }
    }

    public SyncHandle newSyncHandle(String kind) {
        return new SyncHandle(kind);
    }

    /** Snapshot of the sync operation currently holding the cloud
     *  lock, or null. Lets the UI name the stuck step instead of
     *  only counting elapsed seconds. */
    public SyncOperation.Info currentSyncInfo() {
        SyncOperation.Control c = ACTIVE_SYNC.get();
        return c == null ? null : c.info();
    }

    public SyncOperation.Info currentScanInfo() {
        SyncOperation.Control c = ACTIVE_SCAN.get();
        return c == null ? null : c.info();
    }

    /** Why the last standalone scan failed (timeout/cancel/busy),
     *  plain language; empty when it did not fail that way. */
    public String getLastScanFailure() { return lastScanFailure; }

    public SyncManager(Context ctx, BookStore store) {
        this.ctx = ctx.getApplicationContext();
        this.store = store;
        this.prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
        seedComicNoSyncDefault();
        migrateLocalDirs();
    }

    /**
     * v1.8 migration: the pre-v1.8 single local book directory becomes
     * the read-only original library; the local sync directory starts
     * at the internal-storage default. Runs once (flag in prefs), so
     * clearing the original directory later never resurrects the old
     * value. Already-downloaded books stay where they are.
     */
    private void migrateLocalDirs() {
        LocalDirs.Settings s = LocalDirs.resolve(
                safePrefString("localBookDirUri"),
                safePrefString("originalLibraryDirUri"),
                safePrefString("localSyncDirUri"),
                safePrefBool("localDirsMigratedV18"));
        // Multi-path original library: the existing single directory
        // seeds the path list once; afterwards the list (folders and
        // individual files, accumulated) is authoritative.
        List<String> paths = LocalDirs.resolveOriginalPaths(
                safePrefString("originalLibraryPaths"),
                s.originalDirUri,
                safePrefBool("originalPathsMigrated"));
        prefs.edit()
                .putString("originalLibraryDirUri", firstTreePath(paths))
                .putString("originalLibraryPaths",
                        LocalDirs.encodeOriginalPaths(paths))
                .putBoolean("originalPathsMigrated", true)
                .putString("localSyncDirUri", s.localSyncDirUri)
                .putBoolean("localDirsMigratedV18", true)
                .apply();
    }

    /** First folder (tree) path, kept in the legacy single-directory
     *  pref so older versions still see a usable original library. */
    private static String firstTreePath(List<String> paths) {
        for (String v : paths) {
            try {
                if (DocumentsContract.isTreeUri(Uri.parse(v))) return v;
            } catch (Exception ignored) {}
        }
        return "";
    }

    /** Corrupt-state-safe string pref (type mismatch -> ""). */
    private String safePrefString(String key) {
        try {
            String v = prefs.getString(key, "");
            return v == null ? "" : v;
        } catch (ClassCastException e) {
            return "";
        }
    }

    private boolean safePrefBool(String key) {
        try { return prefs.getBoolean(key, false); }
        catch (ClassCastException e) { return false; }
    }

    /** Safe-mode cleanup: drop the scan hash cache (rebuilt on
     *  the next scan). Paths/progress/settings are untouched. */
    public void clearScanCache() {
        prefs.edit().remove("localScanCache").apply();
    }

    // ---------- cloud folder setting ----------
    public Uri getFolderUri() {
        String s = safePrefString("syncFolderUri");
        return s.isEmpty() ? null : Uri.parse(s);
    }

    public void setFolderUri(Uri uri) {
        // New folder = new baseline: close-sync must write
        // once there even if progress itself is unchanged.
        prefs.edit().putString("syncFolderUri", uri == null ? "" : uri.toString())
                .remove("lastWrittenProgressFingerprint")
                .remove("lastWrittenProgressFolder")
                .remove("ownProgressDocId")
                .remove("ownProgressFolder")
                .remove("ownProgressFileName")
                .remove("pendingCloseSyncAt").commit();
    }

    public String getLastStatus() {
        String s = safePrefString("lastSyncStatus");
        return s.isEmpty() ? "尚未同步" : s;
    }

    public long getLastSyncTime() {
        try { return prefs.getLong("lastSyncTime", 0); }
        catch (ClassCastException e) { return 0; }
    }

    /** Stable per-install device id (persisted); names this
     *  device's own progress file in the cloud folder. */
    public String getDeviceId() {
        String id = safePrefString("syncDeviceId");
        if (id.isEmpty()) {
            id = UUID.randomUUID().toString().replace("-", "");
            prefs.edit().putString("syncDeviceId", id).apply();
        }
        return id;
    }

    public String ownProgressFileName() {
        return SyncCore.deviceProgressFileName(getDeviceId());
    }

    /** 漫畫完全不同步 (Kang): when on, comic-shelf books take
     *  no part in sync — not written to the cloud progress
     *  file, never uploaded or downloaded, and comic deletion
     *  tombstones/bookmarks do not propagate. Exception
     *  (Kang): reading-stats seconds still sync across
     *  devices, so total reading time stays complete. Comics already
     *  in the cloud are left untouched (never auto-deleted).
     *  Default ON for fresh installs (existing installs and
     *  stored choices are preserved). Per-device
     *  setting; local comic records/progress are kept, so
     *  turning it back off resumes normal comic sync. */
    public boolean isComicNoSync() {
        try {
            if (prefs.contains("comicNoSync"))
                return prefs.getBoolean("comicNoSync", false);
        } catch (ClassCastException ignored) {}
        return true; // fresh-install default; see seed below
    }

    /** Seed 漫畫完全不同步 once, before migrateLocalDirs writes
     *  any settings: a brand-new install (no settings, no book
     *  data) defaults ON; an existing install that never set
     *  it keeps the old OFF default; a stored choice is never
     *  overwritten. */
    private void seedComicNoSyncDefault() {
        try {
            if (prefs.contains("comicNoSync")) return;
            boolean existing = !prefs.getAll().isEmpty()
                    || !ctx.getSharedPreferences("books",
                            Context.MODE_PRIVATE)
                            .getAll().isEmpty();
            prefs.edit().putBoolean("comicNoSync",
                    SyncCore.resolveComicNoSync(null, existing))
                    .apply();
        } catch (Exception ignored) {}
    }

    public void setComicNoSync(boolean on) {
        prefs.edit().putBoolean("comicNoSync", on).apply();
    }

    /** 串流模式 (background vc65): per-device, default OFF.
     *  When on, full sync merges/writes progress, bookmarks,
     *  highlights and stats and still uploads local-only books,
     *  but downloads no cloud book files — the shelf shows
     *  cloud books and tapping one fetches just that book into
     *  the cache dir for reading (fetchStreamingBook), deleted
     *  when the book is closed. Books already downloaded stay
     *  local and open locally; turning the switch off resumes
     *  normal downloading on the next sync. Orthogonal to
     *  漫畫完全不同步, which still wins for comic-shelf books. */
    public boolean isStreamingMode() {
        try {
            return prefs.getBoolean("streamingMode", false);
        } catch (ClassCastException e) {
            return false;
        }
    }

    public void setStreamingMode(boolean on) {
        prefs.edit().putBoolean("streamingMode", on).apply();
    }

    /** The streaming cache dir (app cache / streaming/). */
    public File streamingCacheDir() {
        File dir = new File(ctx.getCacheDir(),
                SyncCore.STREAMING_CACHE_DIR);
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    /** Delete streaming cache copies except keepName (null =
     *  all). Only our own cache names go (SyncCore plan).
     *  Called at app start (crash leftover), on book
     *  close/switch/exit and before a fetch — never from a
     *  sync, because auto-sync can run while a streamed book
     *  is being read and must not delete it under the reader. */
    public void clearStreamingCache(String keepName) {
        try {
            File dir = streamingCacheDir();
            File[] files = dir.listFiles();
            if (files == null) return;
            List<String> names = new ArrayList<>();
            for (File f : files) if (f.isFile()) names.add(f.getName());
            for (String name : SyncCore.streamingCacheCleanup(
                    names, keepName))
                new File(dir, name).delete();
        } catch (Exception ignored) {}
    }

    /** Forget the sync folder (does not delete anything in the cloud). */
    public void clearFolder() {
        prefs.edit().putString("syncFolderUri", "")
                .remove("lastWrittenProgressFingerprint")
                .remove("lastWrittenProgressFolder")
                .remove("ownProgressDocId")
                .remove("ownProgressFolder")
                .remove("ownProgressFileName")
                .remove("pendingCloseSyncAt")
                .putString("lastSyncStatus", "尚未設定雲端同步").commit();
        CloseSyncScheduler.cancel(ctx);
    }

    // ---------- local directories (v1.8 split; original = multi-path) ----------
    /** All original-library paths (folders + individual files),
     *  read-only; empty if none set. */
    public List<Uri> getOriginalPaths() {
        List<Uri> out = new ArrayList<>();
        for (String v : LocalDirs.resolveOriginalPaths(
                safePrefString("originalLibraryPaths"), "", true))
            out.add(Uri.parse(v));
        return out;
    }

    private void saveOriginalPaths(List<String> paths) {
        prefs.edit()
                .putString("originalLibraryPaths",
                        LocalDirs.encodeOriginalPaths(paths))
                .putBoolean("originalPathsMigrated", true)
                .putString("originalLibraryDirUri", firstTreePath(paths))
                .apply();
    }

    /** Append one original path (accumulate, never replace).
     *  Returns false if that exact path is already in the list. */
    public boolean addOriginalPath(Uri uri) {
        if (uri == null) return false;
        List<String> paths = LocalDirs.resolveOriginalPaths(
                safePrefString("originalLibraryPaths"), "", true);
        if (!LocalDirs.addOriginalPath(paths, uri.toString()))
            return false;
        saveOriginalPaths(paths);
        return true;
    }

    /** Remove one original path from the list (files untouched,
     *  library records/progress kept). */
    public boolean removeOriginalPath(Uri uri) {
        if (uri == null) return false;
        List<String> paths = LocalDirs.resolveOriginalPaths(
                safePrefString("originalLibraryPaths"), "", true);
        if (!LocalDirs.removeOriginalPath(paths, uri.toString()))
            return false;
        saveOriginalPaths(paths);
        return true;
    }

    /** True if this original path is a folder (tree), false for an
     *  individual book file. */
    public static boolean isTreePath(Uri uri) {
        try {
            return uri != null && DocumentsContract.isTreeUri(uri);
        } catch (Exception e) {
            return false;
        }
    }

    /** First original path, or null. Kept for summary/legacy use. */
    public Uri getOriginalDirUri() {
        List<Uri> paths = getOriginalPaths();
        return paths.isEmpty() ? null : paths.get(0);
    }

    /** Legacy single-directory setter: replaces the whole list. */
    public void setOriginalDirUri(Uri uri) {
        List<String> paths = new ArrayList<>();
        if (uri != null) paths.add(uri.toString());
        saveOriginalPaths(paths);
    }

    /** Local sync directory (download target); null = internal default. */
    public Uri getLocalSyncDirUri() {
        String s = safePrefString("localSyncDirUri");
        return s.isEmpty() ? null : Uri.parse(s);
    }

    public void setLocalSyncDirUri(Uri uri) {
        prefs.edit().putString("localSyncDirUri",
                uri == null ? "" : uri.toString()).apply();
    }

    /** Display name of one original path (folder or file). */
    public String describeOriginalPath(Uri uri) {
        if (uri == null) return "";
        if (isTreePath(uri)) {
            String name = getFolderDisplayName(uri);
            if (name != null && !name.isEmpty()) return name;
        } else {
            try (Cursor c = queryCancellable(uri,
                    new String[]{DocumentsContract.Document
                            .COLUMN_DISPLAY_NAME}, null)) {
                if (c != null && c.moveToFirst() && !c.isNull(0)
                        && !c.getString(0).isEmpty())
                    return c.getString(0);
            } catch (Exception ignored) {}
        }
        String seg = uri.getLastPathSegment();
        if (seg != null && !seg.isEmpty()) {
            int slash = seg.lastIndexOf('/');
            return slash >= 0 && slash + 1 < seg.length()
                    ? seg.substring(slash + 1) : seg;
        }
        return uri.toString();
    }

    public String describeOriginalDir() {
        List<Uri> paths = getOriginalPaths();
        if (paths.isEmpty()) return "尚未設定";
        if (paths.size() == 1) return describeOriginalPath(paths.get(0));
        return describeOriginalPath(paths.get(0)) + " 等 "
                + paths.size() + " 個路徑";
    }

    public String describeLocalSyncDir() {
        Uri tree = getLocalSyncDirUri();
        if (tree == null) return "軟體內（預設）";
        String name = getFolderDisplayName(tree);
        return name != null && !name.isEmpty() ? name : tree.toString();
    }

    /**
     * Would picking {@code candidate} clash with the other side
     * (same place, or one inside the other)? For an original path
     * the check is against the local sync directory; for the sync
     * directory it is against EVERY original path (folders and
     * files), so downloads can never land in / overwrite any part
     * of the original library. Returns a warning, or null if fine.
     */
    public String localDirConflict(Uri candidate, boolean forOriginal) {
        if (candidate == null) return null;
        List<Uri> others = new ArrayList<>();
        if (forOriginal) {
            Uri syncDir = getLocalSyncDirUri();
            if (syncDir != null) others.add(syncDir);
        } else {
            others.addAll(getOriginalPaths());
        }
        for (Uri other : others) {
            LocalDirs.Relation rel = LocalDirs.relation(
                    candidate.getAuthority(), docIdOf(candidate),
                    other.getAuthority(), docIdOf(other));
            if (rel == LocalDirs.Relation.DIFFERENT
                    && !candidate.equals(other)) continue;
            String picked = forOriginal ? "原始書庫路徑" : "本地同步目錄";
            String existing = forOriginal ? "本地同步目錄"
                    : "原始書庫路徑「" + describeOriginalPath(other) + "」";
            String relationText = rel == LocalDirs.Relation.SAME
                    ? "與目前的" + existing + "是同一個位置"
                    : rel == LocalDirs.Relation.CONTAINS
                    ? "包含目前的" + existing
                    : "位於目前的" + existing + "裡面";
            return "不能把" + picked + "設在這裡：它" + relationText + "。\n\n"
                    + "原始書庫是你自己藏書的地方，軟體只讀取、絕不寫入；"
                    + "本地同步目錄專門存放其他裝置同步下載的書。"
                    + "兩者必須是分開的路徑（也不能一個包住另一個），"
                    + "避免同步下載覆蓋原始書庫的書、或同步產生的檔案混進原始書庫。"
                    + "\n\n請改選另一個位置。";
        }
        return null;
    }

    /** Document id of a tree or single-document SAF URI. */
    private static String docIdOf(Uri uri) {
        try {
            return DocumentsContract.isTreeUri(uri)
                    ? DocumentsContract.getTreeDocumentId(uri)
                    : DocumentsContract.getDocumentId(uri);
        } catch (Exception e) {
            return uri.toString();
        }
    }

    /** True if the configured sync directory clashes with any
     *  original path (defence in depth: restored/edited prefs).
     *  Downloads must then fall back to internal storage, never
     *  write into the original library. */
    private boolean syncDirConflictsOriginal() {
        Uri syncDir = getLocalSyncDirUri();
        if (syncDir == null) return false;
        for (Uri original : getOriginalPaths()) {
            if (syncDir.equals(original) || LocalDirs.conflicts(
                    syncDir.getAuthority(), docIdOf(syncDir),
                    original.getAuthority(), docIdOf(original)))
                return true;
        }
        return false;
    }

    // ---- cloud identification from the SAF tree URI authority ----
    public static final String CLOUD_DRIVE = "Google Drive";
    public static final String CLOUD_DROPBOX = "Dropbox";
    public static final String CLOUD_ONEDRIVE = "OneDrive";
    public static final String CLOUD_OTHER = "其他資料夾";

    /** Best-effort cloud name for a SAF authority; null if unrecognised. */
    public static String cloudNameForAuthority(String authority) {
        if (authority == null) return null;
        String a = authority.toLowerCase(Locale.ROOT);
        if (a.contains("dropbox")) return CLOUD_DROPBOX;
        if (a.contains("skydrive") || a.contains("onedrive")
                || a.contains("microsoft")) return CLOUD_ONEDRIVE;
        if (a.contains("google") && (a.contains("docs") || a.contains("drive")))
            return CLOUD_DRIVE;
        return null;
    }

    /** Human-readable description of where sync goes. */
    public String describeTarget() {
        Uri tree = getFolderUri();
        if (tree == null) return null;
        String cloud = cloudNameForAuthority(tree.getAuthority());
        StringBuilder sb = new StringBuilder();
        sb.append("雲端：").append(cloud != null ? cloud
                : "其他（" + tree.getAuthority() + "）");
        String folder = getFolderDisplayName(tree);
        if (folder != null && !folder.isEmpty())
            sb.append("\n資料夾：").append(folder);
        long t = getLastSyncTime();
        if (t > 0) sb.append("\n上次同步：").append(new SimpleDateFormat(
                "yyyy/MM/dd HH:mm", Locale.TAIWAN).format(new Date(t)));
        sb.append("\n狀態：").append(getLastStatus());
        return sb.toString();
    }

    public String getFolderDisplayName(Uri tree) {
        try {
            String docId = DocumentsContract.getTreeDocumentId(tree);
            Uri docUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
            Cursor c = queryCancellable(docUri,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                    null);
            if (c != null) {
                try {
                    if (c.moveToFirst() && !c.isNull(0)) return c.getString(0);
                } finally { c.close(); }
            }
            String id = docId;
            int colon = id.lastIndexOf(':');
            if (colon >= 0) id = id.substring(colon + 1);
            int slash = id.lastIndexOf('/');
            if (slash >= 0) id = id.substring(slash + 1);
            return id.isEmpty() ? docId : id;
        } catch (Exception e) {
            return null;
        }
    }

    private void setStatus(String s) {
        SyncOperation.Control c = CURRENT_OPERATION.get();
        // An abandoned worker (caller already reported cancel/
        // timeout and stopped waiting) must not overwrite that
        // status when its provider call finally returns.
        if (c != null && c.isAbandoned()) return;
        if (c != null && c.isCancelRequested()
                && s != null && !s.contains("已取消")
                && !s.contains("逾時")) return;
        prefs.edit().putString("lastSyncStatus", s).apply();
    }

    /** Staged progress for the manual-sync progress bar. Called on the
     *  sync thread, including periodically during large transfers so
     *  the UI can tell "still transferring" from "hung". Percent is a
     *  coarse stage marker; e-ink only redraws on stage changes and
     *  throttled transfer updates. */
    public interface ProgressListener {
        void onStage(int percent, String stage);
    }

    private static void stage(ProgressListener l, int percent, String stage) {
        SyncOperation.Control c = CURRENT_OPERATION.get();
        if (c != null) c.beginStep(percent, stage);
        if (l != null) {
            try { l.onStage(percent, stage); } catch (Exception ignored) {}
        }
    }

    /** Name the exact sub-step about to block on the provider
     *  (列舉雲端資料夾 / 讀取進度檔 / 建立雲端檔案…), so a timeout
     *  or cancel can say where it stuck instead of only showing
     *  a broad stage. Keeps the current percent. */
    private static void beginStep(String label) {
        SyncOperation.Control c = CURRENT_OPERATION.get();
        if (c == null) return;
        c.beginStep(label);
        ProgressListener l = CURRENT_PROGRESS.get();
        if (l != null) {
            try { l.onStage(c.percent(), label); }
            catch (Exception ignored) {}
        }
    }

    private static void heartbeat() {
        SyncOperation.Control c = CURRENT_OPERATION.get();
        if (c != null) c.heartbeat();
    }

    private static void checkpoint()
            throws SyncOperation.CancelledException {
        SyncOperation.Control c = CURRENT_OPERATION.get();
        if (c != null) c.checkpoint();
    }

    private static boolean operationCancelled() {
        SyncOperation.Control c = CURRENT_OPERATION.get();
        return c != null && c.isCancelRequested();
    }

    /** Original-library scan progress (Kang): hashing a folder of
     *  large comics takes a while, so the UI shows
     *  「掃描中…已找到 N 本」 and the shelf refreshes in batches
     *  (batchSaved=true) instead of only at the very end. */
    public interface ScanProgressListener {
        void onScanProgress(int found, int processed, int changed,
                            boolean batchSaved);
    }

    /** Outcome of one sync round, for the UI summary + applying newer
     *  cloud progress to the book currently being read. */
    public static class Result {
        public volatile String status = "";
        public volatile boolean ok = false;
        /** User pressed 取消同步. */
        public volatile boolean cancelled = false;
        /** A step produced no progress for the inactivity limit. */
        public volatile boolean timedOut = false;
        /** Another operation still holds the cloud lock; this one
         *  never started (retry later instead of queueing). */
        public volatile boolean busy = false;
        /** Caller stopped waiting while the worker was still
         *  blocked inside a provider call. The worker stops at
         *  its next checkpoint; a retry reconciles anything the
         *  provider eventually completed. */
        public volatile boolean abandoned = false;
        /** Exact step that was stuck when cancelled/timed out. */
        public volatile String stuckStep = "";
        public volatile int uploaded = 0;
        public volatile int downloaded = 0;
        public volatile int deleted = 0;       // books removed by tombstone
        public volatile int deleteFailed = 0;  // cloud files not yet deleted
        public final List<String> deletedTitles =
                Collections.synchronizedList(new ArrayList<>());
        public volatile int progressUpdated = 0;
        public volatile int excludedComics = 0; // 漫畫完全不同步 skipped
        /** 串流模式: cloud books left undownloaded on purpose
         *  (on the shelf, fetched to cache when tapped). */
        public volatile int streamingDeferred = 0;
        /** fetchStreamingBook result: cache file uri to open
         *  (never persisted as the book's local uri) and the
         *  verified content hash. */
        public volatile String streamingCacheUri = "";
        public volatile String streamingHash = "";
        /** Per-book reasons a 未下載 book stayed undownloaded
         *  (《title》reason): cloud record without a book file,
         *  proven-bad cloud file skipped, 漫畫完全不同步, or a
         *  transfer error. Shown when the user taps that book;
         *  sync must not report plain success while these exist. */
        public final List<String> downloadFailures =
                Collections.synchronizedList(new ArrayList<>());
        // Diagnostics (v1.7): distinguish "cloud empty" from "already
        // local" from "listing/parse failed" when downloads are 0.
        public volatile int cloudRootEntries = 0;
        public volatile int cloudBooks = 0;      // records in progress JSON
        public volatile int cloudFiles = 0;      // book files in cloud listing
        public volatile int cloudOrphans = 0;    // cloud files without JSON entry
        public volatile int cloudProgressFiles = 0; // progress JSON copies found
        public volatile int localBooks = 0;
        public volatile int localUnreadable = 0;
        public volatile int plannedUploads = 0;
        public volatile int plannedDownloads = 0;
        public volatile int uploadUnconfirmed = 0;
        public final List<String> skippedTitles =
                Collections.synchronizedList(new ArrayList<>());
        // v1.11 diagnostics: which progress files were seen (with
        // modification times), which books took cloud progress, and
        // which newer cloud progress was deliberately not applied.
        public final List<String> progressFileDetails =
                Collections.synchronizedList(new ArrayList<>());
        public final List<String> progressUpdatedTitles =
                Collections.synchronizedList(new ArrayList<>());
        public final List<String> progressNotApplied =
                Collections.synchronizedList(new ArrayList<>());
        // v1.12: per-book cloud-vs-local merge decisions, and
        // identity fingerprints so two devices can prove they are
        // really syncing the same folder/file — Drive allows
        // duplicate names, so "HabaoSync1" on both screens does not
        // prove it (Kang's Test/HabaoSync/HabaoSync1 saga).
        public final List<String> progressDecisions =
                Collections.synchronizedList(new ArrayList<>());
        public volatile String syncFolderName = "";
        public volatile String syncFolderFingerprint = "";
        // v1.13 SAF identity diagnostics: full authority, tree URI
        // type, masked root documentId and its parsed Drive doc=
        // part (comparable across devices, unlike fingerprints).
        public volatile String safAuthority = "";
        public volatile String safTreeType = "";
        public volatile String safRootDocIdMasked = "";
        public volatile String safRootDriveDocMasked = "";
        public volatile String ownProgressFile = "";
        public volatile String note = ""; // e.g. local-dir fallback explanation
    }

    // ---------- SAF helpers ----------

    private static class Child {
        String docId; String name; String mime; long size; long modified;
        Uri uri;
        /** docId of the folder this entry was listed from
         *  (cloud books/ listings and root fallback only; ""
         *  elsewhere). Lets dedupeCloudBookFiles judge
         *  duplicates inside one folder from the merged
         *  cloudFilesAll snapshot instead of re-listing every
         *  books/ folder; consolidateBooksDirs updates it when
         *  it moves a file into the canonical folder. */
        String parentDocId = "";
        /** Name of the folder this file sits in (scan only;
         *  "" elsewhere). Comics take their series name from
         *  it (ComicSeries) — but only from a subfolder: a
         *  loose file directly in the added root folder gets
         *  no series folder, so the root (e.g. Comics) never
         *  becomes one giant series. */
        String parentName = "";
        boolean inSubfolder = false;
        /** Some ancestor folder (added root included) is a
         *  comic/manga/漫畫 folder: auto comic shelf even
         *  for MOBI/PDF/EPUB (Kang: MOBI under comic/). */
        boolean comicFolder = false;
    }

    /** InputStream whose close also unregisters it from the
     *  operation control. Cancelling closes the wrapper from
     *  another thread, which is the only lever available against
     *  a provider stream blocked in read(). */
    private static final class RegisteredInputStream
            extends FilterInputStream {
        private final SyncOperation.Control control;
        private boolean closed = false;

        RegisteredInputStream(InputStream in,
                              SyncOperation.Control control) {
            super(in);
            this.control = control;
        }

        @Override public synchronized void close() throws IOException {
            if (closed) return;
            closed = true;
            if (control != null) control.unregister(this);
            super.close();
        }
    }

    private static final class RegisteredOutputStream
            extends FilterOutputStream {
        private final SyncOperation.Control control;
        private boolean closed = false;

        RegisteredOutputStream(OutputStream out,
                               SyncOperation.Control control) {
            super(out);
            this.control = control;
        }

        @Override public synchronized void close() throws IOException {
            if (closed) return;
            closed = true;
            if (control != null) control.unregister(this);
            super.close();
        }
    }

    /**
     * ContentResolver.query with a CancellationSignal wired to the
     * current operation, so 取消同步／逾時 can actually interrupt a
     * provider that never answers a listing (the 245-second hang).
     * The returned cursor is registered for close-on-cancel;
     * callers close it as usual.
     */
    private Cursor queryCancellable(Uri uri, String[] projection,
                                    String stepLabel) throws Exception {
        checkpoint();
        if (stepLabel != null) beginStep(stepLabel);
        SyncOperation.Control c = CURRENT_OPERATION.get();
        CancellationSignal signal = c == null
                ? null : new CancellationSignal();
        Runnable cancelAction = signal == null ? null
                : c.registerCancelAction(signal::cancel);
        try {
            Cursor cursor = ctx.getContentResolver().query(uri,
                    projection, null, null, null, signal);
            checkpoint();
            if (cursor != null && c != null) c.register(cursor);
            heartbeat();
            return cursor;
        } catch (OperationCanceledException e) {
            checkpoint(); // rethrows as CancelledException
            throw e;
        } finally {
            if (c != null && cancelAction != null)
                c.unregisterCancelAction(cancelAction);
        }
    }

    private List<Child> listChildren(Uri tree, String parentDocId)
            throws Exception {
        return listChildren(tree, parentDocId, "列舉資料夾…");
    }

    private List<Child> listChildren(Uri tree, String parentDocId,
                                     String stepLabel) throws Exception {
        List<Child> out = new ArrayList<>();
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                tree, parentDocId);
        Cursor c = queryCancellable(childrenUri, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED},
                stepLabel);
        if (c == null)
            throw new IOException("資料夾列舉失敗（provider 未回傳資料）");
        try {
            int rows = 0;
            while (c.moveToNext()) {
                if ((++rows & 63) == 0) {
                    checkpoint();
                    heartbeat();
                }
                Child ch = new Child();
                ch.docId = c.getString(0);
                ch.name = c.isNull(1) ? "" : c.getString(1);
                ch.mime = c.isNull(2) ? "" : c.getString(2);
                ch.size = c.isNull(3) ? 0 : c.getLong(3);
                ch.modified = c.isNull(4) ? 0 : c.getLong(4);
                ch.uri = DocumentsContract.buildDocumentUriUsingTree(tree, ch.docId);
                out.add(ch);
            }
            checkpoint();
            heartbeat();
        } finally { c.close(); }
        return out;
    }

    private InputStream openIn(Uri uri) throws Exception {
        checkpoint();
        InputStream raw;
        if ("file".equals(uri.getScheme())) {
            raw = new FileInputStream(new File(uri.getPath()));
        } else {
            raw = ctx.getContentResolver().openInputStream(uri);
            if (raw == null) throw new IOException("無法開啟檔案");
        }
        SyncOperation.Control c = CURRENT_OPERATION.get();
        InputStream wrapped = c == null ? raw
                : c.register(new RegisteredInputStream(raw, c));
        try {
            checkpoint();
        } catch (Exception e) {
            try { wrapped.close(); } catch (Exception ignored) {}
            throw e;
        }
        heartbeat();
        return wrapped;
    }

    private OutputStream openOut(Uri uri, String mode) throws Exception {
        return openOut(uri, mode, null);
    }

    private OutputStream openOut(Uri uri, String mode,
                                 String stepLabel) throws Exception {
        checkpoint();
        if (stepLabel != null) beginStep(stepLabel);
        OutputStream raw = ctx.getContentResolver()
                .openOutputStream(uri, mode);
        if (raw == null) throw new IOException("無法寫入檔案");
        SyncOperation.Control c = CURRENT_OPERATION.get();
        OutputStream wrapped = c == null ? raw
                : c.register(new RegisteredOutputStream(raw, c));
        try {
            checkpoint();
        } catch (Exception e) {
            try { wrapped.close(); } catch (Exception ignored) {}
            throw e;
        }
        heartbeat();
        return wrapped;
    }

    /** DocumentsContract.createDocument with step naming and
     *  checkpoints. The call itself has no cancellation API; if
     *  it blocks past the inactivity limit the caller abandons
     *  the wait and this checkpoint stops the worker when the
     *  provider finally answers. */
    private Uri createDocumentCancellable(Uri parent, String mime,
                                          String name,
                                          String stepLabel)
            throws Exception {
        checkpoint();
        beginStep(stepLabel);
        Uri created = DocumentsContract.createDocument(
                ctx.getContentResolver(), parent, mime, name);
        heartbeat();
        checkpoint();
        return created;
    }

    private boolean deleteDocumentCancellable(Uri uri,
                                              String stepLabel)
            throws Exception {
        checkpoint();
        beginStep(stepLabel);
        boolean deleted = DocumentsContract.deleteDocument(
                ctx.getContentResolver(), uri);
        heartbeat();
        checkpoint();
        return deleted;
    }

    private Uri renameDocumentCancellable(Uri uri, String name,
                                          String stepLabel)
            throws Exception {
        checkpoint();
        beginStep(stepLabel);
        Uri renamed = DocumentsContract.renameDocument(
                ctx.getContentResolver(), uri, name);
        heartbeat();
        checkpoint();
        return renamed;
    }

    private Uri moveDocumentCancellable(Uri uri, Uri sourceParent,
                                        Uri targetParent,
                                        String stepLabel)
            throws Exception {
        checkpoint();
        beginStep(stepLabel);
        Uri moved = DocumentsContract.moveDocument(
                ctx.getContentResolver(), uri, sourceParent,
                targetParent);
        heartbeat();
        checkpoint();
        return moved;
    }

    // ---------- partial-transfer cleanup ----------
    //
    // Uploads/downloads/progress writes go to a temporary name
    // first (…habao-uploading-… / …habao-downloading-… /
    // …habao-writing-…) and are renamed to the real name only
    // after the bytes are complete and verified. A cancel/timeout
    // therefore never leaves a truncated file under the real
    // book/progress name for another device to trip over. The
    // temp document URI is persisted before transferring, so the
    // next sync can delete the leftover even after process death.
    // Cleanup only deletes documents whose CURRENT display name
    // still carries a temp marker: if a rename actually completed
    // after the caller gave up waiting, the document is the real
    // file now and must be kept.

    private static final String TEMP_MARKER_UPLOADING =
            ".habao-uploading-";
    private static final String TEMP_MARKER_DOWNLOADING =
            ".habao-downloading-";
    private static final String TEMP_MARKER_WRITING =
            ".habao-writing-";

    private static boolean isTempTransferName(String name) {
        return name != null
                && (name.contains(TEMP_MARKER_UPLOADING)
                || name.contains(TEMP_MARKER_DOWNLOADING)
                || name.contains(TEMP_MARKER_WRITING));
    }

    private static String tempTransferName(String finalName,
                                           String marker) {
        return finalName + marker
                + Long.toString(System.nanoTime(), 36);
    }

    private void registerPendingCleanup(Uri uri) {
        if (uri == null) return;
        synchronized (PENDING_CLEANUP_LOCK) {
            Set<String> pending = loadPendingCleanup();
            if (pending.add(uri.toString()))
                savePendingCleanup(pending);
        }
    }

    private void clearPendingCleanup(Uri uri) {
        if (uri == null) return;
        synchronized (PENDING_CLEANUP_LOCK) {
            Set<String> pending = loadPendingCleanup();
            if (pending.remove(uri.toString()))
                savePendingCleanup(pending);
        }
    }

    private Set<String> loadPendingCleanup() {
        Set<String> out = new LinkedHashSet<>();
        String raw = safePrefString("pendingSyncCleanupUris");
        if (!raw.isEmpty())
            for (String line : raw.split("\n"))
                if (!line.trim().isEmpty()) out.add(line.trim());
        return out;
    }

    private void savePendingCleanup(Set<String> pending) {
        // Commit: the whole point is surviving process death
        // mid-transfer.
        prefs.edit().putString("pendingSyncCleanupUris",
                String.join("\n", pending)).commit();
    }

    /**
     * Delete leftover temp transfer files from an interrupted
     * sync. Runs at the start of a full sync / single download,
     * under the current operation's timeout/cancel control.
     * Failures keep the marker for the next attempt and are
     * noted, never silently treated as cleaned.
     */
    private void cleanupPendingTransfers(Result result)
            throws Exception {
        Set<String> pending;
        synchronized (PENDING_CLEANUP_LOCK) {
            pending = loadPendingCleanup();
        }
        if (pending.isEmpty()) return;
        for (String uriString : new ArrayList<>(pending)) {
            checkpoint();
            Uri uri = Uri.parse(uriString);
            try {
                String name = "file".equals(uri.getScheme())
                        ? new File(uri.getPath()).getName()
                        : queryDisplayName(uri,
                                "清理上次未完成的傳輸暫存檔…");
                if (name == null) {
                    // Cannot prove what this document is now;
                    // keep the marker rather than deleting blind.
                    continue;
                }
                if (!isTempTransferName(name)) {
                    // Rename completed after all: this is the real
                    // file now, keep it.
                    clearPendingCleanup(uri);
                    continue;
                }
                if ("file".equals(uri.getScheme())) {
                    new File(uri.getPath()).delete();
                } else {
                    deleteDocumentCancellable(uri,
                            "清理上次未完成的傳輸暫存檔…");
                }
                clearPendingCleanup(uri);
            } catch (SyncOperation.CancelledException e) {
                throw e;
            } catch (Exception e) {
                if (operationCancelled()) throw e;
                if (result != null)
                    result.note = appendNote(result.note,
                            "上次未完成的傳輸暫存檔清理失敗，"
                            + "下次同步再試：" + e.getMessage());
            }
        }
    }

    /** Checkpoint for contexts that cannot throw the checked
     *  CancelledException; the operation wrapper unwraps it. */
    private static void checkpointUnchecked() {
        try {
            checkpoint();
        } catch (SyncOperation.CancelledException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------- bounded sync operation execution ----------
    //
    // Every cloud operation (full sync, single-book download,
    // close-time progress write) runs on a worker thread under a
    // SyncOperation.Control. The calling thread waits only while
    // the operation keeps making progress: 60 seconds with no
    // activity (no step change, no transfer chunk, no scan file)
    // or a user cancel requests cancellation, closes what can be
    // closed, and after a 5-second grace the caller returns a
    // timeout/cancel result naming the stuck step even if the
    // provider call itself never answers. The abandoned worker
    // stops at its next checkpoint and cannot overwrite the
    // reported status; the next sync reconciles whatever the
    // provider eventually completed, and temp-file naming +
    // pending cleanup keep partial transfers from being mistaken
    // for complete books/progress.

    private interface OperationBody {
        void run() throws Exception;
    }

    private Result fillCancelledResult(Result result,
                                       SyncOperation.Control control,
                                       boolean abandoned) {
        result.ok = false;
        result.timedOut = control.isTimedOut();
        result.cancelled = !result.timedOut;
        result.abandoned = abandoned;
        result.stuckStep = control.step();
        result.status = SyncOperation.cancelledStatus(
                control, abandoned);
        setStatus(result.status);
        return result;
    }

    private Result fillBusyResult(Result result,
                                  SyncOperation.Info active,
                                  boolean reportStatus) {
        result.ok = false;
        result.busy = true;
        result.stuckStep = active == null ? "" : active.step;
        long now = System.currentTimeMillis();
        result.timedOut = active != null
                && active.silentSeconds(now) * 1000L
                        >= SyncOperation.STEP_TIMEOUT_MS;
        result.status = SyncOperation.busyStatus(active, now);
        if (reportStatus) setStatus(result.status);
        return result;
    }

    private Result executeSyncOperation(SyncHandle handle,
                                        ProgressListener progress,
                                        boolean waitForActive,
                                        boolean reportBusyStatus,
                                        Result result,
                                        OperationBody body) {
        SyncOperation.Control control = handle.control;
        control.beginStep("準備同步…");
        // Caller acquires the permit, then transfers ownership
        // to the worker below. The permit (unlike a ReentrantLock)
        // may be released by the worker thread.
        SyncOperation.OperationGate.Permit permit =
                SYNC_OPERATION_GATE.tryAcquire();
        if (permit == null && !waitForActive) {
            SyncOperation.Control active = ACTIVE_SYNC.get();
            return fillBusyResult(result,
                    active == null ? null : active.info(),
                    reportBusyStatus);
        }
        long lastActiveActivitySeen = -1L;
        boolean previousTimedOut = false;
        while (permit == null) {
            if (control.isCancelRequested())
                return fillCancelledResult(result, control, false);
            SyncOperation.Control active = ACTIVE_SYNC.get();
            if (active != null && active != control) {
                SyncOperation.Info info = active.info();
                control.setStep("等待上一個同步結束（目前："
                        + info.step + "）");
                if (info.lastActivityAt != lastActiveActivitySeen) {
                    lastActiveActivitySeen = info.lastActivityAt;
                    control.heartbeat();
                }
                long now = System.currentTimeMillis();
                if (!info.cancelRequested
                        && now - info.lastActivityAt
                                >= SyncOperation.STEP_TIMEOUT_MS) {
                    // Previous operation is wedged: cancel it so
                    // this retry can proceed once it unwinds.
                    active.cancel(true);
                    previousTimedOut = true;
                }
                if (previousTimedOut
                        && now - info.lastActivityAt
                                >= SyncOperation.STEP_TIMEOUT_MS
                                        + SyncOperation.CANCEL_GRACE_MS) {
                    return fillBusyResult(result, info,
                            reportBusyStatus);
                }
            } else {
                control.setStep("等待上一個同步結束…");
            }
            try {
                permit = SYNC_OPERATION_GATE.tryAcquire(
                        250L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                control.cancel(false);
                return fillCancelledResult(result, control, false);
            }
        }
        if (previousTimedOut)
            result.note = appendNote(result.note,
                    "上一個同步逾時已停止，本次重新同步");
        ACTIVE_SYNC.set(control);
        control.startWatchdog();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> bodyError = new AtomicReference<>();
        // Ownership transfers to the worker; it releases this
        // permit in its finally block (exactly once).
        final SyncOperation.OperationGate.Permit workerPermit = permit;
        Thread worker = new Thread(() -> {
            CURRENT_OPERATION.set(control);
            CURRENT_PROGRESS.set(progress);
            try {
                body.run();
            } catch (Throwable t) {
                bodyError.set(t);
            } finally {
                // Cleanup must complete even if one step throws:
                // a leaked permit or a latch never counted down
                // would wedge every later sync.
                try {
                    CURRENT_PROGRESS.remove();
                    CURRENT_OPERATION.remove();
                } finally {
                    try {
                        workerPermit.close();
                    } finally {
                        try {
                            ACTIVE_SYNC.compareAndSet(control, null);
                            control.markFinished();
                        } finally {
                            done.countDown();
                        }
                    }
                }
            }
        }, "habao-sync-worker");
        worker.setDaemon(true);
        control.attachWorker(worker);
        try {
            worker.start();
        } catch (Throwable t) {
            // Worker never ran, so ownership never transferred:
            // the caller releases the permit itself.
            ACTIVE_SYNC.compareAndSet(control, null);
            control.markFinished();
            permit.close();
            if (t instanceof Error) throw (Error) t;
            result.ok = false;
            result.status = "同步失敗：無法啟動同步工作"
                    + "（本機進度已保存，請再按「立即同步」重試）";
            setStatus(result.status);
            return result;
        }

        boolean interrupted = false;
        while (true) {
            boolean finished;
            try {
                finished = done.await(250L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
                control.cancel(false);
                finished = done.getCount() == 0;
            }
            if (finished) break;
            long now = System.currentTimeMillis();
            if (control.timeoutDue(now)) control.cancel(true);
            if (control.abandonDue(now)) {
                control.markAbandoned();
                Result abandoned = fillCancelledResult(
                        result, control, true);
                if (interrupted)
                    Thread.currentThread().interrupt();
                return abandoned;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        Result out = result;
        Throwable error = bodyError.get();
        if (error instanceof Error) throw (Error) error;
        if (control.isCancelRequested())
            return fillCancelledResult(out, control, false);
        if (error != null && (out.status == null
                || out.status.isEmpty())) {
            out.ok = false;
            out.status = "同步失敗：" + error.getMessage()
                    + "（本機進度已保存，請再按「立即同步」重試）";
            setStatus(out.status);
        }
        return out;
    }

    /** Implicit operation control for standalone scan / relocate /
     *  duplicate work running on its caller's thread. Returns
     *  null when already inside a sync operation (that control
     *  governs). Caller must endImplicitOperation in finally. */
    private SyncOperation.Control beginImplicitOperation(String kind) {
        if (CURRENT_OPERATION.get() != null) return null;
        SyncOperation.Control control =
                new SyncOperation.Control(kind);
        CURRENT_OPERATION.set(control);
        control.startWatchdog();
        return control;
    }

    private void endImplicitOperation(
            SyncOperation.Control control) {
        if (control == null) return;
        control.markFinished();
        if (CURRENT_OPERATION.get() == control)
            CURRENT_OPERATION.remove();
    }

    /**
     * Acquire the scan lock, waiting with step reporting instead
     * of blocking invisibly on a monitor. Returns true when this
     * call acquired it (caller must releaseScanLock), false when
     * the current thread already held it (nested scan).
     */
    private boolean acquireScanLock()
            throws SyncOperation.CancelledException {
        if (SCAN_LOCK.isHeldByCurrentThread()) return false;
        SyncOperation.Control control = CURRENT_OPERATION.get();
        long lastActiveActivitySeen = -1L;
        boolean previousTimedOut = false;
        while (true) {
            checkpoint();
            try {
                if (SCAN_LOCK.tryLock(250L, TimeUnit.MILLISECONDS)) {
                    if (control != null) ACTIVE_SCAN.set(control);
                    if (control != null) control.heartbeat();
                    return true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (control != null) control.cancel(false);
                checkpoint();
                throw new SyncOperation.CancelledException(
                        false, control == null
                                ? "等待本地掃描結束" : control.step());
            }
            SyncOperation.Control active = ACTIVE_SCAN.get();
            if (active != null && active != control) {
                SyncOperation.Info info = active.info();
                if (control != null) {
                    control.setStep("等待本地掃描結束（目前："
                            + info.step + "）");
                    if (info.lastActivityAt
                            != lastActiveActivitySeen) {
                        lastActiveActivitySeen = info.lastActivityAt;
                        control.heartbeat();
                    }
                }
                long now = System.currentTimeMillis();
                if (!info.cancelRequested
                        && now - info.lastActivityAt
                                >= SyncOperation.STEP_TIMEOUT_MS) {
                    active.cancel(true);
                    previousTimedOut = true;
                }
                if (previousTimedOut
                        && now - info.lastActivityAt
                                >= SyncOperation.STEP_TIMEOUT_MS
                                        + SyncOperation.CANCEL_GRACE_MS) {
                    if (control != null) control.cancel(true);
                    throw new SyncOperation.CancelledException(true,
                            "等待本地掃描結束（目前：" + info.step + "）");
                }
            } else if (control != null) {
                control.setStep("等待本地掃描結束…");
            }
        }
    }

    private void releaseScanLock(boolean acquired) {
        if (!acquired) return;
        SyncOperation.Control control = CURRENT_OPERATION.get();
        SCAN_LOCK.unlock();
        if (control != null)
            ACTIVE_SCAN.compareAndSet(control, null);
    }

    /**
     * True when the recorded document still exists and can be
     * read. A query alone is not enough: Kang's stale record
     * (folder renamed JOJO冒險野郎 -> JOJO, file gone) only
     * failed on open, with the provider's "Failed to determine
     * if primary: … is child of primary: … / Missing file"
     * FileNotFound. Reading one byte proves existence + grant.
     * Blocking; background thread only.
     */
    public boolean isBookUriReadable(String uriString) {
        if (uriString == null || uriString.isEmpty()) return false;
        try {
            Uri uri = Uri.parse(uriString);
            if ("file".equals(uri.getScheme())) {
                File f = new File(uri.getPath());
                return f.isFile() && f.canRead();
            }
            try (InputStream is = openIn(uri)) {
                return is.read() >= 0;
            }
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Relocate a book whose recorded uri is stale (file/folder
     * moved or renamed): rescan every added original-library
     * path and find the same book by content hash, else by
     * file name (LocalDirs.chooseRelocation), then update the
     * stored record's uri/title/size/source folder in place,
     * preserving progress. Only plausible candidates (same
     * title+format, or same size — a rename keeps the size)
     * are hashed, so a shelf of large comics is not rehashed.
     * Returns true when found and the record was updated.
     * Blocking; background thread only.
     */
    public boolean relocateStaleBook(BookStore.Book book) {
        SyncOperation.Control implicit =
                beginImplicitOperation("找回書籍位置");
        boolean acquired = false;
        try {
            acquired = acquireScanLock();
            return relocateStaleBookLocked(book);
        } catch (SyncOperation.CancelledException e) {
            lastScanFailure = SyncOperation.cancelledStatus(
                    CURRENT_OPERATION.get() != null
                            ? CURRENT_OPERATION.get() : implicit,
                    false);
            return false;
        } catch (IllegalStateException e) {
            if (e.getCause() instanceof
                    SyncOperation.CancelledException) {
                SyncOperation.Control c = CURRENT_OPERATION.get();
                if (c != null)
                    lastScanFailure = SyncOperation
                            .cancelledStatus(c, false);
                return false;
            }
            throw e;
        } finally {
            releaseScanLock(acquired);
            endImplicitOperation(implicit);
        }
    }

    private boolean relocateStaleBookLocked(
            BookStore.Book book) {
        if (book == null) return false;
        List<Uri> paths = getOriginalPaths();
        if (paths.isEmpty()) return false;
        final List<LocalDirs.RelocationCandidate> candidates =
                new ArrayList<>();
        JSONObject cache;
        try {
            cache = new JSONObject(
                    prefs.getString("localScanCache", "{}"));
        } catch (Exception e) { cache = new JSONObject(); }
        final JSONObject scanCache = cache;
        final boolean[] cacheChanged = {false};
        for (Uri path : paths) {
            try {
                if (isTreePath(path)) {
                    collectTree(path,
                            DocumentsContract.getTreeDocumentId(path),
                            describeOriginalPath(path),
                            BookFormats.hasComicFolder(
                                    DocumentsContract.getTreeDocumentId(path)),
                            ch -> addRelocationCandidate(book, ch,
                                    scanCache, cacheChanged,
                                    candidates),
                            new HashSet<>(), 0, new int[1]);
                } else {
                    Child one = querySingleFile(path);
                    if (one != null)
                        addRelocationCandidate(book, one, scanCache,
                                cacheChanged, candidates);
                }
            } catch (Exception e) {
                if (operationCancelled()) throw new IllegalStateException(
                        new SyncOperation.CancelledException(
                                CURRENT_OPERATION.get().isTimedOut(),
                                CURRENT_OPERATION.get().step()));
                // One inaccessible path must not block the rest.
            }
        }
        if (cacheChanged[0])
            prefs.edit().putString("localScanCache",
                    scanCache.toString()).apply();
        LocalDirs.RelocationCandidate found =
                LocalDirs.chooseRelocation(book.title, book.format,
                        book.size, book.hash, candidates);
        if (found == null) return false;
        // Capture the old identity before mutating, so the
        // stored stale record (and any duplicate scan record
        // of the moved file) can be replaced by this one.
        String oldId = book.id, oldHash = book.hash;
        String oldLegacy = book.legacyId;
        book.uri = found.uri;
        book.title = LocalDirs.candidateTitle(found.name);
        if (!found.format.isEmpty()) book.format = found.format;
        if (found.size > 0) book.size = found.size;
        book.sourceFolder = found.parentFolder;
        book.comicFolder = found.comicFolder;
        if (!found.hash.isEmpty()) {
            SyncCore.Record r = book.toRecord();
            SyncCore.applyHash(r, found.hash);
            String keepUri = book.uri;
            book.applyRecord(r);
            book.uri = keepUri;
            book.sourceFolder = found.parentFolder;
            book.comicFolder = found.comicFolder;
        }
        List<BookStore.Book> list = store.load();
        List<BookStore.Book> kept = new ArrayList<>();
        BookStore.Book bestProgress = book;
        for (BookStore.Book b : list) {
            boolean sameOld = (!oldId.isEmpty()
                    && oldId.equals(b.id))
                    || (!oldHash.isEmpty()
                    && oldHash.equals(b.hash))
                    || (!oldLegacy.isEmpty()
                    && oldLegacy.equals(b.legacyId));
            boolean sameNew = !book.hash.isEmpty()
                    && book.hash.equals(b.hash);
            if (sameOld || sameNew) {
                if (b.percent() > bestProgress.percent()
                        || (b.percent() == bestProgress.percent()
                        && b.updatedAt > bestProgress.updatedAt))
                    bestProgress = b;
                if (b.shelfUpdatedAt > book.shelfUpdatedAt) {
                    book.shelf = b.shelf;
                    book.shelfUpdatedAt = b.shelfUpdatedAt;
                }
                if (b.marksUpdatedAt > book.marksUpdatedAt) {
                    book.finished = b.finished;
                    book.favorite = b.favorite;
                    book.marksUpdatedAt = b.marksUpdatedAt;
                }
                if (b.addedAt > 0 && (book.addedAt == 0
                        || b.addedAt < book.addedAt))
                    book.addedAt = b.addedAt;
                if (book.cloudFile.isEmpty())
                    book.cloudFile = b.cloudFile;
                book.updatedAt = Math.max(book.updatedAt,
                        b.updatedAt);
                continue;
            }
            kept.add(b);
        }
        if (bestProgress != book) {
            book.offset = bestProgress.offset;
            book.pdfPage = bestProgress.pdfPage;
            book.pdfTotal = bestProgress.pdfTotal;
            book.textLen = bestProgress.textLen;
            book.pdfReflow = bestProgress.pdfReflow;
        }
        kept.add(0, book);
        kept.sort((a, b) -> Long.compare(b.updatedAt, a.updatedAt));
        store.save(kept);
        return true;
    }

    private void addRelocationCandidate(BookStore.Book book,
            Child ch, JSONObject scanCache,
            boolean[] cacheChanged,
            List<LocalDirs.RelocationCandidate> out) {
        String format = BookFormats.fromName(ch.name);
        if (format.isEmpty()) format = BookFormats.fromMime(ch.mime);
        if (format.isEmpty() || "doc".equals(format)) return;
        if (BookFormats.isSystemLogFile(ch.name)) return;
        if (SyncCore.isDirectoryMime(ch.mime)) return;
        if (ch.uri.toString().equals(book.uri)) return;
        boolean sameName = format.equals(book.format)
                && LocalDirs.candidateTitle(ch.name)
                        .equals(book.title);
        boolean sameSize = book.size > 0 && ch.size == book.size;
        if (!sameName && !sameSize) return;
        LocalDirs.RelocationCandidate c =
                new LocalDirs.RelocationCandidate();
        c.uri = ch.uri.toString();
        c.name = ch.name;
        c.format = format;
        c.size = ch.size;
        c.parentFolder = ch.inSubfolder
                ? ComicSeries.usableFolderName(ch.parentName) : "";
        c.comicFolder = ch.comicFolder;
        // Hash only plausible candidates; reuse the scan cache
        // when size+mtime still match.
        String docKey = ch.uri.getAuthority() + "|" + ch.docId;
        String[] parts = scanCache.optString(docKey, "")
                .split("\\|");
        try {
            if (parts.length == 3 && SyncCore.isHashId(parts[0])
                    && Long.parseLong(parts[1]) == ch.size
                    && Long.parseLong(parts[2]) == ch.modified)
                c.hash = parts[0];
        } catch (Exception ignored) {}
        if (c.hash.isEmpty()) {
            try (InputStream is = openIn(ch.uri)) {
                c.hash = hashStream(is);
                scanCache.put(docKey, c.hash + "|" + ch.size
                        + "|" + ch.modified);
                cacheChanged[0] = true;
            } catch (Exception e) {
                if (operationCancelled()) throw new IllegalStateException(
                        new SyncOperation.CancelledException(
                                CURRENT_OPERATION.get().isTimedOut(),
                                CURRENT_OPERATION.get().step()));
                return; // unreadable candidate: not a relocation
            }
        }
        out.add(c);
    }

    private String readAll(Uri uri) throws Exception {
        try (InputStream is = openIn(uri)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            while (true) {
                checkpoint();
                int n = is.read(buf);
                if (n < 0) break;
                if (n == 0) continue;
                bos.write(buf, 0, n);
                heartbeat();
            }
            checkpoint();
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** SHA-256 with per-chunk heartbeat/checkpoint, replacing
     *  SyncCore.sha256Hex(InputStream) inside sync/scan so hashing
     *  a large comic counts as progress (no false timeout) and
     *  still stops promptly on cancel. */
    private String hashStream(InputStream is) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[64 * 1024];
        while (true) {
            checkpoint();
            int n = is.read(buf);
            if (n < 0) break;
            if (n == 0) continue;
            md.update(buf, 0, n);
            heartbeat();
        }
        checkpoint();
        return hexOf(md.digest());
    }

    /** Copy with throttled progress callbacks; returns bytes copied.
     *  If digest != null it is updated with the copied bytes.
     *  Every chunk heartbeats the operation control, so a slow
     *  but moving transfer never trips the inactivity timeout,
     *  while a wedged read/write does. */
    private long copyStream(InputStream in, OutputStream out, long totalBytes,
                            MessageDigest digest, ProgressListener progress,
                            int percentFrom, int percentTo, String label)
            throws Exception {
        byte[] buf = new byte[64 * 1024];
        long done = 0;
        long lastReport = 0;
        while (true) {
            checkpoint();
            int n = in.read(buf);
            if (n < 0) break;
            if (n == 0) continue;
            heartbeat();
            checkpoint();
            out.write(buf, 0, n);
            heartbeat();
            if (digest != null) digest.update(buf, 0, n);
            done += n;
            long now = System.currentTimeMillis();
            if (progress != null && now - lastReport > 2000) {
                lastReport = now;
                int pct = percentFrom;
                if (totalBytes > 0)
                    pct = percentFrom + (int) ((percentTo - percentFrom)
                            * Math.min(1.0, done / (double) totalBytes));
                stage(progress, pct, label + "（" + mb(done)
                        + (totalBytes > 0 ? " / " + mb(totalBytes) : "") + "）");
            }
        }
        checkpoint();
        out.flush();
        heartbeat();
        checkpoint();
        return done;
    }

    private static String mb(long bytes) {
        return String.format(Locale.TAIWAN, "%.1f MB", bytes / 1048576.0);
    }

    /** Short identity fingerprint (first 8 hex of SHA-256) for a
     *  folder/file document id. Two devices showing the same
     *  fingerprint are provably looking at the same cloud object;
     *  different fingerprints with the same display name mean
     *  duplicate same-name folders/files (v1.12 diagnostics). */
    static String fingerprint(String id) {
        if (id == null) return "未知";
        String h = SyncCore.sha256Hex(
                id.getBytes(StandardCharsets.UTF_8));
        return h.length() >= 8 ? h.substring(0, 8) : h;
    }

    private static String hexOf(byte[] digest) {
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    // ---------- original library scan (read-only, multi-path) ----------

    public int scanOriginalDir() {
        return scanOriginalDir(Collections.emptySet(), null);
    }

    public int scanOriginalDir(Set<String> reviveSourceUris) {
        return scanOriginalDir(reviveSourceUris, null);
    }

    /**
     * Scan every original-library path (folders recursively, plus
     * individual book files) for supported books and add new ones
     * to the library. Files are hashed and upserted as they are
     * found — deduped by document and by content hash across paths
     * (overlapping folders / a file also inside a folder / the same
     * book in two places enters once) — and the library is saved
     * in batches (LocalDirs.shouldFlushScanBatch) with progress
     * callbacks, so a folder of large comics appears on the shelf
     * progressively instead of only after every hash finishes.
     * READ-ONLY: never writes, renames or deletes anything in those
     * paths; the hash cache lives in app preferences and is also
     * persisted per batch, so an interrupted scan keeps its work.
     * The local sync directory is deliberately NOT scanned.
     *
     * @param reviveSourceUris paths the user has just explicitly
     *        added (file or folder): a previously deleted book
     *        found via one of these is revived (manual re-import
     *        semantics); ordinary scans keep tombstones suppressed.
     * Returns books added/relinked; -1 if paths exist but none of
     * them could be accessed. Blocking; background thread only.
     */
    public int scanOriginalDir(Set<String> reviveSourceUris,
            ScanProgressListener progress) {
        SyncOperation.Control implicit =
                beginImplicitOperation("本地掃描");
        boolean acquired = false;
        try {
            acquired = acquireScanLock();
            int changed = scanOriginalDirLocked(
                    reviveSourceUris, progress);
            if (implicit != null && changed >= 0)
                lastScanFailure = "";
            return changed;
        } catch (SyncOperation.CancelledException e) {
            SyncOperation.Control c = CURRENT_OPERATION.get();
            if (c != null)
                lastScanFailure = SyncOperation
                        .cancelledStatus(c, false);
            if (implicit == null)
                throw new IllegalStateException(e);
            return -1;
        } catch (IllegalStateException e) {
            if (e.getCause() instanceof
                    SyncOperation.CancelledException) {
                SyncOperation.Control c = CURRENT_OPERATION.get();
                if (c != null)
                    lastScanFailure = SyncOperation
                            .cancelledStatus(c, false);
                if (implicit == null) throw e;
                return -1;
            }
            throw e;
        } finally {
            releaseScanLock(acquired);
            endImplicitOperation(implicit);
        }
    }

    private int scanOriginalDirLocked(Set<String> reviveSourceUris,
            ScanProgressListener progress) {
        List<Uri> paths = getOriginalPaths();
        if (paths.isEmpty()) return 0;
        if (reviveSourceUris == null) reviveSourceUris = Collections.emptySet();
        ScanSession session = new ScanSession(reviveSourceUris, progress);
        try {
            session.report(true, false);
            int accessible = 0;
            for (Uri path : paths) {
                final String sourcePath = path.toString();
                try {
                    if (isTreePath(path)) {
                        collectTree(path,
                                DocumentsContract.getTreeDocumentId(path),
                                describeOriginalPath(path),
                                BookFormats.hasComicFolder(
                                        DocumentsContract.getTreeDocumentId(path)),
                                ch -> session.accept(ch, sourcePath),
                                new HashSet<>(), 0, new int[1]);
                    } else {
                        Child one = querySingleFile(path);
                        if (one != null) session.accept(one, sourcePath);
                    }
                    accessible++;
                } catch (Exception e) {
                    if (operationCancelled()) throw e;
                    // One inaccessible path must not block the rest.
                }
            }
            session.finish();
            if (accessible == 0) return -1;
            return session.changed;
        } catch (Exception e) {
            try { session.finish(); } catch (Exception ignored) {}
            if (operationCancelled()) {
                if (e instanceof RuntimeException)
                    throw (RuntimeException) e;
                throw new IllegalStateException(e);
            }
            return -1;
        }
    }

    /**
     * One incremental scan: hashes/upserts each supported file as
     * it is found and saves the library in batches. All state is
     * confined to the scanning thread (scanOriginalDir is
     * synchronized, and syncNow's internal scan re-enters it).
     */
    private class ScanSession {
        private final Set<String> reviveSourceUris;
        private final ScanProgressListener progress;
        private List<BookStore.Book> books = store.load();
        private List<SyncCore.Tombstone> tombstones =
                store.loadTombstones();
        private final Map<String, BookStore.Book> byHash = new HashMap<>();
        private final Set<String> seenDocs = new HashSet<>();
        private final Set<String> seenHashes = new HashSet<>();
        /** Hashes whose recorded uri was stale and repaired to
         *  the scanned copy; the batch merge must let the
         *  scanned uri win over the store's stale one. */
        private final Set<String> repairedHashes = new HashSet<>();
        /** Hashes whose series folder the scan corrected
         *  (stale JOJO冒險野郎 -> actual JOJO); the batch
         *  merge must let the scanned folder win, or the
         *  book stays grouped under the old series name. */
        private final Set<String> folderFixedHashes =
                new HashSet<>();
        private JSONObject cache;
        private int found = 0;
        private int processed = 0;
        private int changed = 0;
        private int pendingChanged = 0;
        private int pendingCache = 0;
        private boolean tombstonesChanged = false;
        private long lastReportAt = 0;
        private long lastFlushAt = System.currentTimeMillis();
        private long lastCacheFlushAt = lastFlushAt;

        ScanSession(Set<String> reviveSourceUris,
                    ScanProgressListener progress) {
            this.reviveSourceUris = reviveSourceUris;
            this.progress = progress;
            for (BookStore.Book b : books)
                if (!b.hash.isEmpty()) byHash.put(b.hash, b);
            try {
                cache = new JSONObject(
                        prefs.getString("localScanCache", "{}"));
            } catch (Exception e) { cache = new JSONObject(); }
        }

        void report(boolean force, boolean batchSaved) {
            if (progress == null) return;
            long now = System.currentTimeMillis();
            if (!force && !batchSaved
                    && now - lastReportAt < LocalDirs.SCAN_REPORT_MS)
                return;
            lastReportAt = now;
            try {
                progress.onScanProgress(found, processed, changed,
                        batchSaved);
            } catch (Exception ignored) {}
        }

        void accept(Child ch, String sourcePath) {
            String format = BookFormats.fromName(ch.name);
            if (format.isEmpty()) format = BookFormats.fromMime(ch.mime);
            // Old binary DOC is recognised for a clear message when
            // picked directly, but not auto-imported by scanning.
            if (format.isEmpty() || "doc".equals(format)) return;
            // System error logs (errpro_*.txt, crash-log...) in a
            // scanned folder are not books: never import them.
            if (BookFormats.isSystemLogFile(ch.name)) return;
            if (SyncCore.isDirectoryMime(ch.mime)) return;
            found++;
            beginStep("掃描原始書庫：《" + ch.name + "》");
            // Report BEFORE hashing: the first large comic must not
            // look like nothing is happening.
            report(false, false);
            String docKey = ch.uri.getAuthority() + "|" + ch.docId;
            String hash = null;
            String cacheVal = cache.optString(docKey, "");
            String[] parts = cacheVal.split("\\|");
            try {
                if (parts.length == 3 && SyncCore.isHashId(parts[0])
                        && Long.parseLong(parts[1]) == ch.size
                        && Long.parseLong(parts[2]) == ch.modified) {
                    hash = parts[0];
                }
            } catch (Exception ignored) {}
            if (hash == null) {
                try (InputStream is = openIn(ch.uri)) {
                    hash = hashStream(is);
                } catch (Exception e) {
                    if (operationCancelled())
                        throw new IllegalStateException(e);
                    // Unreadable file: skip it, don't fail the scan,
                    // and don't mark it seen — another copy of the
                    // same book may still be readable.
                    processed++;
                    report(false, maybeFlush());
                    return;
                }
                try {
                    cache.put(docKey,
                            hash + "|" + ch.size + "|" + ch.modified);
                    pendingCache++;
                } catch (Exception ignored) {}
            }
            // Series folder: subfolder name only. Loose files in
            // the added root record none and group by file name.
            String parentFolder = ch.inSubfolder
                    ? ComicSeries.usableFolderName(ch.parentName) : "";
            boolean duplicate = seenDocs.contains(docKey)
                    || seenHashes.contains(hash);
            if (duplicate) {
                // Duplicate sighting: still harvest its parent
                // folder if the kept copy has none (a file added
                // individually first, then found inside its
                // series folder).
                BookStore.Book kept = byHash.get(hash);
                if (kept != null && !parentFolder.isEmpty()
                        && !parentFolder.equals(kept.sourceFolder)) {
                    kept.sourceFolder = parentFolder;
                    folderFixedHashes.add(hash);
                    markChanged();
                }
                // Duplicate copy under a comic folder also
                // fixes the classification.
                if (kept != null && ch.comicFolder
                        && !kept.comicFolder) {
                    kept.comicFolder = true;
                    folderFixedHashes.add(hash);
                    markChanged();
                }
                // An explicitly re-added copy revives a deleted
                // book even if an ordinary sighting came first.
                SyncCore.Record probe = probe(ch, hash);
                if (SyncCore.scanTombstoneAction(tombstones, probe,
                        reviveSourceUris.contains(sourcePath))
                        != SyncCore.SCAN_REVIVE) {
                    processed++;
                    report(false, maybeFlush());
                    return;
                }
            }
            seenDocs.add(docKey);
            seenHashes.add(hash);
            upsert(ch, format, hash, parentFolder, sourcePath);
            processed++;
            report(false, maybeFlush());
        }

        private SyncCore.Record probe(Child ch, String hash) {
            SyncCore.Record probe = new SyncCore.Record();
            probe.hash = hash; probe.id = hash;
            probe.title = BookFormats.stripExtension(ch.name)
                    .replaceAll("__[0-9a-f]{12}$", "");
            probe.size = ch.size;
            return probe;
        }

        private void markChanged() {
            changed++;
            pendingChanged++;
        }

        private void upsert(Child ch, String format, String hash,
                            String parentFolder, String sourcePath) {
            // Deleted books stay deleted: the original file is
            // never touched (read-only), but a tombstone
            // suppresses scan re-import — unless the user has
            // just explicitly re-added this path.
            SyncCore.Record scanProbe = probe(ch, hash);
            int scanAction = SyncCore.scanTombstoneAction(
                    tombstones, scanProbe,
                    reviveSourceUris.contains(sourcePath));
            if (scanAction == SyncCore.SCAN_SUPPRESS) return;
            if (scanAction == SyncCore.SCAN_REVIVE) {
                store.restoreTombstone(scanProbe,
                        System.currentTimeMillis());
                tombstones = store.loadTombstones();
                tombstonesChanged = true;
            }
            BookStore.Book existing = byHash.get(hash);
            if (existing == null) {
                // v1.11: a legacy/progress record of the same book
                // (no hash yet) must be relinked, not duplicated
                // by a fresh scan record with zero progress.
                for (BookStore.Book candBook : books) {
                    if (SyncCore.sameBook(scanProbe,
                            candBook.toRecord())) {
                        existing = candBook;
                        break;
                    }
                }
            }
            String title = BookFormats.stripExtension(ch.name);
            // Strip our cloud naming suffix if the user copied a
            // downloaded file into the original library.
            title = title.replaceAll("__[0-9a-f]{12}$", "");
            if (existing == null) {
                BookStore.Book b = new BookStore.Book();
                b.id = hash;
                b.hash = hash;
                b.legacyId = BookStore.makeId(title, ch.size);
                b.title = title;
                b.format = format;
                b.size = ch.size;
                b.uri = ch.uri.toString();
                b.sourceFolder = parentFolder;
                b.comicFolder = ch.comicFolder;
                // mtime (not now) so empty progress never outranks
                // real cloud progress during merge.
                b.updatedAt = ch.modified;
                b.addedAt = System.currentTimeMillis();
                books.add(b);
                byHash.put(hash, b);
                markChanged();
            } else {
                boolean relinked = false;
                if (LocalDirs.shouldPreferOriginalCopy(
                        existing.uri, ch.uri.toString())) {
                    // The scan just proved this content exists
                    // in the original library: point the record
                    // at the user's own copy. This covers the
                    // stale-uri case (file/folder moved or
                    // renamed — Kang's JOJO冒險野郎 record) AND
                    // the downloaded-first case (book downloaded
                    // into the sync directory before the
                    // original folder was added): keeping the
                    // downloaded copy as the record's file
                    // would waste space forever and block the
                    // duplicate cleanup from freeing it. With
                    // the record on the original copy, sync
                    // sees a readable local file and never
                    // downloads this book again.
                    existing.uri = ch.uri.toString();
                    repairedHashes.add(hash);
                    relinked = true;
                }
                if (existing.hash.isEmpty()) {
                    SyncCore.Record r = existing.toRecord();
                    SyncCore.applyHash(r, hash);
                    String keepUri = existing.uri;
                    existing.applyRecord(r);
                    existing.uri = keepUri;
                    relinked = true;
                }
                // The scan is ground truth for this copy's
                // folder: backfill books added before it was
                // recorded, correct a stale folder, and clear
                // it for loose root files (older versions
                // recorded the root name, which would merge
                // every loose file into the root's series).
                // A duplicate copy inside a series folder is
                // harvested in accept() and wins over a loose
                // root sighting either way round.
                if (!parentFolder.equals(existing.sourceFolder)) {
                    existing.sourceFolder = parentFolder;
                    folderFixedHashes.add(hash);
                    relinked = true;
                }
                // Rescan is ground truth for the path hint:
                // already-imported books under comic/漫畫 move
                // to the comic shelf (and back out if the file
                // left the comic folder). Manual shelf wins
                // at display/sync time regardless.
                if (existing.comicFolder != ch.comicFolder) {
                    existing.comicFolder = ch.comicFolder;
                    folderFixedHashes.add(hash);
                    relinked = true;
                }
                byHash.put(hash, existing);
                if (relinked) markChanged();
            }
        }

        /** Batch-save when enough changed (or enough time passed);
         *  returns true when the shelf should refresh. The hash
         *  cache is persisted on its own cadence too, so an
         *  interrupted scan does not rehash large comics. */
        private boolean maybeFlush() {
            long now = System.currentTimeMillis();
            if (LocalDirs.shouldFlushScanBatch(
                    pendingChanged, now - lastFlushAt))
                return flushBooks();
            if (pendingCache >= 25
                    || (pendingCache > 0
                    && now - lastCacheFlushAt >= 5000L))
                saveCache();
            return false;
        }

        private boolean flushBooks() {
            boolean saved = false;
            if (pendingChanged > 0 || tombstonesChanged) {
                mergeWithCurrentStore();
                books.sort((a, b) ->
                        Long.compare(b.updatedAt, a.updatedAt));
                store.save(books);
                pendingChanged = 0;
                tombstonesChanged = false;
                saved = true;
            }
            lastFlushAt = System.currentTimeMillis();
            saveCache();
            return saved;
        }

        /**
         * Batch display invites using the shelf while the scan
         * runs, so a batch save must not overwrite what changed
         * meanwhile (reading progress, shelf moves, deletions,
         * books added another way) with the scan-start snapshot.
         * Current store records win; the scan only fills gaps it
         * discovered (uri / hash / source folder / addedAt), and
         * a book deleted mid-scan (effective tombstone, absent
         * from the store) is dropped instead of resurrected.
         */
        private void mergeWithCurrentStore() {
            tombstones = store.loadTombstones();
            List<BookStore.Book> current = store.load();
            Map<String, BookStore.Book> currentByKey = new HashMap<>();
            for (BookStore.Book b : current) {
                if (!b.hash.isEmpty()) currentByKey.put(b.hash, b);
                if (!b.id.isEmpty()) currentByKey.put(b.id, b);
            }
            Set<BookStore.Book> used =
                    Collections.newSetFromMap(new IdentityHashMap<>());
            List<BookStore.Book> merged = new ArrayList<>();
            for (BookStore.Book scanned : books) {
                BookStore.Book cur = !scanned.hash.isEmpty()
                        ? currentByKey.get(scanned.hash) : null;
                if (cur == null && !scanned.id.isEmpty())
                    cur = currentByKey.get(scanned.id);
                if (cur == null) {
                    for (BookStore.Book b : current) {
                        if (!used.contains(b) && SyncCore.sameBook(
                                scanned.toRecord(), b.toRecord())) {
                            cur = b;
                            break;
                        }
                    }
                }
                if (cur == null) {
                    if (SyncCore.effectiveTombstone(tombstones,
                            scanned.toRecord()) != null)
                        continue; // deleted while scanning
                    merged.add(scanned);
                    continue;
                }
                if (used.contains(cur)) continue;
                used.add(cur);
                if (cur.uri.isEmpty()
                        || repairedHashes.contains(scanned.hash))
                    cur.uri = scanned.uri;
                if (cur.hash.isEmpty() && !scanned.hash.isEmpty()) {
                    cur.hash = scanned.hash;
                    if (scanned.hash.equals(scanned.id))
                        cur.id = scanned.id;
                }
                if (cur.legacyId.isEmpty())
                    cur.legacyId = scanned.legacyId;
                if (cur.sourceFolder.isEmpty()
                        || repairedHashes.contains(scanned.hash)
                        || folderFixedHashes.contains(scanned.hash)) {
                    cur.sourceFolder = scanned.sourceFolder;
                    cur.comicFolder = scanned.comicFolder;
                }
                if (cur.addedAt == 0
                        || (scanned.addedAt > 0
                        && scanned.addedAt < cur.addedAt))
                    cur.addedAt = scanned.addedAt;
                merged.add(cur);
            }
            for (BookStore.Book b : current)
                if (!used.contains(b)) merged.add(b);
            books = merged;
            byHash.clear();
            for (BookStore.Book b : books)
                if (!b.hash.isEmpty()) byHash.put(b.hash, b);
        }

        private void saveCache() {
            if (pendingCache <= 0) return;
            prefs.edit().putString("localScanCache",
                    cache.toString()).apply();
            pendingCache = 0;
            lastCacheFlushAt = System.currentTimeMillis();
        }

        void finish() {
            flushBooks();
            report(true, false);
        }
    }

    /** One file found while walking an original-library folder. */
    private interface ChildSink {
        void accept(Child ch);
    }

    /** Recursively collect files under a tree folder (read-only),
     *  handing each file to the sink as it is found so hashing /
     *  upserting (and the shelf) progress incrementally.
     *  Visited-set + depth cap guard against provider cycles. */
    private void collectTree(Uri tree, String parentDocId,
            String parentName, boolean ancestorComicFolder,
            ChildSink sink,
            Set<String> visitedDirs, int depth,
            int[] fileCount) throws Exception {
        if (depth > 12 || fileCount[0] > 20000) return;
        if (!visitedDirs.add(parentDocId)) return;
        for (Child ch : listChildren(tree, parentDocId,
                "掃描原始書庫資料夾「"
                        + (parentName == null || parentName.isEmpty()
                                ? "原始書庫" : parentName) + "」…")) {
            checkpoint();
            heartbeat();
            if (SyncCore.isDirectoryMime(ch.mime)) {
                try {
                    collectTree(tree, ch.docId, ch.name,
                            ancestorComicFolder
                                    || BookFormats
                                            .isComicFolderName(ch.name),
                            sink,
                            visitedDirs, depth + 1, fileCount);
                } catch (Exception e) {
                    if (operationCancelled()) throw e;
                    // Unreadable subfolder: skip it, keep the rest.
                }
            } else {
                ch.parentName = parentName == null ? "" : parentName;
                ch.inSubfolder = depth > 0;
                ch.comicFolder = ancestorComicFolder
                        || BookFormats.isComicFolderName(parentName);
                fileCount[0]++;
                if (sink != null) sink.accept(ch);
            }
        }
    }

    /** Second-to-last path segment of a document id, or "" when
     *  the id is opaque / the file sits at the volume root. */
    static String parentFolderOfDocId(String docId) {
        if (docId == null) return "";
        String id = docId;
        int colon = id.indexOf(':');
        if (colon > 0 && id.indexOf('/') > colon)
            id = id.substring(colon + 1);
        int slash = id.lastIndexOf('/');
        if (slash <= 0) return "";
        String parent = id.substring(0, slash);
        int slash2 = parent.lastIndexOf('/');
        return slash2 >= 0 ? parent.substring(slash2 + 1) : parent;
    }

    /** Metadata for one individually picked book file path. */
    private Child querySingleFile(Uri uri) throws Exception {
        Child ch = new Child();
        ch.docId = docIdOf(uri);
        ch.uri = uri;
        beginStep("讀取本地書籍檔案資訊…");
        ch.name = describeOriginalPath(uri);
        checkpoint();
        ch.mime = ctx.getContentResolver().getType(uri);
        checkpoint();
        heartbeat();
        if (ch.mime == null) ch.mime = "";
        try (Cursor c = queryCancellable(uri, new String[]{
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED},
                "讀取本地書籍檔案資訊…")) {
            if (c != null && c.moveToFirst()) {
                if (!c.isNull(0) && !c.getString(0).isEmpty())
                    ch.name = c.getString(0);
                if (!c.isNull(1) && !c.getString(1).isEmpty())
                    ch.mime = c.getString(1);
                if (!c.isNull(2)) ch.size = c.getLong(2);
                if (!c.isNull(3)) ch.modified = c.getLong(3);
            }
        }
        // Parent folder name from a path-like document id
        // (primary:Comics/魁男塾/第18卷.cbz -> 魁男塾); opaque
        // provider ids yield "" and grouping falls back to title.
        // An individually picked file's parent is a real folder
        // (not an added root), so it counts as a subfolder.
        ch.parentName = parentFolderOfDocId(ch.docId);
        ch.inSubfolder = true;
        ch.comicFolder = BookFormats.comicFolderOfFilePath(ch.docId);
        // Verify readability now so a dead grant counts this path
        // inaccessible instead of silently adding nothing.
        beginStep("確認本地書籍可讀：《" + ch.name + "》");
        try (InputStream is = openIn(uri)) {
            checkpoint();
            if (is.read() < 0 && ch.size > 0)
                throw new IOException("檔案讀不到");
            checkpoint();
            heartbeat();
        }
        return ch;
    }

    // ---------- sync ----------

    /** The exact set this device writes into its own cloud
     *  progress file (漫畫完全不同步 filter applied), plus its
     *  canonical fingerprint for change detection. */
    private static class ProgressWriteSet {
        final List<BookStore.Book> books = new ArrayList<>();
        final List<SyncCore.Tombstone> tombstones = new ArrayList<>();
        final List<Annotations.Entry> annotations = new ArrayList<>();
        final List<ReadingStats.Entry> stats = new ArrayList<>();
        /** Classification-only comic stubs (v2.0): while
         *  漫畫完全不同步 is on, comic progress stays local
         *  but each held comic still leaves a hash+classification
         *  stub in this device's progress file, so other devices
         *  do not mistake its EPUB/MOBI/PDF cloud file for a
         *  book and download it. */
        final List<SyncCore.Record> shelfStubs = new ArrayList<>();
        String fingerprint = "";
        boolean isEmpty() {
            return books.isEmpty() && tombstones.isEmpty()
                    && annotations.isEmpty() && stats.isEmpty()
                    && shelfStubs.isEmpty();
        }
    }

    private ProgressWriteSet localProgressWriteSet() {
        boolean excludeComics = isComicNoSync();
        ProgressWriteSet ws = new ProgressWriteSet();
        List<SyncCore.Record> records = new ArrayList<>();
        for (BookStore.Book b : store.load()) {
            SyncCore.Record r = b.toRecord();
            records.add(r);
            if (SyncCore.isSystemLogRecord(r)) continue;
            if (!excludeComics || !SyncCore.isComicShelf(r))
                ws.books.add(b);
        }
        if (excludeComics)
            ws.shelfStubs.addAll(SyncCore.shelfStubsOf(records));
        for (SyncCore.Tombstone t : store.loadTombstones())
            if (!excludeComics || !SyncCore.isComicShelf(t))
                ws.tombstones.add(t);
        for (Annotations.Entry e : store.loadAnnotations())
            if (!excludeComics
                    || !SyncCore.isComicAnnotation(e, records))
                ws.annotations.add(e);
        // Reading stats ride along. Comic stats sync even
        // under 漫畫完全不同步 (Kang): only the seconds
        // travel, comic files/progress/bookmarks stay local.
        for (ReadingStats.Entry e : store.loadStats())
            if (!BookFormats.isSystemLogFile(e.title))
                ws.stats.add(e);
        List<SyncCore.Record> writeRecords = new ArrayList<>();
        for (BookStore.Book b : ws.books) writeRecords.add(b.toRecord());
        ws.fingerprint = SyncCore.progressStateFingerprint(
                writeRecords, ws.tombstones, ws.annotations,
                ws.stats, ws.shelfStubs);
        return ws;
    }

    private String baselineFingerprint(Uri tree) {
        if (tree == null) return "";
        if (!tree.toString().equals(
                safePrefString("lastWrittenProgressFolder")))
            return "";
        // Migration: a baseline recorded under the old
        // watermelon-progress-* name does not prove the new
        // habao-progress-* file exists yet, so force one write
        // (close-sync or full sync) under the new name.
        if (!SyncCore.progressCacheMatches(
                safePrefString("ownProgressFileName"),
                ownProgressFileName()))
            return "";
        return safePrefString("lastWrittenProgressFingerprint");
    }

    /** Remember the progress state last successfully written to
     *  this cloud folder, and where this device's progress file
     *  lives, so close-sync can skip unchanged state and write
     *  directly without listing the cloud folder. */
    private void rememberWrittenState(String fingerprint, Uri tree,
                                      String ownDocId) {
        SharedPreferences.Editor ed = prefs.edit()
                .putString("lastWrittenProgressFingerprint",
                        fingerprint == null ? "" : fingerprint)
                .putString("lastWrittenProgressFolder",
                        tree == null ? "" : tree.toString());
        if (ownDocId != null && !ownDocId.isEmpty())
            ed.putString("ownProgressDocId", ownDocId)
              .putString("ownProgressFolder",
                      tree == null ? "" : tree.toString())
              .putString("ownProgressFileName",
                      ownProgressFileName());
        // Commit, not apply: the close-sync service may be
        // killed right after a successful write, and losing
        // the baseline would only cause a harmless rewrite,
        // but losing it together with the pending-marker
        // clear could strand the marker. Once per sync, the
        // synchronous write is cheap.
        ed.commit();
    }

    /** Durable "a close-time progress write is still owed"
     *  marker. Set (committed) before the activity finishes,
     *  cleared only once no unwritten progress change remains
     *  after a progress-only or full sync. Survives process
     *  death and reboot; force-stop cancels the retry job,
     *  but the marker plus next-open full sync still retries. */
    public void markPendingCloseSync() {
        prefs.edit().putLong("pendingCloseSyncAt",
                System.currentTimeMillis()).commit();
    }

    public boolean isPendingCloseSync() {
        try {
            return prefs.getLong("pendingCloseSyncAt", 0) > 0;
        } catch (ClassCastException e) {
            return false;
        }
    }

    public void clearPendingCloseSync() {
        if (isPendingCloseSync())
            prefs.edit().remove("pendingCloseSyncAt").commit();
    }

    /** After any sync attempt, drop the pending marker when
     *  nothing remains unwritten. Never clears it while a
     *  newer local change is still owed to the cloud. */
    private void clearPendingIfSettled() {
        try {
            if (!hasPendingProgressChanges())
                clearPendingCloseSync();
        } catch (Exception ignored) {}
    }

    /** True when closing should write the progress file:
     *  progress/bookmarks/tombstones changed since the last
     *  successful cloud write. Local-only check (no cloud
     *  access, no library scan, no hashing of book files). */
    public boolean hasPendingProgressChanges() {
        Uri tree = getFolderUri();
        if (tree == null) return false;
        ProgressWriteSet ws = localProgressWriteSet();
        return SyncCore.closeSyncDecision(ws.fingerprint,
                baselineFingerprint(tree), ws.isEmpty())
                == SyncCore.CLOSE_SYNC_WRITE;
    }

    private byte[] buildProgressBytes(List<BookStore.Book> books,
            List<SyncCore.Tombstone> tombstones,
            List<Annotations.Entry> annotations,
            List<ReadingStats.Entry> stats,
            List<SyncCore.Record> shelfStubs) throws Exception {
        JSONObject out = new JSONObject();
        out.put("app", "WatermelonReader"); // kept for compatibility
        out.put("version", 2);
        out.put("exportedAt", System.currentTimeMillis());
        out.put("deviceId", getDeviceId());
        JSONArray arr = new JSONArray();
        for (BookStore.Book b : books) {
            JSONObject o = b.toJson();
            o.remove("uri"); // device-local, useless elsewhere
            o.remove("addedAt"); // device-local join time
            arr.put(o);
        }
        out.put("books", arr);
        JSONArray delArr = new JSONArray();
        for (SyncCore.Tombstone t : tombstones)
            delArr.put(BookStore.tombstoneToJson(t));
        out.put("deleted", delArr);
        JSONArray annArr = new JSONArray();
        for (Annotations.Entry e : annotations)
            annArr.put(BookStore.annotationToJson(e));
        out.put("annotations", annArr);
        // Reading stats (older versions ignore this field).
        JSONArray statArr = new JSONArray();
        if (stats != null)
            for (ReadingStats.Entry e : stats)
                statArr.put(BookStore.statToJson(e));
        out.put("stats", statArr);
        // Shelf stubs (v2.0): a separate top-level array, never
        // entries in "books", so older versions — which read
        // only books/deleted/annotations/stats — ignore them
        // entirely instead of showing/downloading a phantom book.
        JSONArray stubArr = new JSONArray();
        if (shelfStubs != null)
            for (SyncCore.Record stub : shelfStubs)
                stubArr.put(BookStore.shelfStubToJson(stub));
        out.put("shelfStubs", stubArr);
        return out.toString(2).getBytes(StandardCharsets.UTF_8);
    }

    private void writeBytes(Uri uri, byte[] bytes) throws Exception {
        writeBytes(uri, bytes, "寫入同步檔案…");
    }

    private void writeBytes(Uri uri, byte[] bytes, String stepLabel)
            throws Exception {
        try (OutputStream os = openOut(uri, "wt", stepLabel)) {
            if (os == null) throw new IOException("無法寫入同步檔案");
            checkpoint();
            os.write(bytes);
            heartbeat();
            checkpoint();
            os.flush();
            heartbeat();
            checkpoint();
        }
    }

    private void sleepCancellable(long ms, String stepLabel)
            throws Exception {
        beginStep(stepLabel);
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            checkpoint();
            Thread.currentThread().interrupt();
        }
        checkpoint();
        heartbeat();
    }

    /**
     * Write this device's progress JSON via a temp file +
     * rename, so a cancel/timeout mid-write cannot leave a
     * half-written own progress file as the only copy. The
     * temp name carries .habao-writing- and is registered for
     * next-sync cleanup before any bytes move; cleanup only
     * deletes it while its display name still carries the
     * marker, so a completed rename is never deleted. If the
     * provider cannot create/rename the temp file, falls back
     * to the previous direct write (and notes it). Old own-name
     * duplicates are deleted after a successful rename; on the
     * direct fallback every known own duplicate is rewritten,
     * matching the pre-temp behaviour.
     */
    private Uri writeProgressAtomically(Uri tree, String rootDocId,
            String ownName, byte[] bytes, List<Child> knownFiles,
            Result result, String labelPrefix) throws Exception {
        List<Child> ownFiles = new ArrayList<>();
        if (knownFiles != null) {
            for (Child ch : knownFiles)
                if (ownName.equals(ch.name)) ownFiles.add(ch);
        } else {
            for (Child ch : listChildren(tree, rootDocId,
                    labelPrefix + "列舉雲端資料夾…"))
                if (ownName.equals(ch.name)) ownFiles.add(ch);
        }
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(
                tree, rootDocId);
        Uri tempUri = null;
        try {
            String tempName = tempTransferName(ownName, ".habao-writing-");
            tempUri = createDocumentCancellable(parent,
                    "application/json", tempName,
                    labelPrefix + "建立雲端進度暫存檔…");
            if (tempUri == null)
                throw new IOException("無法建立雲端進度暫存檔");
            registerPendingCleanup(tempUri);
            writeBytes(tempUri, bytes,
                    labelPrefix + "寫入雲端進度暫存檔…");
            beginStep(labelPrefix + "驗證雲端進度暫存檔…");
            String back = readAll(tempUri);
            if (!back.equals(new String(bytes,
                    StandardCharsets.UTF_8)))
                throw new IOException("雲端進度暫存檔驗證不一致");
            Uri renamed = renameDocumentCancellable(tempUri, ownName,
                    labelPrefix + "完成雲端進度檔寫入…");
            if (renamed == null)
                throw new IOException("雲端不支援改名完成進度檔");
            clearPendingCleanup(tempUri);
            tempUri = null;
            for (Child old : ownFiles) {
                if (old.uri.equals(renamed)) continue;
                try {
                    if (!deleteDocumentCancellable(old.uri,
                            labelPrefix + "刪除舊的本裝置進度檔副本…"))
                        result.note = appendNote(result.note,
                                "舊的本裝置進度檔副本刪除失敗，"
                                + "下次同步再清理");
                } catch (Exception e) {
                    if (operationCancelled()) throw e;
                    result.note = appendNote(result.note,
                            "舊的本裝置進度檔副本刪除失敗（"
                            + e.getMessage() + "），下次同步再清理");
                }
            }
            return renamed;
        } catch (Exception e) {
            if (operationCancelled()) throw e;
            result.note = appendNote(result.note,
                    "雲端進度檔暫存寫入未完成（" + e.getMessage()
                    + "），改用直接寫入");
            if (tempUri != null) {
                try {
                    if (deleteDocumentCancellable(tempUri,
                            labelPrefix + "清理雲端進度暫存檔…"))
                        clearPendingCleanup(tempUri);
                } catch (Exception cleanup) {
                    if (operationCancelled()) throw cleanup;
                    // Pending-cleanup marker stays; next sync retries.
                }
            }
        }
        // Direct fallback (previous behaviour).
        if (!ownFiles.isEmpty()) {
            Uri first = ownFiles.get(0).uri;
            writeBytes(first, bytes, labelPrefix + "寫入雲端進度檔…");
            for (int i = 1; i < ownFiles.size(); i++) {
                try {
                    writeBytes(ownFiles.get(i).uri, bytes,
                            labelPrefix + "寫入雲端進度檔副本…");
                } catch (Exception e) {
                    if (operationCancelled()) throw e;
                    result.note = appendNote(result.note,
                            "同名進度檔副本（指紋 "
                            + fingerprint(ownFiles.get(i).docId)
                            + "）寫入失敗：" + e.getMessage());
                }
            }
            return first;
        }
        Uri created = createDocumentCancellable(parent,
                "application/json", ownName,
                labelPrefix + "建立雲端進度檔…");
        if (created == null)
            throw new IOException("無法在同步資料夾建立檔案");
        writeBytes(created, bytes, labelPrefix + "寫入雲端進度檔…");
        return created;
    }

    /**
     * Incremental close-sync (Kang: closing took too long
     * because it ran the FULL sync). Only this device's own
     * progress file is written, and only when progress /
     * bookmarks / highlights / deletions changed since the
     * last successful cloud write. Skipped entirely: original
     * library scan, per-book file open/hash checks, cloud
     * books/ listing, reading other devices' progress files,
     * book upload/download, cloud-file deletion, write-back
     * read-verify and listing confirmation (with their
     * sleeps). The full sync on next open / manual sync does
     * all of that. Writing only our own per-device file is
     * safe without reading the cloud first: other devices
     * merge by newest updatedAt / annotation UUID, so a
     * stale record here cannot overwrite their newer one.
     * Blocking; call from a background thread.
     */
    public Result syncProgressOnly() {
        return syncProgressOnly(newSyncHandle("關閉進度同步"));
    }

    public Result syncProgressOnly(SyncHandle handle) {
        Result result = new Result();
        executeSyncOperation(handle, null, false, false, result,
                () -> syncProgressOnlyLocked(result));
        if (!result.cancelled && !result.timedOut
                && !result.busy && !result.abandoned)
            clearPendingIfSettled();
        return result;
    }

    private void syncProgressOnlyLocked(Result result)
            throws Exception {
        long startedAt = System.currentTimeMillis();
        Uri tree = getFolderUri();
        if (tree == null) {
            result.status = "尚未選擇同步資料夾";
            result.ok = true;
            return;
        }
        try {
            ProgressWriteSet ws = localProgressWriteSet();
            result.localBooks = ws.books.size();
            if (SyncCore.closeSyncDecision(ws.fingerprint,
                    baselineFingerprint(tree), ws.isEmpty())
                    != SyncCore.CLOSE_SYNC_WRITE) {
                result.ok = true;
                result.status = "關閉同步：進度無變更，未連雲端";
                result.note = "elapsedMs="
                        + (System.currentTimeMillis() - startedAt);
                return;
            }
            beginStep("關閉同步：準備本裝置進度檔…");
            byte[] bytes = buildProgressBytes(
                    ws.books, ws.tombstones, ws.annotations,
                    ws.stats, ws.shelfStubs);
            String ownName = ownProgressFileName();
            String rootDocId =
                    DocumentsContract.getTreeDocumentId(tree);
            // Cached own-file identity avoids a root listing on
            // the common path; the temp+rename write still
            // happens in the same folder. Only trust the cache
            // under the current habao-progress-* name.
            List<Child> knownFiles = null;
            String cachedDocId = safePrefString("ownProgressDocId");
            if (!cachedDocId.isEmpty() && tree.toString().equals(
                    safePrefString("ownProgressFolder"))
                    && SyncCore.progressCacheMatches(
                            safePrefString("ownProgressFileName"),
                            ownName)) {
                Child cached = new Child();
                cached.docId = cachedDocId;
                cached.name = ownName;
                cached.uri = DocumentsContract
                        .buildDocumentUriUsingTree(tree, cachedDocId);
                knownFiles = new ArrayList<>();
                knownFiles.add(cached);
            }
            Uri writtenUri = writeProgressAtomically(tree, rootDocId,
                    ownName, bytes, knownFiles, result, "關閉同步：");
            String docId = "";
            try {
                docId = DocumentsContract.getDocumentId(writtenUri);
            } catch (Exception ignored) {}
            rememberWrittenState(ws.fingerprint, tree, docId);
            String time = new SimpleDateFormat("MM/dd HH:mm",
                    Locale.TAIWAN).format(new Date());
            result.ok = true;
            result.status = "已同步進度 " + time
                    + "（關閉增量同步：只寫本裝置進度檔 "
                    + bytes.length + " bytes，書檔上傳／下載與"
                    + "完整合併留待開啟或手動同步）";
            result.note = "elapsedMs="
                    + (System.currentTimeMillis() - startedAt);
            prefs.edit().putLong("lastSyncTime",
                    System.currentTimeMillis()).apply();
            setStatus(result.status);
            return;
        } catch (Exception e) {
            if (operationCancelled()) throw e;
            result.status = "關閉增量同步失敗：" + e.getMessage()
                    + "（本機進度已保存，下次開啟完整同步會再寫）";
            result.note = "elapsedMs="
                    + (System.currentTimeMillis() - startedAt);
            setStatus(result.status);
            return;
        }
    }

    /** Blocking; call from a background thread. Serialized
     *  process-wide with the close-sync service/job so a
     *  reopened app's full sync and a still-running background
     *  progress write cannot interleave. A settled full sync
     *  also clears any pending close-sync marker (next-open
     * retry path). */
    public Result syncNow(ProgressListener progress) {
        return syncNow(newSyncHandle("同步"), progress);
    }

    public Result syncNow(SyncHandle handle,
                          ProgressListener progress) {
        Result result = new Result();
        executeSyncOperation(handle, progress, true, true, result,
                () -> syncNowLocked(progress, result));
        if (!result.cancelled && !result.timedOut
                && !result.busy && !result.abandoned)
            clearPendingIfSettled();
        return result;
    }

    private void syncNowLocked(ProgressListener progress,
                               Result result) throws Exception {
        final boolean excludeComics = isComicNoSync();
        final boolean streamingMode = isStreamingMode();
        Uri tree = getFolderUri();
        if (tree == null) {
            result.status = "尚未選擇同步資料夾";
            setStatus(result.status);
            return;
        }
        try {
            stage(progress, 3, "清理上次未完成的傳輸暫存檔…");
            cleanupPendingTransfers(result);
            stage(progress, 5, "連接雲端資料夾…");
            String rootDocId = DocumentsContract.getTreeDocumentId(tree);
            final String ownName = ownProgressFileName();
            if (queryDisplayName(DocumentsContract
                    .buildDocumentUriUsingTree(tree, rootDocId),
                    "連接雲端資料夾…") == null)
                throw new IOException("無法存取雲端資料夾（請確認雲端 App "
                        + "已登入、資料夾權限仍有效），已中止同步（未寫回雲端）");
            List<Child> rootChildren;
            try {
                rootChildren = listChildren(tree, rootDocId,
                        "列舉雲端同步資料夾…");
            } catch (Exception e) {
                if (operationCancelled()) throw e;
                throw new IOException("列舉雲端資料夾失敗：" + e.getMessage()
                        + "（請確認雲端 App 已登入、資料夾權限仍有效）");
            }
            // Providers may allow duplicate names (Google Drive does):
            // collect ALL progress files and ALL books/ folders instead
            // of assuming at most one of each. Folder detection must
            // not rely on the Android directory MIME type alone —
            // Google Drive reports application/vnd.google-apps.folder,
            // which v1.6 missed, so device B never saw the cloud books.
            List<Child> progressFiles = new ArrayList<>();
            List<Child> booksDirs = new ArrayList<>();
            for (Child ch : rootChildren) {
                if (SyncCore.isProgressFileName(ch.name)) progressFiles.add(ch);
                // "books (1)" etc. count too: when two devices
                // created books/ at the same time the provider
                // renamed one copy, and its books must still be
                // read (merged below), not treated as missing.
                if (SyncCore.isBooksDirName(ch.name)
                        && (SyncCore.isDirectoryMime(ch.mime)
                        || ch.mime == null || ch.mime.isEmpty()))
                    booksDirs.add(ch);
            }
            // Uploads go to the exact "books" folder when present,
            // else the lowest-numbered duplicate — never create
            // another folder while any books folder exists.
            booksDirs.sort((a, b) -> Integer.compare(
                    SyncCore.booksDirRank(a.name),
                    SyncCore.booksDirRank(b.name)));
            // Duplicates are auto-consolidated after the cloud
            // listing below (consolidateBooksDirs).
            result.cloudRootEntries = rootChildren.size();
            result.cloudProgressFiles = progressFiles.size();
            String folderName = getFolderDisplayName(tree);
            checkpoint();
            result.syncFolderName = folderName == null ? "" : folderName;
            result.syncFolderFingerprint = fingerprint(
                    tree.getAuthority() + "|" + rootDocId);
            result.safAuthority = String.valueOf(tree.getAuthority());
            result.safTreeType = DocumentsContract.isTreeUri(tree)
                    ? "tree" : "document";
            result.safRootDocIdMasked = SyncCore.maskId(rootDocId);
            String rootDriveDoc = SyncCore.driveDocIdPart(rootDocId);
            result.safRootDriveDocMasked = rootDriveDoc == null
                    ? "無 doc= 部分" : SyncCore.maskId(rootDriveDoc);
            result.ownProgressFile = ownProgressFileName();
            for (Child pf : progressFiles) {
                String pfDriveDoc = SyncCore.driveDocIdPart(pf.docId);
                result.progressFileDetails.add(pf.name + "（指紋 "
                        + fingerprint(pf.docId) + "、docId "
                        + SyncCore.maskId(pf.docId)
                        + (pfDriveDoc == null ? ""
                                : "、doc=" + SyncCore.maskId(pfDriveDoc))
                        + "、修改 "
                        + (pf.modified > 0 ? new SimpleDateFormat(
                                "MM/dd HH:mm:ss", Locale.TAIWAN)
                                .format(new Date(pf.modified)) : "未知")
                        + "、" + pf.size + " bytes）");
            }

            stage(progress, 12, "掃描原始書庫路徑…");
            int scanned = scanOriginalDir(Collections.emptySet(),
                    (found, processed, changed, batchSaved) ->
                            stage(progress, 12,
                                    "掃描原始書庫路徑…已找到 " + found
                                    + " 本（已處理 " + processed
                                    + " 本）"));
            if (scanned < 0)
                result.note = appendNote(result.note,
                        "原始書庫路徑無法存取，請重新選擇"
                        + "（掃描與上傳可能略過；下載不受影響，"
                        + "仍存入本地同步目錄）");

            // Local books: fill in content hashes (migration + identity)
            // and verify the local file really is still readable — a
            // stale URI must not masquerade as "already on this device"
            // and block the download.
            List<BookStore.Book> localBooks = store.load();
            Map<String, BookStore.Book> localByMatchKey = new HashMap<>();
            List<SyncCore.Record> localRecords = new ArrayList<>();
            int hashNeeded = 0, hashDone = 0;
            for (BookStore.Book b : localBooks)
                if (b.hash.isEmpty() && !b.uri.isEmpty()) hashNeeded++;
            for (BookStore.Book b : localBooks) {
                SyncCore.Record r = b.toRecord();
                if (r.hasLocalFile) {
                    boolean readable = false;
                    beginStep("確認本機書籍可讀：《" + b.title + "》");
                    try (InputStream is = openIn(Uri.parse(b.uri))) {
                        checkpoint();
                        readable = is.read() >= 0 || b.size == 0;
                        checkpoint();
                        heartbeat();
                    } catch (Exception e) {
                        if (operationCancelled()) throw e;
                    }
                    if (!readable) {
                        r.hasLocalFile = false;
                        result.localUnreadable++;
                    }
                }
                if (r.hash.isEmpty() && r.hasLocalFile) {
                    hashDone++;
                    stage(progress, 15, "計算書籍雜湊 " + hashDone + "/"
                            + hashNeeded + "《" + b.title + "》…");
                    try (InputStream is = openIn(Uri.parse(b.uri))) {
                        String hash = hashStream(is);
                        SyncCore.applyHash(r, hash);
                        b.applyRecord(r);
                    } catch (Exception e) {
                        if (operationCancelled()) throw e;
                        r.localUnreadable = true;
                        result.skippedTitles.add(b.title
                                + "（雜湊計算失敗，檔案讀不到："
                                + e.getMessage() + "）");
                    }
                }
                localRecords.add(r);
                // Index by every identity key; when duplicate records
                // of one book exist, prefer the one with a usable
                // local file so merged books keep their uri (v1.10).
                indexLocal(localByMatchKey, r.matchKey(), b);
                indexLocal(localByMatchKey,
                        "l:" + r.effectiveLegacyId(), b);
                if (!r.hash.isEmpty())
                    indexLocal(localByMatchKey, "h:" + r.hash, b);
            }
            result.localBooks = SyncCore.dedupe(localRecords).size();
            // Persist hash migration immediately so progress survives
            // even if a later transfer fails.
            store.save(localBooks);

            stage(progress, 20, "讀取雲端清單…");
            // Fingerprint of the cloud progress state as first read.
            // Before writing back we re-read and compare: if another
            // device synced in between, merging against the stale
            // snapshot and writing it back would erase that device's
            // new progress (lost update — Kang 12:40, A and B synced
            // 3 seconds apart and B's write-back clobbered A's).
            String progressFingerprint = progressFingerprint(progressFiles);
            List<SyncCore.Record> remoteRecords = new ArrayList<>();
            List<SyncCore.Tombstone> remoteTombstones = new ArrayList<>();
            List<Annotations.Entry> remoteAnnotations = new ArrayList<>();
            List<ReadingStats.Entry> remoteStats = new ArrayList<>();
            // Classification-only comic stubs (v2.0), kept apart
            // from remoteRecords: they are not cloud books (the
            // anti-shrink count must not include them) and must
            // never be shown/downloaded on their own; plan()
            // merges them into their book's group for shelf
            // classification only.
            List<SyncCore.Record> remoteStubs = new ArrayList<>();
            Child progressFile = null;
            String cloudContentFingerprint = "";
            if (!progressFiles.isEmpty()) {
                // Newest progress file wins for writing; records from
                // every duplicate are merged (newest per book) so a
                // duplicate created by an older version cannot hide
                // books from this device.
                progressFiles.sort((a, b) ->
                        Long.compare(b.modified, a.modified));
                // v1.13: we only ever write our OWN device file;
                // legacy/other-device files are read-only inputs.
                for (Child pf : progressFiles)
                    if (ownName.equals(pf.name)) { progressFile = pf; break; }
                // v1.11: do NOT pre-filter duplicate JSON copies by
                // matchKey keeping only the newest updatedAt — a
                // polluted newer zero-progress copy would discard the
                // real progress in the older copy before dedupe's
                // zero/near-zero guard ever sees it. Feed every
                // record to dedupe instead.
                List<SyncCore.Record> allRemote = new ArrayList<>();
                long newestExportedAt = 0;
                long newestProgressModified = 0;
                List<String> rawContents = new ArrayList<>();
                for (Child pf : progressFiles) {
                    try {
                        beginStep("讀取雲端進度檔「" + pf.name + "」…");
                        String json = readAll(pf.uri);
                        rawContents.add(pf.name + "\n" + json);
                        newestProgressModified = Math.max(
                                newestProgressModified, pf.modified);
                        if (json.trim().isEmpty()) continue;
                        JSONObject root = new JSONObject(json);
                        // exportedAt = when the writing device last
                        // wrote this JSON. Comparing it across
                        // devices tells whether B read A's latest
                        // write or a stale copy (v1.12).
                        newestExportedAt = Math.max(newestExportedAt,
                                root.optLong("exportedAt"));
                        JSONArray del = root.optJSONArray("deleted");
                        if (del != null)
                            for (int i = 0; i < del.length(); i++)
                                remoteTombstones.add(BookStore
                                        .tombstoneFromJson(
                                                del.getJSONObject(i)));
                        remoteAnnotations.addAll(annotationsOf(root));
                        remoteStats.addAll(statsOf(root));
                        remoteStubs.addAll(shelfStubsOf(root));
                        JSONArray arr = root.optJSONArray("books");
                        if (arr == null) continue;
                        for (int i = 0; i < arr.length(); i++)
                            allRemote.add(BookStore.Book
                                    .fromJson(arr.getJSONObject(i))
                                    .toRecord());
                    } catch (Exception e) {
                        if (operationCancelled()) throw e;
                        if (ownName.equals(pf.name)) {
                            // Our own file only: a half-written or
                            // corrupt copy (e.g. cancelled direct
                            // write by an older version) is safe to
                            // ignore and rewrite below — local state
                            // is the source for our own records, and
                            // other devices' files are still read.
                            result.note = appendNote(result.note,
                                    "本裝置雲端進度檔損壞或上次寫入未完成，"
                                    + "已略過並將重寫（其他裝置進度不受影響）");
                            continue;
                        }
                        // Abort: treating a failed read as "cloud is
                        // empty" and writing back would overwrite the
                        // other device's progress JSON.
                        throw new IOException("雲端進度檔讀取/解析失敗，已中止同步"
                                + "（未寫回雲端）：" + e.getMessage());
                    }
                }
                // v1.10: converge identity variants of the same book
                // (hash / legacy / cloud-file records) before counting,
                // so diagnostics are stable across syncs.
                remoteRecords.addAll(SyncCore.dedupe(allRemote));
                remoteStubs = SyncCore.dedupe(remoteStubs);
                Collections.sort(rawContents);
                cloudContentFingerprint = SyncCore.sha256Hex(
                        String.join("\n--\n", rawContents)
                                .getBytes(StandardCharsets.UTF_8));
                if (SyncCore.looksLikeStaleCache(newestProgressModified,
                        getLastSyncTime(), cloudContentFingerprint,
                        prefs.getString("lastProgressContentFingerprint",
                                "")))
                    result.note = appendNote(result.note,
                            "警告：雲端進度檔修改時間早於本機上次同步"
                            + "且內容未變，可能讀到雲端 App 的快取清單，"
                            + "其他裝置的新進度可能尚未顯示，"
                            + "請稍後再同步一次");
                if (newestExportedAt > 0)
                    result.note = appendNote(result.note,
                            "雲端進度檔最後寫入 "
                            + new SimpleDateFormat("MM/dd HH:mm:ss",
                                    Locale.TAIWAN)
                                    .format(new Date(newestExportedAt)));
                if (progressFiles.size() > 1)
                    result.note = appendNote(result.note,
                            "雲端有 " + progressFiles.size()
                            + " 個進度檔（各裝置獨立檔＋舊單檔），"
                            + "已全部合併讀取");
            }
            result.cloudBooks = remoteRecords.size();

            // Cloud book-file listing: every books/ folder (duplicates
            // included) plus root fallback files with the books__ prefix.
            Map<String, Child> cloudFileByName = new LinkedHashMap<>();
            Map<String, List<Child>> cloudFilesAll = new LinkedHashMap<>();
            for (Child dir : booksDirs) {
                try {
                    for (Child ch : listChildren(tree, dir.docId,
                            "列舉雲端 books/ 資料夾…")) {
                        ch.parentDocId = dir.docId;
                        cloudFileByName.put(ch.name, ch);
                        cloudFilesAll.computeIfAbsent(ch.name,
                                k -> new ArrayList<>()).add(ch);
                    }
                } catch (Exception e) {
                    if (operationCancelled()) throw e;
                    result.note = appendNote(result.note,
                            "列舉雲端 books/ 資料夾失敗：" + e.getMessage());
                }
            }
            // Auto-merge duplicate books folders (books (1) etc.)
            // into the canonical one before planning transfers,
            // so downloads/uploads below use post-move locations.
            // Failures keep files in place; merged reading above
            // already covers them either way.
            consolidateBooksDirs(tree, booksDirs, cloudFileByName,
                    cloudFilesAll, progress, result);
            // Same-name duplicates INSIDE one books/ folder
            // (Kang 2026-12-15: every book twice under the
            // identical name). Folder merging above never
            // touched these; clean them before planning so
            // downloads/uploads see one copy per name.
            dedupeCloudBookFiles(booksDirs, cloudFileByName,
                    cloudFilesAll, progress, result);
            // 漫畫完全不同步 cleanup (Kang 2026-12-15): remove
            // comic files mistakenly synced into books/ earlier.
            // Narrow rule in SyncCore.planCloudComicCleanup —
            // only original-library comics identified by
            // hash+size; unknown/downloaded-only cloud comics,
            // book-shelf books and progress files are untouched.
            if (excludeComics)
                cleanupCloudComics(localBooks, localRecords,
                        cloudFileByName, cloudFilesAll,
                        progress, result);
            for (Child ch : rootChildren)
                if (ch.name.startsWith(FALLBACK_PREFIX)) {
                    String bare = ch.name.substring(
                            FALLBACK_PREFIX.length());
                    ch.parentDocId = rootDocId;
                    cloudFileByName.put(bare, ch);
                    cloudFilesAll.computeIfAbsent(bare,
                            k -> new ArrayList<>()).add(ch);
                }
            List<String> cloudNames = new ArrayList<>(cloudFileByName.keySet());
            result.cloudFiles = cloudNames.size();

            // Reading stats first: orphan classification below
            // reads them. Union merge, same device+date+book
            // keeps max seconds (no double count). Comic stats
            // import even under 漫畫完全不同步 (Kang).
            List<ReadingStats.Entry> allStats =
                    new ArrayList<>(store.loadStats());
            allStats.addAll(remoteStats);
            List<ReadingStats.Entry> mergedStats =
                    ReadingStats.merge(allStats);
            mergedStats.removeIf(e ->
                    BookFormats.isSystemLogFile(e.title));

            // Cloud files with no progress-JSON entry (upload wrote the
            // file but not the JSON, JSON lost, ...) must still download.
            // Under 漫畫完全不同步 a leftover EPUB/MOBI/PDF comic
            // file is exactly such an orphan with no classification
            // in any progress record; merged stats (which sync even
            // for comics) restore its shelf by hash prefix, and a
            // shelf stub from a device holding the comic classifies
            // it in plan() even when it was never read. Stubs in
            // `known` do not account for the file (orphanRecords
            // skips them), so the orphan is still synthesised and
            // grouped with its stub.
            List<SyncCore.Record> known = new ArrayList<>(localRecords);
            known.addAll(remoteRecords);
            known.addAll(remoteStubs);
            List<SyncCore.Record> orphans = SyncCore.orphanRecords(
                    cloudNames, known, mergedStats);
            for (SyncCore.Record orphan : orphans) {
                Child cloud = cloudFileByName.get(orphan.cloudFile);
                if (cloud != null) {
                    orphan.size = cloud.size;
                    orphan.updatedAt = cloud.modified;
                }
                remoteRecords.add(orphan);
            }
            result.cloudOrphans = orphans.size();

            // Deletion tombstones: local + every device's progress
            // file, merged by time. Effective tombstones remove the
            // book from the merged library and delete its cloud
            // file below; stale records/files cannot resurrect it.
            List<SyncCore.Tombstone> allTombstones =
                    new ArrayList<>(store.loadTombstones());
            // 漫畫完全不同步: remote comic tombstones are not
            // imported either — saving them locally would let
            // scan/upsert suppression delete local comics
            // indirectly. Local comic tombstones are kept (they
            // just never leave this device while the switch is on).
            for (SyncCore.Tombstone t : remoteTombstones)
                if (!excludeComics
                        || !SyncCore.isComicShelf(t, known))
                    allTombstones.add(t);
            List<SyncCore.Tombstone> mergedTombstones =
                    SyncCore.mergeTombstones(allTombstones);
            // Bookmarks/highlights: union merge by UUID with
            // deletion tombstones (v1.21). Local + every device
            // file; written back in our own file below.
            List<Annotations.Entry> allAnnotations =
                    new ArrayList<>(store.loadAnnotations());
            for (Annotations.Entry e : remoteAnnotations)
                if (!excludeComics || !SyncCore.isComicAnnotation(
                        e, known))
                    allAnnotations.add(e);
            List<Annotations.Entry> mergedAnnotations =
                    Annotations.merge(allAnnotations);
            List<SyncCore.Record> remoteForPlan =
                    new ArrayList<>(remoteRecords);
            remoteForPlan.addAll(remoteStubs);
            SyncCore.Plan plan = SyncCore.plan(
                    localRecords, remoteForPlan, cloudNames,
                    mergedTombstones, excludeComics,
                    streamingMode);
            result.excludedComics = plan.excludedComics;
            result.streamingDeferred =
                    plan.streamingDeferred.size();
            if (streamingMode)
                result.note = appendNote(result.note,
                        "串流模式已開啟：雲端書 "
                        + plan.streamingDeferred.size()
                        + " 本未下載（書櫃照常顯示，點開才抓到"
                        + "暫存閱讀，關閉後清除）；進度／書籤／"
                        + "畫線／統計照常同步，本機新書照常上傳");
            if (excludeComics)
                result.note = appendNote(result.note,
                        "漫畫完全不同步已開啟：漫畫櫃 "
                        + plan.excludedComics
                        + " 本未同步（進度不上傳、不下載、刪除不傳；"
                        + "只寫分類存根讓其他裝置認得是漫畫，"
                        + "閱讀統計時間仍同步）；"
                        + "雲端舊漫畫只清理能確認是本機原始書庫"
                        + "漫畫的書檔，其他保留");
            result.deleted = plan.deletedTitles.size();
            result.deletedTitles.addAll(plan.deletedTitles);
            result.progressUpdated = plan.progressUpdated;
            result.progressUpdatedTitles.addAll(plan.progressUpdatedTitles);
            result.progressNotApplied.addAll(plan.progressNotApplied);
            result.progressDecisions.addAll(plan.progressDecisions);
            result.plannedUploads = plan.uploads.size();
            result.plannedDownloads = plan.downloads.size();
            for (SyncCore.Record r : plan.noCloudFile)
                result.downloadFailures.add("《" + r.title
                        + "》雲端只有紀錄、沒有書檔"
                        + "（請在有這本書的裝置同步上傳，"
                        + "或確認兩台選的是同一個雲端資料夾）");
            if (excludeComics)
                for (BookStore.Book b : localBooks)
                    if (b.uri.isEmpty()
                            && SyncCore.isComicShelf(b.toRecord()))
                        result.downloadFailures.add("《" + b.title
                                + "》漫畫完全不同步開啟中，"
                                + "未下載（點這本書可單本下載）");
            for (SyncCore.Record s : plan.skipped) {
                boolean alreadyNamed = false;
                for (String t : result.skippedTitles)
                    if (t.startsWith(s.title + "（")) alreadyNamed = true;
                if (!alreadyNamed)
                    result.skippedTitles.add(s.title + "（本機檔案無法讀取）");
            }

            // Delete tombstoned books' cloud files (all duplicate
            // copies). Failure is reported and retried next sync —
            // the tombstone persists, so the book cannot come back
            // meanwhile.
            for (String name : plan.cloudFilesToDelete) {
                List<Child> copies = cloudFilesAll.get(name);
                if (copies == null) continue;
                for (Child copy : copies) {
                    try {
                        if (!deleteDocumentCancellable(copy.uri,
                                "刪除雲端已移除書籍《" + name + "》…"))
                            throw new IOException("provider 拒絕刪除");
                    } catch (Exception e) {
                        if (operationCancelled()) throw e;
                        result.deleteFailed++;
                        result.skippedTitles.add(name
                                + "（雲端書檔刪除失敗，下次同步重試："
                                + e.getMessage() + "）");
                    }
                }
            }
            if (result.deleted > 0)
                stage(progress, 23, "刪除雲端已移除書籍 "
                        + result.deleted + " 本…");

            // Ensure upload target: existing books/ folder if any
            // (exact "books" preferred, else a "books (1)"-style
            // duplicate — shared, never a new folder beside it),
            // else create it; root+prefix fallback if creation
            // fails. The root listing above may be minutes old by
            // now (scan + hashing), and the other device may have
            // created books/ meanwhile — that race is exactly how
            // "books" + "books (1)" happened. So re-list the root
            // immediately before creating and adopt any books
            // folder that has appeared instead of creating another.
            Child booksDir = booksDirs.isEmpty() ? null : booksDirs.get(0);
            boolean useSubfolder = booksDir != null;
            if (!plan.uploads.isEmpty() && booksDir == null) {
                try {
                    for (Child ch : listChildren(tree, rootDocId,
                            "建立前再次確認雲端 books/ 資料夾…"))
                        if (SyncCore.isBooksDirName(ch.name)
                                && (SyncCore.isDirectoryMime(ch.mime)
                                || ch.mime == null
                                || ch.mime.isEmpty()))
                            booksDirs.add(ch);
                } catch (Exception e) {
                    if (operationCancelled()) throw e;
                    // Re-check failed: creating may duplicate, but
                    // duplicates are merged on read from now on,
                    // and blocking uploads on a listing hiccup is
                    // worse. Fall through to create.
                }
                if (!booksDirs.isEmpty()) {
                    booksDirs.sort((a, b) -> Integer.compare(
                            SyncCore.booksDirRank(a.name),
                            SyncCore.booksDirRank(b.name)));
                    booksDir = booksDirs.get(0);
                    useSubfolder = true;
                    // The folder appeared after the plan was made:
                    // drop uploads the other device already put
                    // there, instead of uploading a second copy.
                    try {
                        List<String> present = new ArrayList<>();
                        for (Child dir : booksDirs)
                            for (Child f : listChildren(tree,
                                    dir.docId,
                                    "確認雲端 books/ 已有書籍…"))
                                present.add(f.name);
                        int before = plan.uploads.size();
                        plan.uploads.removeIf(r ->
                                SyncCore.findCloudFile(r, present)
                                        != null);
                        if (plan.uploads.size() < before)
                            result.plannedUploads =
                                    plan.uploads.size();
                    } catch (Exception e) {
                        if (operationCancelled()) throw e;
                    }
                }
            }
            if (!plan.uploads.isEmpty() && booksDir == null) {
                try {
                    Uri parent = DocumentsContract.buildDocumentUriUsingTree(
                            tree, rootDocId);
                    Uri created = createDocumentCancellable(parent,
                            DocumentsContract.Document.MIME_TYPE_DIR,
                            BOOKS_DIR, "建立雲端 books/ 資料夾…");
                    if (created != null) {
                        booksDir = new Child();
                        booksDir.docId = DocumentsContract.getDocumentId(created);
                        booksDir.uri = DocumentsContract
                                .buildDocumentUriUsingTree(tree, booksDir.docId);
                        // Adopt the provider's actual name: if the
                        // other device won the race anyway, this
                        // folder may really be "books (1)".
                        String actual = queryDisplayName(created,
                                "確認雲端 books/ 資料夾名稱…");
                        booksDir.name = actual == null
                                || actual.isEmpty()
                                ? BOOKS_DIR : actual;
                        booksDirs.add(booksDir);
                        useSubfolder = true;
                    }
                } catch (Exception e) {
                    if (operationCancelled()) throw e;
                }
                if (!useSubfolder)
                    result.note = appendNote(result.note,
                            "雲端不支援建立 " + BOOKS_DIR
                            + "/ 子資料夾，書籍改存同步資料夾根目錄"
                            + "（檔名加 " + FALLBACK_PREFIX + " 前綴）");
            }

            // Re-list the cloud immediately before uploading and
            // drop uploads already present (Kang 2026-12-15:
            // every book twice under the identical name). The
            // plan was made from the sync-start listing, which
            // can be minutes old (scan + hashing) and may have
            // missed the other device's upload — or this
            // device's earlier unconfirmed one — through Drive
            // SAF propagation delay. Drive allows same-name
            // files, so re-uploading creates a second copy
            // instead of replacing. A failed re-list keeps the
            // plan as-is; dedupeCloudBookFiles next sync is the
            // backstop.
            if (!plan.uploads.isEmpty()) {
                try {
                    List<String> present = new ArrayList<>();
                    for (Child dir : booksDirs)
                        for (Child f : listChildren(tree, dir.docId,
                                "上傳前再次確認雲端已有書籍…")) {
                            f.parentDocId = dir.docId;
                            present.add(f.name);
                            cloudFileByName.put(f.name, f);
                            if (!cloudNames.contains(f.name))
                                cloudNames.add(f.name);
                            List<Child> copies = cloudFilesAll
                                    .computeIfAbsent(f.name,
                                            k -> new ArrayList<>());
                            boolean alreadyKnown = false;
                            for (Child c : copies)
                                if (c.docId.equals(f.docId))
                                    alreadyKnown = true;
                            if (!alreadyKnown) copies.add(f);
                        }
                    for (Child ch : listChildren(tree, rootDocId,
                            "上傳前再次確認雲端已有書籍…"))
                        if (ch.name.startsWith(FALLBACK_PREFIX))
                            present.add(ch.name.substring(
                                    FALLBACK_PREFIX.length()));
                    int before = plan.uploads.size();
                    plan.uploads.removeIf(r ->
                            SyncCore.findCloudFile(r, present) != null);
                    if (plan.uploads.size() < before) {
                        result.plannedUploads = plan.uploads.size();
                        result.note = appendNote(result.note,
                                "雲端已有 " + (before - plan.uploads.size())
                                + " 本書，跳過重複上傳");
                    }
                } catch (Exception e) {
                    if (operationCancelled()) throw e;
                }
            }

            // Uploads, verified afterwards by ONE re-listing of the
            // cloud folders after the last upload (batch confirm
            // below): an upload only counts when the file is
            // actually visible in that listing. Confirming after
            // every book re-listed all books/ folders + root each
            // time and dominated sync time with many books; the
            // batch listing also gives earlier uploads the whole
            // remaining upload time to propagate. A book still not
            // visible is 未確認 (not failed): reported below, sync
            // counts as not fully successful, and the next sync's
            // pre-upload re-list drops it once visible instead of
            // uploading a second copy.
            List<SyncCore.Record> pendingConfirm = new ArrayList<>();
            int upTotal = plan.uploads.size();
            for (int i = 0; i < upTotal; i++) {
                SyncCore.Record r = plan.uploads.get(i);
                BookStore.Book local = findLocal(localBooks, r);
                int pctFrom = 25 + (int) (30.0 * i / Math.max(1, upTotal));
                int pctTo = 25 + (int) (30.0 * (i + 1) / Math.max(1, upTotal));
                stage(progress, pctFrom, "上傳書籍 " + (i + 1) + "/" + upTotal
                        + "《" + r.title + "》…");
                Uri created = null;
                try {
                    if (local == null || local.uri.isEmpty())
                        throw new IOException("本機檔案不存在");
                    Uri parent = useSubfolder ? booksDir.uri
                            : DocumentsContract.buildDocumentUriUsingTree(
                                    tree, rootDocId);
                    String name = useSubfolder ? r.cloudFile
                            : FALLBACK_PREFIX + r.cloudFile;
                    // Temp name first: a cancel/timeout mid-upload
                    // must not leave a partial file under the final
                    // cloud name for other devices to download.
                    String tempName = tempTransferName(name,
                            TEMP_MARKER_UPLOADING);
                    created = createDocumentCancellable(parent,
                            BookFormats.mimeOf(r.format), tempName,
                            "建立雲端上傳暫存檔《" + r.title + "》…");
                    if (created == null)
                        throw new IOException("無法建立雲端檔案");
                    registerPendingCleanup(created);
                    long copied;
                    beginStep("開啟本機書籍《" + r.title + "》…");
                    try (InputStream is = openIn(Uri.parse(local.uri));
                         OutputStream os = openOut(created, "wt",
                                 "開啟雲端上傳檔案《" + r.title + "》…")) {
                        if (os == null)
                            throw new IOException("無法寫入雲端檔案");
                        copied = copyStream(is, os, r.size, null, progress,
                                pctFrom, pctTo,
                                "上傳書籍 " + (i + 1) + "/" + upTotal
                                        + "《" + r.title + "》");
                    }
                    if (r.size > 0 && copied != r.size)
                        throw new IOException("上傳位元組數不符（"
                                + copied + "/" + r.size + "）");
                    // Complete: rename temp to the final cloud name.
                    Uri renamed = null;
                    try {
                        renamed = renameDocumentCancellable(created, name,
                                "完成雲端上傳《" + r.title + "》…");
                    } catch (Exception e) {
                        if (operationCancelled()) throw e;
                    }
                    if (renamed != null) {
                        clearPendingCleanup(created);
                        created = renamed;
                    } else {
                        // Provider cannot rename: the bytes are
                        // complete and size-verified, so keep the
                        // temp-named file as the cloud file (exact
                        // name recorded in progress) instead of
                        // discarding a finished upload.
                        result.note = appendNote(result.note,
                                "《" + r.title + "》雲端不支援改名，"
                                + "上傳檔保留暫存檔名，下載仍可進行");
                        clearPendingCleanup(created);
                    }
                    // Verify: provider may rename the file (extension
                    // handling); adopt the actual display name, then
                    // queue for the batch confirmation after the
                    // last upload (one cloud listing for all).
                    String actualName = queryDisplayName(created,
                            "確認雲端上傳檔名《" + r.title + "》…");
                    if (actualName != null && !actualName.isEmpty()) {
                        r.cloudFile = useSubfolder ? actualName
                                : actualName.startsWith(FALLBACK_PREFIX)
                                ? actualName.substring(FALLBACK_PREFIX.length())
                                : actualName;
                    }
                    pendingConfirm.add(r);
                } catch (Exception e) {
                    if (operationCancelled()) throw e;
                    result.skippedTitles.add(r.title
                            + "（上傳失敗：" + e.getMessage() + "）");
                    if (created != null) {
                        try {
                            if (deleteDocumentCancellable(created,
                                    "清理上傳失敗的雲端暫存檔《"
                                            + r.title + "》…"))
                                clearPendingCleanup(created);
                        } catch (Exception cleanup) {
                            if (operationCancelled()) throw cleanup;
                            // Pending marker stays for next sync.
                        }
                    }
                }
            }

            // Batch-confirm every finished upload against a
            // single fresh cloud listing. If the sync is
            // cancelled/timed out mid-upload this never runs and
            // the already-uploaded files are reconciled next sync
            // (pre-upload re-list), same as an abandoned upload
            // before; confirming after a cancel was requested
            // would only delay the stop.
            if (!pendingConfirm.isEmpty()) {
                stage(progress, 55, "上傳後確認雲端清單…");
                confirmUploadedBatch(tree, rootDocId, booksDirs,
                        booksDir, pendingConfirm, result);
            }

            // Downloads.
            Map<String, Downloaded> downloadedByKey = new HashMap<>();
            // Downloads satisfied by a same-title local original
            // copy: record -> local uri, no transfer, no error.
            Map<String, String> satisfiedByLocal = new HashMap<>();
            Set<String> badCloudFiles = loadBadCloudFiles();
            // Same-title original copies, only inventoried when
            // something would download (hash cache makes this
            // cheap after the scan above).
            if (!plan.downloads.isEmpty())
                beginStep("檢查本地原始書庫是否已有同名書…");
            Map<String, Child> originalsForSkip = plan.downloads.isEmpty()
                    ? Collections.emptyMap() : originalInventory();
            int downTotal = plan.downloads.size();
            for (int i = 0; i < downTotal; i++) {
                SyncCore.Record r = plan.downloads.get(i);
                int pctFrom = 55 + (int) (30.0 * i / Math.max(1, downTotal));
                int pctTo = 55 + (int) (30.0 * (i + 1) / Math.max(1, downTotal));
                stage(progress, pctFrom, "下載書籍 " + (i + 1) + "/" + downTotal
                        + "《" + r.title + "》…");
                Child cloud = null;
                try {
                    // Prefer a cloud file whose embedded hash
                    // prefix matches this record; the recorded
                    // cloudFile may point at a different
                    // edition's file (hash-mismatch loop).
                    if (r.hash.length() >= 12) {
                        for (String name : cloudNames) {
                            if (r.hash.startsWith(String.valueOf(
                                    SyncCore.hashPrefixOfCloudFile(name)))) {
                                cloud = cloudFileByName.get(name);
                                break;
                            }
                        }
                    }
                    if (cloud == null)
                        cloud = cloudFileByName.get(r.cloudFile);
                    if (cloud == null)
                        cloud = cloudFileByName.get(
                                SyncCore.findCloudFile(r, cloudNames));
                    if (cloud == null) throw new IOException("雲端檔案不存在");
                    // Local original already has a same-title
                    // book: skip the download entirely (no
                    // duplicate copy, no error), point the
                    // record at the local copy.
                    String localUri = null;
                    for (Child original : originalsForSkip.values()) {
                        String format = BookFormats.fromName(original.name);
                        if (format.isEmpty())
                            format = BookFormats.fromMime(original.mime);
                        if (SyncCore.sameTitleBook(r.title, r.format,
                                LocalDirs.candidateTitle(original.name),
                                format)) {
                            localUri = original.uri.toString();
                            break;
                        }
                    }
                    if (localUri == null) {
                        for (BookStore.Book b : localBooks) {
                            if (!b.uri.isEmpty()
                                    && SyncCore.sameTitleBook(
                                            r.title, r.format,
                                            b.title, b.format)
                                    && isBookUriReadable(b.uri)) {
                                localUri = b.uri;
                                break;
                            }
                        }
                    }
                    if (localUri != null) {
                        satisfiedByLocal.put(r.matchKey(), localUri);
                        result.note = appendNote(result.note,
                                "《" + r.title + "》本地已有同名書，"
                                + "跳過下載（不重複佔空間）");
                        continue;
                    }
                    // Known-bad cloud file: skip without
                    // retrying; note once, ignorable, and the
                    // sync still counts as successful. A fixed
                    // re-upload keys differently and retries.
                    if (SyncCore.isBadCloudFile(badCloudFiles, r.hash,
                            cloud.name, cloud.size, cloud.modified)
                            || SyncCore.cloudFileHashMismatch(
                                    r.hash, cloud.name)) {
                        badCloudFiles.add(SyncCore.badCloudFileKey(
                                r.hash, cloud.name, cloud.size,
                                cloud.modified));
                        saveBadCloudFiles(badCloudFiles);
                        result.note = appendNote(result.note,
                                "《" + r.title + "》雲端檔損壞"
                                + "（內容與紀錄不一致），已標記跳過"
                                + "不再重試，可忽略；雲端檔更新後"
                                + "會自動再試");
                        result.downloadFailures.add("《" + r.title
                                + "》雲端檔損壞"
                                + "（內容與紀錄不一致），"
                                + "已標記跳過不再自動重試；"
                                + "請在上傳裝置重新同步修復，"
                                + "或點這本書強制重新下載");
                        continue;
                    }
                    checkpoint();
                    Downloaded downloaded = downloadBook(r, cloud, progress,
                            pctFrom, pctTo, i + 1, downTotal, result);
                    downloadedByKey.put(r.matchKey(), downloaded);
                    result.downloaded++;
                } catch (HashMismatchException e) {
                    // Proven bad: mark and move on. Not a sync
                    // failure — retrying the same bytes every
                    // sync only made 未完全成功 permanent.
                    if (cloud != null) {
                        badCloudFiles.add(SyncCore.badCloudFileKey(
                                r.hash, cloud.name, cloud.size,
                                cloud.modified));
                        saveBadCloudFiles(badCloudFiles);
                    }
                    result.note = appendNote(result.note,
                            "《" + r.title + "》雲端檔損壞"
                            + "（下載內容與紀錄不一致，已刪除），"
                            + "已標記跳過不再重試，可忽略；"
                            + "請在上傳裝置重新同步修復雲端檔，"
                            + "更新後會自動再試");
                    result.downloadFailures.add("《" + r.title
                            + "》雲端檔損壞"
                            + "（下載內容與紀錄不一致，已刪除），"
                            + "已標記跳過不再自動重試；"
                            + "請在上傳裝置重新同步修復，"
                            + "或點這本書強制重新下載");
                } catch (Exception e) {
                    if (operationCancelled()) throw e;
                    result.skippedTitles.add(r.title
                            + "（下載失敗：" + e.getMessage() + "）");
                    result.downloadFailures.add("《" + r.title
                            + "》下載失敗：" + e.getMessage());
                }
            }

            // Hash-mismatch downloads above only noted; make
            // sure they also surface as 未下載 reasons.
            stage(progress, 88, "合併閱讀進度…");
            // Books taking part in sync (write-back set). With
            // 漫畫完全不同步 this excludes comic-shelf books;
            // local comics are recombined below for the local
            // library only, never written to the cloud.
            List<BookStore.Book> mergedBooks = new ArrayList<>();
            for (SyncCore.Record r : plan.merged) {
                BookStore.Book local = findLocal(localBooks, r);
                Downloaded downloaded = downloadedByKey.get(r.matchKey());
                String uri = downloaded != null ? downloaded.uri
                        : satisfiedByLocal.containsKey(r.matchKey())
                        ? satisfiedByLocal.get(r.matchKey())
                        : local != null ? local.uri : null;
                // 串流模式 deferred book: no usable local file
                // (a readable one would have set hasLocalFile
                // and kept the book out of streamingDeferred),
                // so a stale uri must not survive into the
                // merged record — the shelf would show it as
                // local and tapping would hit the missing-file
                // path instead of fetching from the cloud.
                if (streamingMode
                        && plan.streamingDeferred.contains(r))
                    uri = "";
                if (downloaded != null && !downloaded.hash.isEmpty())
                    SyncCore.applyHash(r, downloaded.hash);
                BookStore.Book mergedBook =
                        BookStore.Book.fromRecord(r, uri);
                // addedAt is device-local (not in the record):
                // keep this device's join time, stamp books
                // arriving from the cloud for the first time.
                mergedBook.addedAt = local != null
                        ? local.addedAt
                        : System.currentTimeMillis();
                mergedBooks.add(mergedBook);
            }
            // Books the write-back replan excludes as comics but
            // that this device already holds (e.g. downloaded in
            // this very sync before another device's stub landed):
            // kept aside for the local library recombination.
            List<BookStore.Book> replanExcludedLocal =
                    new ArrayList<>();
            int replanAllowance = 0;
            // Lost-update guard (v1.11): re-read the cloud progress
            // files right before writing. If they changed since our
            // first read, another device synced meanwhile — re-merge
            // its fresh records into ours instead of overwriting
            // them with a stale snapshot.
            try {
                List<Child> freshFiles = new ArrayList<>();
                for (Child ch : listChildren(tree, rootDocId,
                        "寫回前重新列舉雲端資料夾…"))
                    if (SyncCore.isProgressFileName(ch.name))
                        freshFiles.add(ch);
                if (!progressFingerprint(freshFiles)
                        .equals(progressFingerprint)) {
                    List<SyncCore.Record> freshRemote = new ArrayList<>();
                    List<Annotations.Entry> freshAnnotations =
                            new ArrayList<>(mergedAnnotations);
                    List<ReadingStats.Entry> freshStats =
                            new ArrayList<>(mergedStats);
                    List<SyncCore.Tombstone> freshTombs =
                            new ArrayList<>(mergedTombstones);
                    List<SyncCore.Record> freshKnown =
                            new ArrayList<>(localRecords);
                    List<SyncCore.Record> freshStubs =
                            new ArrayList<>();
                    for (Child pf : freshFiles) {
                        String json;
                        try {
                            beginStep("寫回前重新讀取雲端進度檔「"
                                    + pf.name + "」…");
                            json = readAll(pf.uri);
                            if (!json.trim().isEmpty())
                                new JSONObject(json);
                        } catch (Exception e) {
                            if (operationCancelled()) throw e;
                            if (ownName.equals(pf.name)) continue;
                            throw e;
                        }
                        if (json.trim().isEmpty()) continue;
                        JSONObject freshRoot = new JSONObject(json);
                        freshStubs.addAll(shelfStubsOf(freshRoot));
                        freshKnown.addAll(freshStubs);
                        JSONArray del = freshRoot.optJSONArray("deleted");
                        if (del != null)
                            for (int i = 0; i < del.length(); i++) {
                                SyncCore.Tombstone t = BookStore
                                        .tombstoneFromJson(
                                                del.getJSONObject(i));
                                if (!excludeComics
                                        || !SyncCore.isComicShelf(
                                                t, freshKnown))
                                    freshTombs.add(t);
                            }
                        JSONArray arr = freshRoot.optJSONArray("books");
                        if (arr != null)
                            for (int i = 0; i < arr.length(); i++)
                                freshRemote.add(BookStore.Book
                                        .fromJson(arr.getJSONObject(i))
                                        .toRecord());
                        freshKnown.addAll(freshRemote);
                        for (Annotations.Entry e
                                : annotationsOf(freshRoot))
                            if (!excludeComics
                                    || !SyncCore.isComicAnnotation(
                                            e, freshKnown))
                                freshAnnotations.add(e);
                        // Comic stats included even under
                        // 漫畫完全不同步 (Kang).
                        freshStats.addAll(statsOf(freshRoot));
                    }
                    mergedTombstones =
                            SyncCore.mergeTombstones(freshTombs);
                    mergedAnnotations =
                            Annotations.merge(freshAnnotations);
                    mergedStats = ReadingStats.merge(freshStats);
                    List<SyncCore.Record> mine = new ArrayList<>();
                    for (BookStore.Book b : mergedBooks)
                        mine.add(b.toRecord());
                    List<SyncCore.Record> freshForPlan =
                            SyncCore.dedupe(freshRemote);
                    remoteStubs = SyncCore.dedupe(
                            concatRecords(remoteStubs, freshStubs));
                    freshForPlan.addAll(remoteStubs);
                    SyncCore.Plan replan = SyncCore.plan(
                            mine, freshForPlan, cloudNames,
                            mergedTombstones, excludeComics,
                            streamingMode);
                    replanAllowance = replan.deletedFromCloud
                            + replan.excludedFromCloud;
                    for (SyncCore.Record excluded
                            : replan.excludedRecords) {
                        BookStore.Book held =
                                findLocal(mergedBooks, excluded);
                        if (held == null) continue;
                        BookStore.Book kept = BookStore.Book
                                .fromRecord(held.toRecord(),
                                        held.uri);
                        kept.addedAt = held.addedAt;
                        applyClassification(kept, excluded);
                        replanExcludedLocal.add(kept);
                    }
                    for (String t : replan.deletedTitles)
                        if (!result.deletedTitles.contains(t)) {
                            result.deletedTitles.add(t);
                            result.deleted++;
                        }
                    List<BookStore.Book> remerged = new ArrayList<>();
                    for (SyncCore.Record r : replan.merged) {
                        BookStore.Book local = findLocal(mergedBooks, r);
                        BookStore.Book remergedBook =
                                BookStore.Book.fromRecord(r,
                                local != null ? local.uri : null);
                        remergedBook.addedAt = local != null
                                ? local.addedAt
                                : System.currentTimeMillis();
                        remerged.add(remergedBook);
                    }
                    mergedBooks = remerged;
                    result.progressUpdated += replan.progressUpdated;
                    result.progressUpdatedTitles
                            .addAll(replan.progressUpdatedTitles);
                    result.progressNotApplied
                            .addAll(replan.progressNotApplied);
                    result.progressDecisions
                            .addAll(replan.progressDecisions);
                    if (!freshFiles.isEmpty()) {
                        freshFiles.sort((a, b) ->
                                Long.compare(b.modified, a.modified));
                        progressFile = null;
                        for (Child pf : freshFiles)
                            if (ownName.equals(pf.name)) {
                                progressFile = pf; break;
                            }
                        progressFiles = freshFiles;
                    }
                    result.note = appendNote(result.note,
                            "同步期間雲端進度被其他裝置更新，已重新合併後寫回");
                }
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                if (operationCancelled()) throw e;
                throw new IOException("寫回前重新讀取雲端進度失敗，已中止同步"
                        + "（未寫回雲端，避免覆蓋其他裝置進度）："
                        + e.getMessage());
            }
            // v1.10 anti-shrink guard: the union merge must never
            // produce fewer books than the cloud already knows. If it
            // somehow does, keep the cloud records and abort the
            // write-back instead of letting sync eat records.
            if (mergedBooks.size() < result.cloudBooks
                    - plan.deletedFromCloud - plan.excludedFromCloud
                    - replanAllowance) {
                throw new IOException("合併後書籍數（" + mergedBooks.size()
                        + "）少於雲端紀錄數（" + result.cloudBooks
                        + "），已中止同步（未寫回雲端）以保護進度紀錄，"
                        + "請再同步一次或回報此訊息");
            }
            // Local library = synced books + local comic-shelf
            // books kept aside under 漫畫完全不同步 (untouched:
            // local progress/bookmarks stay on this device).
            List<BookStore.Book> localLibrary =
                    new ArrayList<>(mergedBooks);
            if (excludeComics) {
                for (BookStore.Book b : localBooks) {
                    if (SyncCore.isSystemLogRecord(b.toRecord()))
                        continue;
                    // A local copy whose comic classification is
                    // only known from another device's stub/stats
                    // (plan.excludedRecords) is kept aside too,
                    // with that classification applied; its local
                    // progress is untouched either way.
                    SyncCore.Record excluded = null;
                    for (SyncCore.Record e : plan.excludedRecords)
                        if (SyncCore.sameBook(b.toRecord(), e)) {
                            excluded = e;
                            break;
                        }
                    if (!SyncCore.isComicShelf(b.toRecord())
                            && excluded == null)
                        continue;
                    boolean represented = false;
                    for (BookStore.Book m : mergedBooks)
                        if (SyncCore.sameBook(b.toRecord(),
                                m.toRecord())) {
                            represented = true;
                            break;
                        }
                    if (!represented) {
                        if (excluded != null)
                            applyClassification(b, excluded);
                        localLibrary.add(b);
                    }
                }
                for (BookStore.Book kept : replanExcludedLocal) {
                    boolean represented = false;
                    for (BookStore.Book m : localLibrary)
                        if (SyncCore.sameBook(kept.toRecord(),
                                m.toRecord())) {
                            represented = true;
                            break;
                        }
                    if (!represented) localLibrary.add(kept);
                }
            }
            // Marks changed while this sync was running live
            // only in the on-disk list; merge the newest ones
            // in so this write-back cannot erase them (the
            // queued follow-up sync then pushes them).
            for (BookStore.Book fresh : store.load()) {
                if (fresh.marksUpdatedAt <= 0) continue;
                for (BookStore.Book m : localLibrary) {
                    if (fresh.marksUpdatedAt
                            > m.marksUpdatedAt
                            && SyncCore.sameBook(
                                    fresh.toRecord(),
                                    m.toRecord())) {
                        m.finished = fresh.finished;
                        m.favorite = fresh.favorite;
                        m.marksUpdatedAt =
                                fresh.marksUpdatedAt;
                        break;
                    }
                }
            }
            store.save(localLibrary);
            store.saveTombstones(mergedTombstones);
            store.saveAnnotations(mergedAnnotations);
            store.saveStats(mergedStats);

            stage(progress, 94, "寫回雲端…");
            // Shelf stubs for the comics this device holds
            // (local library after recombination, so a copy
            // classified comic only via another device's stub
            // now asserts it too). Learned stubs for comics not
            // held here are NOT forwarded: the holding device's
            // own file is the stub's home, so reclassifying or
            // deleting the comic there retires the stub instead
            // of a forwarded copy classifying it forever.
            List<SyncCore.Record> writeStubs = new ArrayList<>();
            if (excludeComics) {
                List<SyncCore.Record> heldRecords =
                        new ArrayList<>();
                for (BookStore.Book b : localLibrary)
                    heldRecords.add(b.toRecord());
                writeStubs = SyncCore.shelfStubsOf(heldRecords);
            }
            List<SyncCore.Record> knownForAnnotations =
                    new ArrayList<>(localRecords);
            knownForAnnotations.addAll(remoteRecords);
            knownForAnnotations.addAll(remoteStubs);
            // Write-back set: comic tombstones/annotations never
            // leave this device while the switch is on.
            List<SyncCore.Tombstone> writeTombstones =
                    new ArrayList<>();
            for (SyncCore.Tombstone t : mergedTombstones)
                if (!excludeComics || !SyncCore.isComicShelf(
                        t, knownForAnnotations))
                    writeTombstones.add(t);
            List<Annotations.Entry> writeAnnotations =
                    new ArrayList<>();
            for (Annotations.Entry e : mergedAnnotations)
                if (!excludeComics || !SyncCore.isComicAnnotation(
                        e, knownForAnnotations))
                    writeAnnotations.add(e);
            // Stats write-back includes comics even under
            // 漫畫完全不同步 (Kang); tombstones/annotations
            // above stay filtered.
            List<ReadingStats.Entry> writeStats =
                    new ArrayList<>(mergedStats);
            boolean hasEffectiveTombstone = false;
            for (SyncCore.Tombstone t : writeTombstones)
                if (t.isDeleted()) hasEffectiveTombstone = true;
            if (mergedBooks.isEmpty() && !hasEffectiveTombstone
                    && writeAnnotations.isEmpty()
                    && writeStats.isEmpty()
                    && writeStubs.isEmpty()) {
                // Nothing anywhere: do not create/write a progress
                // JSON. If the cloud listing was wrong (provider
                // returned empty), writing an empty JSON here could
                // overwrite the other device's data.
                result.note = appendNote(result.note,
                        "本機與雲端都沒有書籍，未寫入進度檔");
                String time0 = new SimpleDateFormat("MM/dd HH:mm",
                        Locale.TAIWAN).format(new Date());
                result.status = "已同步 " + time0
                        + "（雲端資料夾列舉到 " + result.cloudRootEntries
                        + " 個項目、雲端 " + result.cloudBooks + " 本"
                        + "／雲端檔案 " + result.cloudFiles + " 個"
                        + "、本機 " + result.localBooks + " 本"
                        + "、應下載 0 本、實際下載 0 本）"
                        + (excludeComics
                                ? "；漫畫完全不同步開啟中，漫畫未同步，"
                                + "雲端舊漫畫保留不自動刪除"
                                : "；未下載原因：雲端資料夾裡沒有書籍紀錄也沒有書籍檔"
                                + "（請確認另一台裝置已同步上傳、"
                                + "且兩台選的是同一個雲端資料夾）")
                        + "；" + result.note;
                result.ok = true;
                prefs.edit().putLong("lastSyncTime",
                        System.currentTimeMillis()).apply();
                setStatus(result.status);
                return;
            }
            if (progressFile == null) {
                // Double-check the listing before creating a new JSON:
                // if a progress file is actually there, our first
                // listing missed it and writing would clobber it.
                for (Child ch : listChildren(tree, rootDocId,
                        "建立進度檔前再次列舉雲端資料夾…")) {
                    if (ownName.equals(ch.name))
                        throw new IOException("雲端進度檔列舉不一致"
                                + "（第二次列舉才找到進度檔），已中止同步"
                                + "（未寫回雲端），請再同步一次");
                }
            }
            byte[] bytes = buildProgressBytes(mergedBooks,
                    writeTombstones, writeAnnotations, writeStats,
                    writeStubs);
            long writeStartedAt = System.currentTimeMillis();
            Uri progressUri = writeProgressAtomically(tree, rootDocId,
                    ownName, bytes, progressFiles, result, "");
            // Write-back verification (v1.11): read the progress file
            // back and confirm every merged record (count + progress
            // + updatedAt) is really there. Drive may create a
            // duplicate file or serve a stale copy; either way the
            // user must not see a false "同步成功". One retry after a
            // short wait covers provider propagation lag.
            String verifyError = verifyProgressWrite(progressUri, mergedBooks, writeTombstones, writeStubs);
            if (verifyError != null) {
                sleepCancellable(1500L, "等待雲端進度檔寫入生效…");
                verifyError = verifyProgressWrite(progressUri, mergedBooks, writeTombstones, writeStubs);
            }
            if (verifyError != null)
                throw new IOException("雲端進度檔寫回驗證失敗（本機進度已保存，"
                        + "請再同步一次）：" + verifyError);
            // Baseline for incremental close-sync: this exact
            // state is now in the cloud, so closing without
            // further progress/bookmark changes skips the cloud.
            {
                List<SyncCore.Record> writtenRecords =
                        new ArrayList<>();
                for (BookStore.Book b : mergedBooks)
                    writtenRecords.add(b.toRecord());
                String writtenDocId = "";
                try {
                    writtenDocId = DocumentsContract
                            .getDocumentId(progressUri);
                } catch (Exception ignored) {}
                rememberWrittenState(
                        SyncCore.progressStateFingerprint(
                                writtenRecords, writeTombstones,
                                writeAnnotations, writeStats,
                                writeStubs),
                        tree, writtenDocId);
            }
            // v1.12 listing confirmation: reading back through the
            // same URI can succeed from the provider's local cache
            // even when the write never became visible in the folder
            // listing the other device enumerates. Re-list and check
            // a progress file with the written size / fresh mtime is
            // actually there; report it either way in the status.
            String listingNote = null;
            for (int attempt = 0; attempt < 2 && listingNote == null;
                    attempt++) {
                try {
                    for (Child ch : listChildren(tree, rootDocId,
                            "寫回後確認雲端清單…")) {
                        if (!ownName.equals(ch.name)) continue;
                        if (ch.size == bytes.length
                                || ch.modified >= writeStartedAt - 5000) {
                            listingNote = "寫回確認：雲端清單進度檔"
                                    + "（指紋 " + fingerprint(ch.docId)
                                    + "、" + ch.size + " bytes、修改 "
                                    + new SimpleDateFormat(
                                            "MM/dd HH:mm:ss",
                                            Locale.TAIWAN)
                                            .format(new Date(ch.modified))
                                    + "）";
                            break;
                        }
                    }
                } catch (Exception e) {
                    if (operationCancelled()) throw e;
                }
                if (listingNote == null && attempt == 0) {
                    sleepCancellable(1500L,
                            "等待雲端清單更新…");
                }
            }
            result.note = appendNote(result.note, listingNote != null
                    ? listingNote
                    : "警告：寫回後雲端清單未確認到新進度檔"
                    + "（寫入 " + bytes.length + " bytes），"
                    + "其他裝置可能讀不到這次進度，請再同步一次");

            String time = new SimpleDateFormat("MM/dd HH:mm", Locale.TAIWAN)
                    .format(new Date());
            boolean incomplete = !result.skippedTitles.isEmpty()
                    || result.uploadUnconfirmed > 0
                    || result.deleteFailed > 0;
            StringBuilder sb = new StringBuilder();
            sb.append(incomplete ? "同步未完全成功 " : "已同步 ").append(time)
              .append("（雲端資料夾列舉到 ")
              .append(result.cloudRootEntries).append(" 個項目")
              .append("、進度檔 ").append(result.cloudProgressFiles)
              .append(" 份")
              .append("、雲端 ").append(result.cloudBooks).append(" 本")
              .append("／雲端檔案 ").append(result.cloudFiles).append(" 個")
              .append("、本機 ").append(result.localBooks).append(" 本")
              .append("、應下載 ").append(result.plannedDownloads).append(" 本")
              .append("、實際下載 ").append(result.downloaded).append(" 本")
              .append("、應上傳 ").append(result.plannedUploads).append(" 本")
              .append("、實際上傳 ").append(result.uploaded).append(" 本")
              .append("、進度更新 ").append(result.progressUpdated)
              .append(" 本")
              .append(result.deleted > 0
                      ? "、刪除 " + result.deleted + " 本（"
                      + String.join("、", result.deletedTitles) + "）"
                      : "")
              .append("）");
            if (result.plannedUploads == 0 && result.localBooks > 0) {
                int alreadyCloud = 0, unreadable = 0, noHash = 0, noFile = 0;
                for (SyncCore.Record r : plan.merged) {
                    if (r.hasLocalFile
                            && SyncCore.findCloudFile(r, cloudNames) != null)
                        alreadyCloud++;
                    else if (r.localUnreadable) unreadable++;
                    else if (r.hasLocalFile && r.hash.isEmpty()) noHash++;
                    else if (!r.hasLocalFile) noFile++;
                }
                sb.append("；未上傳原因：");
                if (alreadyCloud > 0)
                    sb.append("已在雲端 ").append(alreadyCloud).append(" 本");
                if (unreadable > 0)
                    sb.append(" 本機檔案讀不到 ").append(unreadable).append(" 本");
                if (noHash > 0)
                    sb.append(" 雜湊未就緒 ").append(noHash).append(" 本");
                if (noFile > 0)
                    sb.append(" 無本機檔案（僅進度紀錄）")
                      .append(noFile).append(" 本");
                if (alreadyCloud == 0 && unreadable == 0 && noHash == 0
                        && noFile == 0)
                    sb.append("原因不明，請回報此訊息");
            }
            if (result.plannedDownloads == 0
                    && result.downloadFailures.isEmpty()) {
                sb.append("；未下載原因：");
                if (result.cloudBooks == 0 && result.cloudFiles == 0)
                    sb.append("雲端資料夾裡沒有書籍紀錄也沒有書籍檔"
                            + "（請確認另一台裝置已同步上傳、"
                            + "且兩台選的是同一個雲端資料夾）");
                else if (result.cloudFiles == 0)
                    sb.append("雲端有進度紀錄但沒有書籍檔"
                            + "（上傳裝置可能未成功上傳書檔，"
                            + "請在該裝置再同步一次）");
                else if (streamingMode
                        && result.streamingDeferred > 0)
                    sb.append("串流模式開啟中，雲端書 "
                            + result.streamingDeferred
                            + " 本留在雲端，點開才抓到暫存閱讀");
                else
                    sb.append("雲端的書都已在本機");
            }
            if (!result.downloadFailures.isEmpty()) {
                sb.append("；仍未下載 ")
                  .append(result.downloadFailures.size())
                  .append(" 本：");
                int show = Math.min(3, result.downloadFailures.size());
                sb.append(String.join("；",
                        result.downloadFailures.subList(0, show)));
                if (result.downloadFailures.size() > show)
                    sb.append("；等 ")
                      .append(result.downloadFailures.size())
                      .append(" 本（點該書看原因）");
            }
            if (!result.syncFolderName.isEmpty())
                sb.append("；同步資料夾：").append(result.syncFolderName)
                  .append("（指紋 ")
                  .append(result.syncFolderFingerprint).append("）");
            sb.append("；SAF authority：").append(result.safAuthority)
              .append("；tree URI 類型：").append(result.safTreeType)
              .append("；根 docId：").append(result.safRootDocIdMasked)
              .append("；根 doc=：").append(result.safRootDriveDocMasked)
              .append("；本裝置進度檔：").append(result.ownProgressFile);
            if (!result.progressDecisions.isEmpty())
                sb.append("；進度合併決策：")
                  .append(String.join("；", result.progressDecisions));
            if (!result.progressFileDetails.isEmpty())
                sb.append("；進度檔：")
                  .append(String.join("、", result.progressFileDetails));
            if (!result.progressUpdatedTitles.isEmpty())
                sb.append("；進度已更新：")
                  .append(String.join("、", result.progressUpdatedTitles));
            if (!result.progressNotApplied.isEmpty())
                sb.append("；進度衝突未套用：")
                  .append(String.join("、", result.progressNotApplied));
            if (!result.skippedTitles.isEmpty())
                sb.append("；略過：")
                  .append(String.join("、", result.skippedTitles));
            if (!result.note.isEmpty()) sb.append("；").append(result.note);
            result.status = sb.toString();
            result.ok = !incomplete;
            prefs.edit().putLong("lastSyncTime", System.currentTimeMillis())
                    .putString("lastProgressContentFingerprint",
                            cloudContentFingerprint).apply();
            setStatus(result.status);
            return;
        } catch (Exception e) {
            if (operationCancelled()) throw e;
            result.status = "同步失敗：" + e.getMessage()
                    + "（雲端 " + result.cloudBooks + " 本／雲端檔案 "
                    + result.cloudFiles + " 個、本機 " + result.localBooks
                    + " 本、應下載 " + result.plannedDownloads
                    + " 本、實際下載 " + result.downloaded + " 本）";
            setStatus(result.status);
            return;
        }
    }

    /** Fingerprint of progress-file set: docIds + modified + size.
     *  Any other-device write changes at least one of these. */
    private static String progressFingerprint(List<Child> files) {
        List<String> parts = new ArrayList<>();
        for (Child pf : files)
            parts.add(pf.docId + "|" + pf.modified + "|" + pf.size);
        Collections.sort(parts);
        return String.join(";", parts);
    }

    /** Find the local book for a merged record by identity evidence
     *  (sameBook), preferring a copy with a usable local file. */
    private static BookStore.Book findLocal(List<BookStore.Book> books,
                                            SyncCore.Record r) {
        BookStore.Book fallback = null;
        for (BookStore.Book b : books) {
            if (!SyncCore.sameBook(r, b.toRecord())) continue;
            if (!b.uri.isEmpty()) return b;
            if (fallback == null) fallback = b;
        }
        return fallback;
    }

    /** Read back the written progress JSON and verify it holds every
     *  merged record with identical progress/updatedAt. Returns an
     *  error description, or null when verified. */
    /** Annotations (bookmarks/highlights) from one progress JSON
     *  root; absent in files written by older versions. */
    private static List<Annotations.Entry> annotationsOf(
            JSONObject root) {
        List<Annotations.Entry> out = new ArrayList<>();
        JSONArray ann = root.optJSONArray("annotations");
        if (ann != null)
            for (int i = 0; i < ann.length(); i++) {
                try {
                    out.add(BookStore.annotationFromJson(
                            ann.getJSONObject(i)));
                } catch (Exception ignored) {}
            }
        return out;
    }

    /** Reading stats from one progress JSON root; absent in
     *  files written by older versions. */
    private static List<ReadingStats.Entry> statsOf(
            JSONObject root) {
        List<ReadingStats.Entry> out = new ArrayList<>();
        JSONArray arr = root.optJSONArray("stats");
        if (arr != null)
            for (int i = 0; i < arr.length(); i++) {
                try {
                    out.add(BookStore.statFromJson(
                            arr.getJSONObject(i)));
                } catch (Exception ignored) {}
            }
        return out;
    }

    /** Shelf stubs from one progress JSON root; absent in files
     *  written by older versions (which also ignore the array
     *  when reading ours, so a stub never becomes a book). */
    private static List<SyncCore.Record> shelfStubsOf(
            JSONObject root) {
        List<SyncCore.Record> out = new ArrayList<>();
        JSONArray arr = root.optJSONArray("shelfStubs");
        if (arr != null)
            for (int i = 0; i < arr.length(); i++) {
                try {
                    SyncCore.Record stub = BookStore
                            .shelfStubFromJson(arr.getJSONObject(i));
                    if (stub != null) out.add(stub);
                } catch (Exception ignored) {}
            }
        return out;
    }

    private static List<SyncCore.Record> concatRecords(
            List<SyncCore.Record> a, List<SyncCore.Record> b) {
        List<SyncCore.Record> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    /** Apply an excluded group's shelf classification to a
     *  locally held copy kept aside under 漫畫完全不同步.
     *  Classification only: local progress/title/uri stand. */
    private static void applyClassification(BookStore.Book b,
                                            SyncCore.Record e) {
        if (!e.shelf.isEmpty()
                && (e.shelfUpdatedAt > b.shelfUpdatedAt
                || (b.shelf.isEmpty()
                && e.shelfUpdatedAt == b.shelfUpdatedAt))) {
            b.shelf = e.shelf;
            b.shelfUpdatedAt = e.shelfUpdatedAt;
        }
        b.comicFolder |= e.comicFolder;
        if (b.sourceFolder.isEmpty())
            b.sourceFolder = e.sourceFolder;
        if (b.hash.isEmpty() && !e.hash.isEmpty()) {
            b.hash = e.hash;
            if (!SyncCore.isHashId(b.id)) {
                if (b.legacyId.isEmpty()) b.legacyId = b.id;
                b.id = e.hash;
            }
        }
        if (b.cloudFile.isEmpty()) b.cloudFile = e.cloudFile;
    }

    private String verifyProgressWrite(Uri progressUri,
                                       List<BookStore.Book> mergedBooks,
                                       List<SyncCore.Tombstone> tombstones,
                                       List<SyncCore.Record> shelfStubs) {
        try {
            beginStep("讀回驗證雲端進度檔…");
            String json = readAll(progressUri);
            JSONArray arr = new JSONObject(json).optJSONArray("books");
            if (arr == null) return "讀回的進度檔沒有 books 清單";
            List<SyncCore.Record> back = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++)
                back.add(BookStore.Book.fromJson(arr.getJSONObject(i))
                        .toRecord());
            JSONObject rootBack = new JSONObject(json);
            JSONArray delBack = rootBack.optJSONArray("deleted");
            int delCount = delBack == null ? 0 : delBack.length();
            if (delCount < tombstones.size())
                return "讀回刪除墓碑數 " + delCount + " 少於寫入的 "
                        + tombstones.size() + " 筆";
            if (shelfStubs != null && !shelfStubs.isEmpty()) {
                List<SyncCore.Record> stubsBack =
                        shelfStubsOf(rootBack);
                for (SyncCore.Record stub : shelfStubs) {
                    boolean foundStub = false;
                    for (SyncCore.Record backStub : stubsBack)
                        if (stub.hash.equals(backStub.hash)) {
                            foundStub = true;
                            break;
                        }
                    if (!foundStub)
                        return "讀回的進度檔缺少漫畫分類存根（"
                                + stub.hash.substring(0, 12) + "）";
                }
            }
            List<SyncCore.Record> deduped = SyncCore.dedupe(back);
            if (deduped.size() < mergedBooks.size())
                return "讀回紀錄數 " + deduped.size() + " 少於寫入的 "
                        + mergedBooks.size() + " 本";
            for (BookStore.Book b : mergedBooks) {
                SyncCore.Record mine = b.toRecord();
                SyncCore.Record found = null;
                for (SyncCore.Record r : deduped)
                    if (SyncCore.sameBook(mine, r)) { found = r; break; }
                if (found == null)
                    return "讀回的進度檔缺少《" + b.title + "》";
                if (found.offset != b.offset
                        || found.pdfPage != b.pdfPage
                        || found.updatedAt != b.updatedAt)
                    return "《" + b.title + "》讀回進度與寫入不一致"
                            + "（offset " + found.offset + "/" + b.offset
                            + "、pdfPage " + found.pdfPage + "/" + b.pdfPage
                            + "、updatedAt " + found.updatedAt + "/"
                            + b.updatedAt + "）";
            }
            return null;
        } catch (Exception e) {
            if (operationCancelled())
                throw new IllegalStateException(e);
            return "讀回失敗：" + e.getMessage();
        }
    }

    private static void indexLocal(Map<String, BookStore.Book> map,
                                   String key, BookStore.Book b) {
        BookStore.Book prev = map.get(key);
        if (prev == null
                || (prev.uri.isEmpty() && !b.uri.isEmpty()))
            map.put(key, b);
    }

    private static String appendNote(String note, String add) {
        return note == null || note.isEmpty() ? add : note + "；" + add;
    }

    private String queryDisplayName(Uri docUri) {
        return queryDisplayName(docUri, null);
    }

    private String queryDisplayName(Uri docUri, String stepLabel) {
        try {
            Cursor c = queryCancellable(docUri,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                    stepLabel);
            if (c != null) {
                try {
                    if (c.moveToFirst() && !c.isNull(0)) return c.getString(0);
                } finally { c.close(); }
            }
        } catch (SyncOperation.CancelledException e) {
            throw new IllegalStateException(e);
        } catch (Exception ignored) {}
        return null;
    }

    /** True if a book uri points into one of the added
     *  original-library paths (folder tree or single file).
     *  Downloaded copies live in the sync area / internal
     *  storage and return false, as do opaque ids that cannot
     *  prove containment — cleanup must err on keeping. */
    private boolean isInOriginalLibrary(String uriString) {
        if (uriString == null || uriString.isEmpty()) return false;
        Uri book;
        try {
            book = Uri.parse(uriString);
        } catch (Exception e) {
            return false;
        }
        String bookDocId;
        try {
            bookDocId = DocumentsContract.getDocumentId(book);
        } catch (Exception e) {
            return false; // file:// download area etc.
        }
        for (Uri original : getOriginalPaths()) {
            if (uriString.equals(original.toString())) return true;
            LocalDirs.Relation rel = LocalDirs.relation(
                    original.getAuthority(), docIdOf(original),
                    book.getAuthority(), bookDocId);
            if (rel == LocalDirs.Relation.SAME
                    || rel == LocalDirs.Relation.CONTAINS)
                return true;
        }
        return false;
    }

    /**
     * Delete mistakenly-synced comic files from the cloud
     * books/ folder(s) while 漫畫完全不同步 is on (Kang
     * 2026-12-15). Decision logic is
     * SyncCore.planCloudComicCleanup: only cloud copies whose
     * hash prefix + size + format match a readable comic-shelf
     * book in this device's ORIGINAL library. Book-shelf books,
     * unknown cloud files, comics present here only as a
     * single-book download, and progress files are never
     * touched; reading-stats sync (progress JSON) is
     * unaffected. A failed delete keeps the file for the next
     * sync and is noted, without failing the sync.
     * cloudFileByName/cloudFilesAll are updated in place.
     * Call only when comic-no-sync is on; the planner also
     * re-checks the switch.
     */
    private void cleanupCloudComics(List<BookStore.Book> localBooks,
            List<SyncCore.Record> localRecords,
            Map<String, Child> cloudFileByName,
            Map<String, List<Child>> cloudFilesAll,
            ProgressListener progress, Result result)
            throws Exception {
        // Records proved to sit in the original library
        // (localBooks/localRecords are built in parallel).
        List<SyncCore.Record> originalRecords = new ArrayList<>();
        int paired = Math.min(localBooks.size(), localRecords.size());
        for (int i = 0; i < paired; i++)
            if (isInOriginalLibrary(localBooks.get(i).uri))
                originalRecords.add(localRecords.get(i));
        if (originalRecords.isEmpty()) return;
        // Every copy in every books/ folder (duplicates included;
        // root fallback files are out of scope and kept).
        List<Child> copies = new ArrayList<>();
        for (List<Child> list : cloudFilesAll.values())
            copies.addAll(list);
        if (copies.isEmpty()) return;
        List<String> names = new ArrayList<>();
        List<Long> sizes = new ArrayList<>();
        for (Child ch : copies) {
            names.add(ch.name);
            sizes.add(ch.size);
        }
        SyncCore.ComicCleanupPlan plan =
                SyncCore.planCloudComicCleanup(true,
                        originalRecords, localRecords, names, sizes);
        if (plan.deleteIndices.isEmpty()) return;
        stage(progress, 22, "清理雲端誤同步的漫畫書檔…");
        int deletedCopies = 0, failed = 0;
        java.util.Set<String> deletedNames =
                new java.util.HashSet<>();
        for (int idx : plan.deleteIndices) {
            checkpoint();
            Child copy = copies.get(idx);
            try {
                if (!deleteDocumentCancellable(copy.uri,
                        "刪除雲端誤同步漫畫《" + copy.name + "》…"))
                    throw new IOException("provider 拒絕刪除");
                deletedCopies++;
                deletedNames.add(copy.name);
                List<Child> sameName = cloudFilesAll.get(copy.name);
                if (sameName != null) {
                    sameName.removeIf(
                            c -> c.docId.equals(copy.docId));
                    if (sameName.isEmpty()) {
                        cloudFilesAll.remove(copy.name);
                        cloudFileByName.remove(copy.name);
                    } else {
                        cloudFileByName.put(copy.name,
                                sameName.get(0));
                    }
                }
            } catch (Exception e) {
                if (operationCancelled()) throw e;
                failed++;
            }
        }
        if (deletedCopies > 0)
            result.note = appendNote(result.note,
                    "雲端誤同步漫畫已自動清理 "
                    + deletedNames.size() + " 本"
                    + (deletedCopies > deletedNames.size()
                            ? "（" + deletedCopies + " 份）" : "")
                    + "（只刪能確認是本機原始書庫漫畫的雲端書檔）");
        if (failed > 0)
            result.note = appendNote(result.note,
                    "雲端誤同步漫畫有 " + failed
                    + " 份刪除失敗，下次同步再試（本機漫畫不受影響）");
    }

    /**
     * Delete same-name duplicate book files inside each books/
     * folder (Kang 2026-12-15: every book twice under the
     * identical cloud name). Decision logic is
     * SyncCore.planDuplicateCleanupGrouped (per-folder
     * planDuplicateCleanup): only same name + same known size
     * copies beyond the first (oldest) IN THE SAME folder are
     * deleted; size differences keep everything and are noted.
     * A failed delete keeps the copy for the next sync and is
     * noted, but does not fail the sync — the book itself is
     * present either way. cloudFileByName/cloudFilesAll are
     * updated in place.
     *
     * Judged from the sync-start cloudFilesAll snapshot (each
     * entry's parentDocId says which books/ folder it was listed
     * from; consolidateBooksDirs, the only step between the
     * listing and here, keeps docId/parentDocId and removals in
     * sync) instead of re-listing every books/ folder a second
     * time. A books/ folder whose sync-start listing failed
     * contributes no entries, so its duplicates wait for the
     * next sync (the listing failure is already noted above),
     * as does a duplicate that only appears mid-sync.
     */
    private void dedupeCloudBookFiles(List<Child> booksDirs,
            Map<String, Child> cloudFileByName,
            Map<String, List<Child>> cloudFilesAll,
            ProgressListener progress, Result result)
            throws Exception {
        java.util.Set<String> dirIds = new java.util.HashSet<>();
        for (Child dir : booksDirs) dirIds.add(dir.docId);
        // Files only, and only from a books/ folder still in
        // scope (root-fallback entries carry the root docId and
        // are out of scope, as before).
        List<Child> files = new ArrayList<>();
        for (List<Child> copies : cloudFilesAll.values())
            for (Child ch : copies)
                if (!SyncCore.isDirectoryMime(ch.mime)
                        && dirIds.contains(ch.parentDocId))
                    files.add(ch);
        if (files.isEmpty()) return;
        List<String> names = new ArrayList<>();
        List<Long> sizes = new ArrayList<>();
        List<Long> modifieds = new ArrayList<>();
        List<String> folderIds = new ArrayList<>();
        for (Child ch : files) {
            names.add(ch.name);
            sizes.add(ch.size);
            modifieds.add(ch.modified);
            folderIds.add(ch.parentDocId);
        }
        SyncCore.DuplicatePlan plan =
                SyncCore.planDuplicateCleanupGrouped(
                        names, sizes, modifieds, folderIds);
        for (String name : plan.keptDifferentSize)
            result.note = appendNote(result.note,
                    "《" + name + "》雲端有同名檔案但大小不同，"
                    + "兩份都保留");
        if (plan.deleteIndices.isEmpty()) return;
        stage(progress, 22, "清理雲端重複書檔…");
        java.util.Set<Integer> deleteSet =
                new java.util.HashSet<>(plan.deleteIndices);
        int deleted = 0, failed = 0;
        for (int idx : plan.deleteIndices) {
            checkpoint();
            Child dup = files.get(idx);
            try {
                if (!deleteDocumentCancellable(dup.uri,
                        "刪除雲端重複書檔《" + dup.name + "》…"))
                    throw new IOException("provider 拒絕刪除");
                deleted++;
                List<Child> copies = cloudFilesAll.get(dup.name);
                if (copies != null)
                    copies.removeIf(c -> c.docId.equals(dup.docId));
                // Point the name at a surviving copy: prefer one
                // in the same folder that this plan kept, else
                // any copy still listed, else drop the name.
                Child survivor = null;
                for (int i = 0; i < files.size(); i++) {
                    Child ch = files.get(i);
                    if (ch.name.equals(dup.name)
                            && ch.parentDocId.equals(dup.parentDocId)
                            && !deleteSet.contains(i)) {
                        survivor = ch;
                        break;
                    }
                }
                if (survivor == null && copies != null
                        && !copies.isEmpty())
                    survivor = copies.get(0);
                if (survivor != null)
                    cloudFileByName.put(dup.name, survivor);
                else
                    cloudFileByName.remove(dup.name);
            } catch (Exception e) {
                if (operationCancelled()) throw e;
                failed++;
            }
        }
        if (deleted > 0)
            result.note = appendNote(result.note,
                    "雲端同名重複書檔已自動清理 " + deleted
                    + " 份（每本保留一份）");
        if (failed > 0)
            result.note = appendNote(result.note,
                    "雲端重複書檔有 " + failed
                    + " 份刪除失敗，下次同步再試（書不會遺失）");
    }

    /**
     * Auto-consolidate duplicate cloud books folders (Kang
     * 2026-12-14: "books" + "books (1)" from two devices creating
     * books/ at once; he asked for automatic merging, no manual
     * cleanup). Books in duplicate folders are MOVED into the
     * canonical folder (exact "books" if present, else the
     * lowest-numbered duplicate), then the emptied duplicate
     * folder is deleted. Safety rules, in order:
     *  - a file is only moved, never copied-then-deleted by us;
     *    if the provider refuses the move the file stays put and
     *    merged reading (cloudFileByName/cloudFilesAll) still
     *    sees it, so no book is ever lost to consolidation;
     *  - a same-name file already in the canonical folder makes
     *    the duplicate copy redundant only when the size also
     *    matches (cloud names embed the content-hash prefix, so
     *    same name + same size = same book); only then is the
     *    duplicate copy deleted. Same name, different size:
     *    both are kept and reported;
     *  - subfolders and temp transfer files are left alone;
     *  - the duplicate folder is deleted only after a fresh
     *    listing proves it empty.
     * cloudFileByName/cloudFilesAll and booksDirs are updated in
     * place so the rest of this sync uses post-move locations.
     */
    private void consolidateBooksDirs(Uri tree, List<Child> booksDirs,
            Map<String, Child> cloudFileByName,
            Map<String, List<Child>> cloudFilesAll,
            ProgressListener progress, Result result)
            throws Exception {
        if (booksDirs.size() < 2) return;
        Child canonical = booksDirs.get(0);
        stage(progress, 21, "合併雲端重複的 books 資料夾…");
        Map<String, Child> canonicalByName = new LinkedHashMap<>();
        try {
            for (Child ch : listChildren(tree, canonical.docId,
                    "列舉雲端 " + canonical.name + " 資料夾…"))
                canonicalByName.put(ch.name, ch);
        } catch (Exception e) {
            if (operationCancelled()) throw e;
            result.note = appendNote(result.note,
                    "雲端有 " + booksDirs.size() + " 個 books 資料夾，"
                    + "自動合併前列舉失敗（" + e.getMessage()
                    + "），本次先合併讀取，下次同步再試");
            return;
        }
        int moved = 0, redundantDeleted = 0, kept = 0, foldersRemoved = 0;
        List<Child> remainingDirs = new ArrayList<>();
        remainingDirs.add(canonical);
        for (int d = 1; d < booksDirs.size(); d++) {
            Child dup = booksDirs.get(d);
            List<Child> dupChildren;
            try {
                dupChildren = listChildren(tree, dup.docId,
                        "列舉雲端 " + dup.name + " 資料夾…");
            } catch (Exception e) {
                if (operationCancelled()) throw e;
                kept++;
                remainingDirs.add(dup);
                result.note = appendNote(result.note,
                        "雲端 " + dup.name + " 列舉失敗（"
                        + e.getMessage() + "），保留原狀合併讀取");
                continue;
            }
            for (Child ch : dupChildren) {
                checkpoint();
                if (SyncCore.isDirectoryMime(ch.mime)
                        || isTempTransferName(ch.name)) {
                    kept++;
                    continue;
                }
                Child existing = canonicalByName.get(ch.name);
                if (existing != null) {
                    if (existing.size == ch.size && ch.size > 0) {
                        // Same cloud name (hash prefix embedded)
                        // and same size: the duplicate copy is
                        // redundant; the canonical copy stays.
                        try {
                            if (deleteDocumentCancellable(ch.uri,
                                    "刪除重複雲端書檔《" + ch.name
                                    + "》…")) {
                                redundantDeleted++;
                                List<Child> copies =
                                        cloudFilesAll.get(ch.name);
                                if (copies != null)
                                    copies.removeIf(c ->
                                            c.docId.equals(ch.docId));
                                cloudFileByName.put(ch.name, existing);
                            } else kept++;
                        } catch (Exception e) {
                            if (operationCancelled()) throw e;
                            kept++;
                        }
                    } else {
                        kept++;
                        result.note = appendNote(result.note,
                                "《" + ch.name + "》在 " + canonical.name
                                + " 與 " + dup.name
                                + " 都有但大小不同，兩份都保留");
                    }
                    continue;
                }
                try {
                    Uri movedUri = moveDocumentCancellable(ch.uri,
                            dup.uri, canonical.uri,
                            "搬移雲端書籍《" + ch.name + "》到 "
                            + canonical.name + "…");
                    if (movedUri == null) {
                        kept++;
                        continue;
                    }
                    // Adopt post-move identity everywhere this
                    // sync already references the file.
                    String newDocId = DocumentsContract
                            .getDocumentId(movedUri);
                    for (List<Child> copies : cloudFilesAll.values())
                        for (Child c : copies)
                            if (c.docId.equals(ch.docId)) {
                                c.docId = newDocId;
                                c.parentDocId = canonical.docId;
                                c.uri = DocumentsContract
                                        .buildDocumentUriUsingTree(
                                                tree, newDocId);
                            }
                    ch.docId = newDocId;
                    ch.parentDocId = canonical.docId;
                    ch.uri = DocumentsContract
                            .buildDocumentUriUsingTree(tree, newDocId);
                    canonicalByName.put(ch.name, ch);
                    cloudFileByName.put(ch.name, ch);
                    moved++;
                } catch (Exception e) {
                    if (operationCancelled()) throw e;
                    kept++;
                    result.note = appendNote(result.note,
                            "《" + ch.name + "》從 " + dup.name
                            + " 搬移失敗（" + e.getMessage()
                            + "），保留原處合併讀取，下次同步再試");
                }
            }
            // Delete the duplicate folder only once a fresh
            // listing proves it empty.
            boolean removed = false;
            try {
                if (listChildren(tree, dup.docId,
                        "確認雲端 " + dup.name + " 已搬空…").isEmpty()
                        && deleteDocumentCancellable(dup.uri,
                                "刪除已搬空的雲端 " + dup.name
                                + " 資料夾…")) {
                    removed = true;
                    foldersRemoved++;
                }
            } catch (Exception e) {
                if (operationCancelled()) throw e;
            }
            if (!removed) remainingDirs.add(dup);
        }
        booksDirs.clear();
        booksDirs.addAll(remainingDirs);
        if (moved > 0 || redundantDeleted > 0 || foldersRemoved > 0)
            result.note = appendNote(result.note,
                    "雲端重複 books 資料夾已自動合併：搬移 " + moved
                    + " 本到 " + canonical.name
                    + (redundantDeleted > 0
                            ? "、刪除重複副本 " + redundantDeleted + " 本"
                            : "")
                    + (foldersRemoved > 0
                            ? "、移除空資料夾 " + foldersRemoved + " 個"
                            : "")
                    + (kept > 0
                            ? "；另有 " + kept
                                    + " 項保留原處合併讀取"
                            : ""));
        else if (kept > 0)
            result.note = appendNote(result.note,
                    "雲端重複 books 資料夾本次未能自動合併，"
                    + "已合併讀取（書不會遺失），下次同步再試");
    }

    /** Re-list the cloud folders ONCE after a batch of uploads
     *  and confirm each finished upload is really there
     *  (SyncCore.confirmUploadedFiles). Confirmed uploads count
     *  as uploaded and adopt the confirmed cloud name; ones not
     *  visible yet (Drive propagation delay) count as
     *  uploadUnconfirmed with the same 未確認 message as the old
     *  per-book confirmation — the sync reports 未完全成功 and
     *  the next sync reconciles instead of re-uploading. A
     *  folder listing that fails contributes no names (its
     *  uploads simply stay unconfirmed this round); a cancel
     *  during the listing still stops the sync. */
    private void confirmUploadedBatch(Uri tree, String rootDocId,
            List<Child> booksDirs, Child uploadDir,
            List<SyncCore.Record> pendingConfirm, Result result) {
        List<String> names = new ArrayList<>();
        List<Child> dirs = new ArrayList<>(booksDirs);
        if (uploadDir != null && !dirs.contains(uploadDir))
            dirs.add(uploadDir);
        for (Child dir : dirs) {
            try {
                for (Child ch : listChildren(tree, dir.docId,
                        "上傳後確認雲端清單…"))
                    names.add(ch.name);
            } catch (SyncOperation.CancelledException e) {
                throw new IllegalStateException(e);
            } catch (Exception ignored) {}
        }
        try {
            for (Child ch : listChildren(tree, rootDocId,
                    "上傳後確認雲端清單…"))
                if (ch.name.startsWith(FALLBACK_PREFIX))
                    names.add(ch.name.substring(FALLBACK_PREFIX.length()));
        } catch (SyncOperation.CancelledException e) {
            throw new IllegalStateException(e);
        } catch (Exception ignored) {}
        checkpointUnchecked();
        SyncCore.UploadConfirmPlan confirm =
                SyncCore.confirmUploadedFiles(pendingConfirm, names);
        for (int i = 0; i < pendingConfirm.size(); i++) {
            SyncCore.Record r = pendingConfirm.get(i);
            String confirmed = confirm.confirmedNames.get(i);
            if (confirmed != null) {
                r.cloudFile = confirmed;
                result.uploaded++;
            } else {
                result.uploadUnconfirmed++;
                result.skippedTitles.add(r.title
                        + "（上傳後雲端清單未確認，請稍後再同步一次）");
            }
        }
    }

    // ---------- duplicate downloaded copies: check + cleanup ----------
    //
    // Kang: a book already in the original library must not
    // also sit downloaded in the local sync directory wasting
    // space. Sync scans the original paths first and SyncCore
    // downloads only when no readable local file exists, so
    // the remaining waste is copies downloaded BEFORE the
    // original copy was added. Settings shows how much they
    // occupy and one tap deletes only those sync-directory
    // copies; the original is never touched and records are
    // repointed at it first.

    /** Duplicate-check outcome for the settings display. */
    public static class DuplicateReport {
        public final List<LocalDirs.DuplicateCopy> copies =
                new ArrayList<>();
        public long bytes = 0;
        public String note = "";
    }

    /** Duplicate-cleanup outcome. */
    public static class DuplicateCleanup {
        public int deleted = 0;
        public long bytes = 0;
        public int failed = 0;
        public String note = "";
    }

    /** Content hash of a found file, using the scan hash cache
     *  (docKey -> hash|size|modified) when it still matches. */
    private String hashChildCached(Child ch, JSONObject cache) {
        beginStep("檢查書籍內容：《" + ch.name + "》");
        String docKey = ch.uri.getAuthority() + "|" + ch.docId;
        try {
            String[] parts = cache.optString(docKey, "").split("\\|");
            if (parts.length == 3 && SyncCore.isHashId(parts[0])
                    && Long.parseLong(parts[1]) == ch.size
                    && Long.parseLong(parts[2]) == ch.modified)
                return parts[0];
        } catch (Exception ignored) {}
        try (InputStream is = openIn(ch.uri)) {
            String hash = hashStream(is);
            try {
                cache.put(docKey,
                        hash + "|" + ch.size + "|" + ch.modified);
            } catch (Exception ignored) {}
            return hash;
        } catch (Exception e) {
            if (operationCancelled())
                throw new IllegalStateException(e);
            return null;
        }
    }

    /** Every supported book currently in the original-library
     *  paths, by content hash (first copy wins). Read-only. */
    private Map<String, Child> originalInventory() {
        Map<String, Child> byHash = new LinkedHashMap<>();
        JSONObject cache;
        try {
            cache = new JSONObject(
                    prefs.getString("localScanCache", "{}"));
        } catch (Exception e) { cache = new JSONObject(); }
        List<Child> found = new ArrayList<>();
        for (Uri path : getOriginalPaths()) {
            try {
                if (isTreePath(path)) {
                    collectTree(path,
                            DocumentsContract.getTreeDocumentId(path),
                            describeOriginalPath(path),
                            BookFormats.hasComicFolder(
                                    DocumentsContract.getTreeDocumentId(path)),
                            found::add, new HashSet<>(), 0, new int[1]);
                } else {
                    Child one = querySingleFile(path);
                    if (one != null) found.add(one);
                }
            } catch (Exception e) {
                if (operationCancelled())
                    throw new IllegalStateException(e);
                // One inaccessible path must not block the rest.
            }
        }
        for (Child ch : found) {
            checkpointUnchecked();
            heartbeat();
            String format = BookFormats.fromName(ch.name);
            if (format.isEmpty()) format = BookFormats.fromMime(ch.mime);
            if (format.isEmpty() || "doc".equals(format)) continue;
            if (BookFormats.isSystemLogFile(ch.name)) continue;
            if (SyncCore.isDirectoryMime(ch.mime)) continue;
            String hash = hashChildCached(ch, cache);
            if (hash != null && !byHash.containsKey(hash))
                byHash.put(hash, ch);
        }
        prefs.edit().putString("localScanCache",
                cache.toString()).apply();
        return byHash;
    }

    /** Top-level files in the download areas: the picked local
     *  sync directory (skipped entirely if it somehow overlaps
     *  the original library — cleanup must never delete an
     *  original) plus the internal books/ folder where
     *  downloads land by default / on fallback. */
    private List<Child> downloadAreaFiles(DuplicateReport report) {
        List<Child> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Uri syncTree = getLocalSyncDirUri();
        if (syncTree != null) {
            if (syncDirConflictsOriginal()) {
                report.note = appendNote(report.note,
                        "本地同步目錄與原始書庫重疊，已略過該目錄"
                        + "（不會刪除原始書庫的檔案），請重新設定"
                        + "兩個分開的目錄");
            } else {
                try {
                    String rootDocId = DocumentsContract
                            .getTreeDocumentId(syncTree);
                    for (Child ch : listChildren(syncTree, rootDocId,
                            "列舉本地同步目錄…")) {
                        checkpointUnchecked();
                        heartbeat();
                        if (SyncCore.isDirectoryMime(ch.mime)) continue;
                        if (seen.add(ch.uri.toString())) out.add(ch);
                    }
                } catch (Exception e) {
                    if (operationCancelled())
                        throw new IllegalStateException(e);
                    report.note = appendNote(report.note,
                            "本地同步目錄無法存取，已略過："
                            + e.getMessage());
                }
            }
        }
        File dir = new File(ctx.getFilesDir(), BOOKS_DIR);
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (!f.isFile()) continue;
                Child ch = new Child();
                ch.docId = f.getAbsolutePath();
                ch.name = f.getName();
                ch.size = f.length();
                ch.modified = f.lastModified();
                ch.uri = Uri.fromFile(f);
                if (seen.add(ch.uri.toString())) out.add(ch);
            }
        }
        return out;
    }

    /**
     * Find downloaded copies that duplicate a book proven
     * present in the original library. Scans the original
     * paths first (repointing records at the original copies),
     * then hashes only plausible download-area files (same
     * size as an original book, or a name embedding its hash).
     * Blocking; background thread only.
     */
    public DuplicateReport findSyncDuplicates() {
        SyncOperation.Control implicit =
                beginImplicitOperation("檢查重複副本");
        boolean acquired = false;
        try {
            acquired = acquireScanLock();
            return findSyncDuplicatesLocked();
        } catch (SyncOperation.CancelledException e) {
            DuplicateReport report = new DuplicateReport();
            SyncOperation.Control c = CURRENT_OPERATION.get();
            report.note = c == null ? e.getMessage()
                    : SyncOperation.cancelledStatus(c, false);
            return report;
        } catch (IllegalStateException e) {
            if (e.getCause() instanceof
                    SyncOperation.CancelledException) {
                DuplicateReport report = new DuplicateReport();
                SyncOperation.Control c = CURRENT_OPERATION.get();
                report.note = c == null ? e.getCause().getMessage()
                        : SyncOperation.cancelledStatus(c, false);
                return report;
            }
            throw e;
        } finally {
            releaseScanLock(acquired);
            endImplicitOperation(implicit);
        }
    }

    private DuplicateReport findSyncDuplicatesLocked() {
        DuplicateReport report = new DuplicateReport();
        if (getOriginalPaths().isEmpty()) {
            report.note = "尚未加入原始書庫路徑，無法判斷哪些"
                    + "下載副本是重複的";
            return report;
        }
        scanOriginalDir();
        Map<String, Child> originals = originalInventory();
        if (originals.isEmpty()) {
            report.note = "原始書庫路徑裡沒有找到可讀的書，"
                    + "無法判斷重複副本（下載副本先保留）";
            return report;
        }
        Map<String, String> originalUriByHash = new HashMap<>();
        Set<Long> originalSizes = new HashSet<>();
        Set<String> originalPrefixes = new HashSet<>();
        for (Map.Entry<String, Child> e : originals.entrySet()) {
            originalUriByHash.put(e.getKey(),
                    e.getValue().uri.toString());
            originalSizes.add(e.getValue().size);
            originalPrefixes.add(e.getKey().substring(0, 12));
        }
        List<LocalDirs.DuplicateCopy> candidates = new ArrayList<>();
        for (Child ch : downloadAreaFiles(report)) {
            String prefix = SyncCore.hashPrefixOfCloudFile(ch.name);
            boolean plausible = originalSizes.contains(ch.size)
                    || (prefix != null
                    && originalPrefixes.contains(prefix))
                    || originals.containsKey(stripExt(ch.name));
            if (!plausible) continue;
            beginStep("檢查下載副本：《" + ch.name + "》");
            String hash;
            try (InputStream is = openIn(ch.uri)) {
                hash = hashStream(is);
            } catch (Exception unreadable) {
                if (operationCancelled())
                    throw new IllegalStateException(unreadable);
                continue; // cannot prove duplicate: hands off
            }
            LocalDirs.DuplicateCopy c = new LocalDirs.DuplicateCopy();
            c.uri = ch.uri.toString();
            c.name = ch.name;
            c.size = ch.size;
            c.hash = hash;
            Child original = originals.get(hash);
            c.title = original == null ? stripExt(ch.name)
                    : LocalDirs.candidateTitle(original.name);
            candidates.add(c);
        }
        report.copies.addAll(LocalDirs.duplicateCopies(
                originalUriByHash, candidates));
        for (LocalDirs.DuplicateCopy c : report.copies)
            report.bytes += c.size;
        return report;
    }

    /** True if a SAF uri sits inside any original-library path
     *  (cleanup must never delete there, whatever the report
     *  said when it was built). */
    private boolean uriInsideOriginal(Uri uri) {
        if (uri == null || "file".equals(uri.getScheme()))
            return false;
        for (Uri original : getOriginalPaths()) {
            if (uri.equals(original)) return true;
            if (LocalDirs.conflicts(uri.getAuthority(),
                    docIdOf(uri), original.getAuthority(),
                    docIdOf(original)))
                return true;
        }
        return false;
    }

    /**
     * Delete duplicate downloaded copies, keeping the
     * originals. Every copy is re-verified right before
     * deletion: the original file is rehashed fresh and must
     * still hold the same content, the copy is rehashed and
     * must still match, and the copy must not sit inside the
     * original library. Library records for the book are
     * repointed at the original copy before the duplicate is
     * removed, so nothing is left pointing at a deleted file.
     * Blocking; background thread only.
     */
    public DuplicateCleanup deleteSyncDuplicates(
            List<LocalDirs.DuplicateCopy> copies) {
        SyncOperation.Control implicit =
                beginImplicitOperation("清理重複副本");
        boolean acquired = false;
        try {
            acquired = acquireScanLock();
            return deleteSyncDuplicatesLocked(copies);
        } catch (SyncOperation.CancelledException e) {
            DuplicateCleanup result = new DuplicateCleanup();
            result.failed = copies == null ? 0 : copies.size();
            SyncOperation.Control c = CURRENT_OPERATION.get();
            result.note = c == null ? e.getMessage()
                    : SyncOperation.cancelledStatus(c, false);
            return result;
        } catch (IllegalStateException e) {
            if (e.getCause() instanceof
                    SyncOperation.CancelledException) {
                DuplicateCleanup result = new DuplicateCleanup();
                result.failed = copies == null ? 0 : copies.size();
                SyncOperation.Control c = CURRENT_OPERATION.get();
                result.note = c == null
                        ? e.getCause().getMessage()
                        : SyncOperation.cancelledStatus(c, false);
                return result;
            }
            throw e;
        } finally {
            releaseScanLock(acquired);
            endImplicitOperation(implicit);
        }
    }

    private DuplicateCleanup deleteSyncDuplicatesLocked(
            List<LocalDirs.DuplicateCopy> copies) {
        DuplicateCleanup result = new DuplicateCleanup();
        if (copies == null || copies.isEmpty()) return result;
        Map<String, Child> originals = originalInventory();
        List<BookStore.Book> books = store.load();
        boolean booksChanged = false;
        for (LocalDirs.DuplicateCopy copy : copies) {
            beginStep("清理重複副本：《" + copy.name + "》");
            try {
                Child original = originals.get(copy.hash);
                if (original == null)
                    throw new IOException("原始副本已不在");
                if (original.uri.toString().equals(copy.uri))
                    throw new IOException("與原始副本同一檔案");
                Uri copyUri = Uri.parse(copy.uri);
                if (uriInsideOriginal(copyUri))
                    throw new IOException("位於原始書庫內，不刪除");
                String originalHash;
                try (InputStream is = openIn(original.uri)) {
                    originalHash = hashStream(is);
                }
                if (!copy.hash.equals(originalHash))
                    throw new IOException("原始檔案內容已改變");
                String copyHash;
                try (InputStream is = openIn(copyUri)) {
                    copyHash = hashStream(is);
                }
                if (!copy.hash.equals(copyHash))
                    throw new IOException("副本內容已改變");
                // Repoint records at the original copy first.
                // Exact evidence only (same hash, or pointing at
                // the copy being deleted): a same-title+size
                // different edition must not be repointed.
                for (BookStore.Book b : books) {
                    if (copy.hash.equals(b.hash)
                            || copy.uri.equals(b.uri)) {
                        if (!original.uri.toString().equals(b.uri)) {
                            b.uri = original.uri.toString();
                            booksChanged = true;
                        }
                    }
                }
                boolean deleted;
                if ("file".equals(copyUri.getScheme())) {
                    checkpoint();
                    deleted = new File(copyUri.getPath()).delete();
                    checkpoint();
                    heartbeat();
                } else {
                    deleted = deleteDocumentCancellable(copyUri,
                            "刪除重複副本：《" + copy.name + "》");
                }
                if (!deleted) throw new IOException("provider 拒絕刪除");
                result.deleted++;
                result.bytes += copy.size;
            } catch (Exception e) {
                if (operationCancelled()) {
                    if (booksChanged) store.save(books);
                    throw new IllegalStateException(e);
                }
                result.failed++;
            }
        }
        if (booksChanged) store.save(books);
        return result;
    }


    /** Explicit one-book download (user tapped a 未下載 book):
     *  bypasses 漫畫完全不同步 for this book only — the file is
     *  fetched, but no cloud progress is written and nothing is
     *  uploaded, so the no-sync rule otherwise stands. With
     *  force=true a proven-bad cloud file marker is cleared and
     *  the transfer is retried once at the user's request.
     *  Blocking; call from a background thread. The returned
     *  Result carries ok/downloaded, or downloadFailures with
     *  the plain-language reason. */
    public Result downloadSingleBook(BookStore.Book book, boolean force,
                                     ProgressListener progress) {
        return downloadSingleBook(newSyncHandle("單本下載"),
                book, force, progress);
    }

    public Result downloadSingleBook(SyncHandle handle,
                                     BookStore.Book book, boolean force,
                                     ProgressListener progress) {
        Result result = new Result();
        executeSyncOperation(handle, progress, false, false, result,
                () -> downloadSingleBookLocked(
                        book, force, progress, result));
        if ((result.cancelled || result.timedOut || result.busy)
                && result.downloadFailures.isEmpty()
                && result.status != null && !result.status.isEmpty())
            result.downloadFailures.add(result.status);
        return result;
    }

    /** Cloud book files by bare name for a one-book operation
     *  (single download / streaming fetch): every books/
     *  folder including "books (1)"-style duplicates, plus
     *  root fallback files. Read-only: no consolidation or
     *  cleanup — tapping one book must not trigger shelf-wide
     *  cloud housekeeping; the next full sync does that. */
    private Map<String, Child> listCloudBookFiles(Uri tree,
            String rootDocId) throws Exception {
        List<Child> rootChildren = listChildren(tree, rootDocId,
                "列舉雲端同步資料夾…");
        Map<String, Child> cloudFileByName = new LinkedHashMap<>();
        for (Child ch : rootChildren) {
            if (SyncCore.isBooksDirName(ch.name)
                    && (SyncCore.isDirectoryMime(ch.mime)
                    || ch.mime == null || ch.mime.isEmpty())) {
                for (Child f : listChildren(tree, ch.docId,
                        "列舉雲端 books/ 資料夾…"))
                    cloudFileByName.put(f.name, f);
            } else if (ch.name.startsWith(FALLBACK_PREFIX)) {
                cloudFileByName.put(ch.name.substring(
                        FALLBACK_PREFIX.length()), ch);
            }
        }
        return cloudFileByName;
    }

    /** The cloud file for one record: prefer a name whose
     *  embedded hash prefix matches the record hash (the
     *  recorded cloudFile may point at another edition), then
     *  the recorded name, then any hash-prefix match. */
    private static Child findCloudChild(SyncCore.Record r,
            Map<String, Child> cloudFileByName) {
        Child cloud = null;
        if (r.hash.length() >= 12)
            for (Map.Entry<String, Child> e
                    : cloudFileByName.entrySet())
                if (r.hash.startsWith(String.valueOf(
                        SyncCore.hashPrefixOfCloudFile(
                                e.getKey())))) {
                    cloud = e.getValue();
                    break;
                }
        if (cloud == null)
            cloud = cloudFileByName.get(r.cloudFile);
        if (cloud == null)
            cloud = cloudFileByName.get(SyncCore.findCloudFile(
                    r, new ArrayList<>(cloudFileByName.keySet())));
        return cloud;
    }

    private void downloadSingleBookLocked(BookStore.Book book,
            boolean force, ProgressListener progress, Result result)
            throws Exception {
            try {
                Uri tree = getFolderUri();
                if (tree == null) throw new IOException(
                        "尚未選擇同步資料夾");
                stage(progress, 3, "清理上次未完成的傳輸暫存檔…");
                cleanupPendingTransfers(result);
                stage(progress, 5, "連接雲端資料夾…");
                String rootDocId = DocumentsContract.getTreeDocumentId(tree);
                Map<String, Child> cloudFileByName =
                        listCloudBookFiles(tree, rootDocId);
                SyncCore.Record r = book.toRecord();
                Child cloud = findCloudChild(r, cloudFileByName);
                if (cloud == null) {
                    result.downloadFailures.add("《" + book.title
                            + "》雲端只有紀錄、沒有書檔"
                            + "（請在有這本書的裝置同步上傳，"
                            + "或確認兩台選的是同一個雲端資料夾）");
                    result.status = result.downloadFailures.get(0);
                    return;
                }
                Set<String> bad = loadBadCloudFiles();
                boolean knownBad = SyncCore.isBadCloudFile(bad, r.hash,
                        cloud.name, cloud.size, cloud.modified)
                        || SyncCore.cloudFileHashMismatch(r.hash, cloud.name);
                if (knownBad && !force) {
                    result.downloadFailures.add("《" + book.title
                            + "》雲端檔損壞（內容與紀錄不一致），"
                            + "已標記跳過不再自動重試；"
                            + "請在上傳裝置重新同步修復，"
                            + "或強制重新下載");
                    result.status = result.downloadFailures.get(0);
                    return;
                }
                if (knownBad) {
                    bad.remove(SyncCore.badCloudFileKey(r.hash,
                            cloud.name, cloud.size, cloud.modified));
                    saveBadCloudFiles(bad);
                }
                stage(progress, 10, "下載《" + book.title + "》…");
                Downloaded downloaded;
                try {
                    downloaded = downloadBook(r, cloud, progress,
                            10, 95, 1, 1, result);
                } catch (HashMismatchException e) {
                if (operationCancelled()) throw e;
                    bad.add(SyncCore.badCloudFileKey(r.hash,
                            cloud.name, cloud.size, cloud.modified));
                    saveBadCloudFiles(bad);
                    throw e;
                }
                List<BookStore.Book> books = store.load();
                for (BookStore.Book b : books) {
                    if (!SyncCore.sameBook(b.toRecord(), r)) continue;
                    b.uri = downloaded.uri;
                    if (!downloaded.hash.isEmpty()) b.hash = downloaded.hash;
                    b.cloudFile = cloud.name;
                }
                store.save(books);
                book.uri = downloaded.uri;
                if (!downloaded.hash.isEmpty()) book.hash = downloaded.hash;
                book.cloudFile = cloud.name;
                result.downloaded = 1;
                result.ok = true;
                result.status = "已下載《" + book.title + "》";
                stage(progress, 100, result.status);
                return;
            } catch (HashMismatchException e) {
                if (operationCancelled()) throw e;
                result.downloadFailures.add("《" + book.title
                        + "》雲端檔損壞（下載內容與紀錄不一致，"
                        + "已刪除）；請在上傳裝置重新同步修復雲端檔");
                result.status = result.downloadFailures.get(0);
                return;
            } catch (Exception e) {
                if (operationCancelled()) throw e;
                result.downloadFailures.add("《" + book.title
                        + "》下載失敗：" + e.getMessage());
                result.status = result.downloadFailures.get(0);
                return;
            }
    }

    /** 串流模式 tap-to-read fetch: download just this book
     *  into the app cache dir (streaming/) and return its
     *  file uri in Result.streamingCacheUri. Nothing is
     *  persisted as a local book: the store record keeps no
     *  uri, progress sync is untouched, and the caller deletes
     *  the cache copy when the book is closed (clearStreaming
     *  Cache). The whole book is fetched before opening —
     *  SAF gives no range-read guarantee (Drive may download
     *  the whole file behind openInputStream anyway), so this
     *  first version is honest whole-book-to-cache, not page
     *  streaming. Known-bad cloud files behave exactly like
     *  single download (marked, skipped, force retries).
     *  Blocking; call from a background thread. */
    public Result fetchStreamingBook(SyncHandle handle,
            BookStore.Book book, boolean force,
            ProgressListener progress) {
        Result result = new Result();
        executeSyncOperation(handle, progress, false, false, result,
                () -> fetchStreamingBookLocked(
                        book, force, progress, result));
        if ((result.cancelled || result.timedOut || result.busy)
                && result.downloadFailures.isEmpty()
                && result.status != null && !result.status.isEmpty())
            result.downloadFailures.add(result.status);
        return result;
    }

    private void fetchStreamingBookLocked(BookStore.Book book,
            boolean force, ProgressListener progress, Result result)
            throws Exception {
        try {
            String unsupported = SyncCore
                    .streamingUnsupportedReason(book.format);
            if (unsupported != null) {
                result.downloadFailures.add("《" + book.title
                        + "》" + unsupported);
                result.status = result.downloadFailures.get(0);
                return;
            }
            Uri tree = getFolderUri();
            if (tree == null) throw new IOException(
                    "尚未選擇同步資料夾");
            stage(progress, 3, "清理上次未完成的傳輸暫存檔…");
            cleanupPendingTransfers(result);
            stage(progress, 5, "連接雲端資料夾…");
            String rootDocId =
                    DocumentsContract.getTreeDocumentId(tree);
            Map<String, Child> cloudFileByName =
                    listCloudBookFiles(tree, rootDocId);
            SyncCore.Record r = book.toRecord();
            Child cloud = findCloudChild(r, cloudFileByName);
            if (cloud == null) {
                result.downloadFailures.add("《" + book.title
                        + "》雲端只有紀錄、沒有書檔"
                        + "（請在有這本書的裝置同步上傳，"
                        + "或確認兩台選的是同一個雲端資料夾）");
                result.status = result.downloadFailures.get(0);
                return;
            }
            Set<String> bad = loadBadCloudFiles();
            boolean knownBad = SyncCore.isBadCloudFile(bad, r.hash,
                    cloud.name, cloud.size, cloud.modified)
                    || SyncCore.cloudFileHashMismatch(
                            r.hash, cloud.name);
            if (knownBad && !force) {
                result.downloadFailures.add("《" + book.title
                        + "》雲端檔損壞（內容與紀錄不一致），"
                        + "已標記跳過不再自動重試；"
                        + "請在上傳裝置重新同步修復，"
                        + "或強制重新抓取");
                result.status = result.downloadFailures.get(0);
                return;
            }
            if (knownBad) {
                bad.remove(SyncCore.badCloudFileKey(r.hash,
                        cloud.name, cloud.size, cloud.modified));
                saveBadCloudFiles(bad);
            }
            stage(progress, 10, "抓取《" + book.title + "》到暫存…");
            Downloaded fetched;
            try {
                fetched = fetchBookToStreamingCache(
                        r, cloud, progress, result);
            } catch (HashMismatchException e) {
                if (operationCancelled()) throw e;
                bad.add(SyncCore.badCloudFileKey(r.hash,
                        cloud.name, cloud.size, cloud.modified));
                saveBadCloudFiles(bad);
                throw e;
            }
            // Identity only: fill hash/cloudFile on the record
            // so progress/annotations key correctly. The uri
            // is NOT stored — BookStore would strip a cache uri
            // anyway, but not writing it is the primary rule.
            if (!fetched.hash.isEmpty()
                    && book.hash.isEmpty()) {
                List<BookStore.Book> books = store.load();
                for (BookStore.Book b : books) {
                    if (!SyncCore.sameBook(b.toRecord(), r))
                        continue;
                    if (b.hash.isEmpty()) b.hash = fetched.hash;
                    if (b.cloudFile.isEmpty())
                        b.cloudFile = cloud.name;
                }
                store.save(books);
                book.hash = fetched.hash;
            }
            if (book.cloudFile.isEmpty())
                book.cloudFile = cloud.name;
            result.streamingCacheUri = fetched.uri;
            result.streamingHash = fetched.hash;
            result.downloaded = 1;
            result.ok = true;
            result.status = "已抓取《" + book.title + "》到暫存";
            stage(progress, 100, result.status);
        } catch (HashMismatchException e) {
            if (operationCancelled()) throw e;
            result.downloadFailures.add("《" + book.title
                    + "》雲端檔損壞（抓取內容與紀錄不一致，"
                    + "已刪除暫存）；請在上傳裝置重新同步修復雲端檔");
            result.status = result.downloadFailures.get(0);
        } catch (Exception e) {
            if (operationCancelled()) throw e;
            result.downloadFailures.add("《" + book.title
                    + "》抓取失敗：" + e.getMessage());
            result.status = result.downloadFailures.get(0);
        }
    }

    /** Fetch one cloud book into cache/streaming/<hash>.<ext>:
     *  temp name + hash verify + rename, same discipline as a
     *  real download, but the destination is disposable cache
     *  and any previous streamed book is cleared first (only
     *  one streamed book exists at a time). A complete,
     *  hash-verified copy left by a crash is reused instead of
     *  re-fetching; a size/hash mismatch is deleted and
     *  re-fetched. Space check is best-effort: cache dirs can
     *  be purged by the system under pressure, which surfaces
     *  as a reader open failure, never data loss. */
    private Downloaded fetchBookToStreamingCache(SyncCore.Record r,
            Child cloud, ProgressListener progress, Result result)
            throws Exception {
        File dir = streamingCacheDir();
        String name = SyncCore.streamingCacheFileName(r);
        clearStreamingCache(name);
        File dest = new File(dir, name);
        if (dest.isFile() && dest.length() > 0
                && (r.size <= 0 || dest.length() == r.size)) {
            String existing;
            beginStep("檢查暫存書籍《" + r.title + "》…");
            try (InputStream is = new FileInputStream(dest)) {
                existing = hashStream(is);
            }
            if (r.hash.isEmpty() || r.hash.equals(existing)) {
                Downloaded d = new Downloaded();
                d.uri = Uri.fromFile(dest).toString();
                d.hash = existing;
                return d;
            }
            dest.delete();
        } else if (dest.exists()) {
            dest.delete();
        }
        long need = cloud.size > 0 ? cloud.size : r.size;
        if (need > 0 && dir.getUsableSpace() > 0
                && dir.getUsableSpace() < need)
            throw new IOException("裝置暫存空間不足（需要約 "
                    + mb(need) + "），請清出空間或改用單本下載");
        File tmp = new File(dir, tempTransferName(name,
                TEMP_MARKER_DOWNLOADING));
        registerPendingCleanup(Uri.fromFile(tmp));
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        beginStep("開啟雲端書檔《" + r.title + "》…");
        try (InputStream is = openIn(cloud.uri);
             OutputStream os = new FileOutputStream(tmp)) {
            copyStream(is, os, need, md, progress, 10, 95,
                    "抓取《" + r.title + "》到暫存");
        } catch (Exception e) {
            if (!operationCancelled()) {
                tmp.delete();
                clearPendingCleanup(Uri.fromFile(tmp));
            }
            throw e;
        }
        String fetchedHash = hexOf(md.digest());
        if (!r.hash.isEmpty() && !r.hash.equals(fetchedHash)) {
            tmp.delete();
            clearPendingCleanup(Uri.fromFile(tmp));
            throw new HashMismatchException();
        }
        beginStep("完成暫存抓取《" + r.title + "》…");
        checkpoint();
        if (dest.exists()) dest.delete();
        if (!tmp.renameTo(dest)) {
            tmp.delete();
            clearPendingCleanup(Uri.fromFile(tmp));
            throw new IOException("無法存入暫存");
        }
        clearPendingCleanup(Uri.fromFile(tmp));
        checkpoint();
        heartbeat();
        Downloaded d = new Downloaded();
        d.uri = Uri.fromFile(dest).toString();
        d.hash = fetchedHash;
        return d;
    }

    /** A downloaded book: where it landed + its verified content hash
     *  (filled in here for orphan cloud files whose full hash was not
     *  known before download). */
    private static class Downloaded {
        String uri = "";
        String hash = "";
    }

    /** Downloaded bytes do not match the record hash: the
     *  cloud file is corrupt or a different edition's file.
     *  Distinct from transient failures so the caller can
     *  mark the cloud file bad and stop retrying it every
     *  sync (Kang: 《英倫魔法師1-3》 failed forever). */
    private static class HashMismatchException extends IOException {
        HashMismatchException() {
            super("下載檔案雜湊不一致，已刪除");
        }
    }

    /** Proven-bad cloud files (SyncCore.badCloudFileKey set),
     *  persisted across syncs; a changed cloud file keys
     *  differently and is retried. */
    private Set<String> loadBadCloudFiles() {
        Set<String> out = new HashSet<>();
        String raw = safePrefString("badCloudFiles");
        if (!raw.isEmpty())
            for (String line : raw.split("\n"))
                if (!line.trim().isEmpty()) out.add(line.trim());
        return out;
    }

    private void saveBadCloudFiles(Set<String> markers) {
        List<String> lines = new ArrayList<>(markers);
        Collections.sort(lines);
        prefs.edit().putString("badCloudFiles",
                String.join("\n", lines)).apply();
    }

    /**
     * Download one cloud book into the LOCAL SYNC directory only
     * (user-picked folder, else internal storage) — never into the
     * read-only original library. Existing files are never
     * overwritten: identical content is reused, a same-name file with
     * different content keeps its place and the download is saved
     * under a hash-suffixed name (LocalDirs.chooseDownloadName).
     * The content hash is verified when known.
     */
    private Downloaded downloadBook(SyncCore.Record r, Child cloud,
                                ProgressListener progress, int pctFrom,
                                int pctTo, int index, int total,
                                Result result) throws Exception {
        String label = "下載書籍 " + index + "/" + total + "《" + r.title + "》";
        Uri syncTree = getLocalSyncDirUri();
        if (syncTree != null && syncDirConflictsOriginal()) {
            // Defence in depth: settings should already reject this,
            // but never write downloads into the original library.
            result.note = appendNote(result.note,
                    "本地同步目錄與原始書庫目錄重疊，為避免覆蓋原始書庫，"
                    + "本次下載改存 軟體內，請重新設定兩個分開的目錄");
            syncTree = null;
        }
        if (syncTree != null) {
            Uri created = null;
            try {
                String rootDocId = DocumentsContract.getTreeDocumentId(syncTree);
                Map<String, Child> byName = new LinkedHashMap<>();
                for (Child ch : listChildren(syncTree, rootDocId,
                        "列舉本地同步目錄…"))
                    byName.put(ch.name, ch);
                // Hash only plausible candidate names (desired name,
                // hash-suffixed fallback, numbered variants).
                Map<String, String> existingHashes = new HashMap<>();
                String fallback = SyncCore.cloudFileName(
                        r.title, r.hash, r.format);
                for (Map.Entry<String, Child> e : byName.entrySet()) {
                    String name = e.getKey();
                    boolean candidate = name.equals(r.cloudFile)
                            || name.equals(fallback)
                            || name.startsWith(stripExt(fallback) + "__");
                    if (!candidate) continue;
                    beginStep("檢查本地同步目錄既有檔案「" + name + "」…");
                    try (InputStream is = openIn(e.getValue().uri)) {
                        existingHashes.put(name, hashStream(is));
                    } catch (Exception unreadable) {
                        if (operationCancelled()) throw unreadable;
                        existingHashes.put(name, null); // conflict: keep hands off
                    }
                }
                // Names not hashed above still count as occupied.
                for (String name : byName.keySet())
                    if (!existingHashes.containsKey(name))
                        existingHashes.put(name, null);
                LocalDirs.DownloadChoice choice = LocalDirs.chooseDownloadName(
                        r.cloudFile, r.title, r.hash, r.format, existingHashes);
                if (choice.reuse) {
                    Downloaded d = new Downloaded();
                    d.uri = byName.get(choice.name).uri.toString();
                    d.hash = existingHashes.get(choice.name);
                    return d;
                }
                Uri parent = DocumentsContract.buildDocumentUriUsingTree(
                        syncTree, rootDocId);
                String mime = BookFormats.mimeOf(r.format);
                // Temp name first: a cancel/timeout mid-download
                // must not leave a partial file under the final
                // local name to be mistaken for the book.
                String tempName = tempTransferName(choice.name,
                        TEMP_MARKER_DOWNLOADING);
                created = createDocumentCancellable(parent, mime,
                        tempName, "建立本地下載暫存檔《" + r.title + "》…");
                if (created == null) throw new IOException("無法建立檔案");
                registerPendingCleanup(created);
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                beginStep("開啟雲端書檔《" + r.title + "》…");
                try (InputStream is = openIn(cloud.uri);
                     OutputStream os = openOut(created, "wt",
                             "開啟本地下載檔案《" + r.title + "》…")) {
                    if (os == null) throw new IOException("無法寫入本地同步目錄");
                    copyStream(is, os, r.size, md, progress,
                            pctFrom, pctTo, label);
                }
                String downloadedHash = hexOf(md.digest());
                if (!r.hash.isEmpty() && !r.hash.equals(downloadedHash)) {
                    try {
                        if (deleteDocumentCancellable(created,
                                "刪除下載內容不一致的暫存檔《"
                                        + r.title + "》…"))
                            clearPendingCleanup(created);
                    } catch (Exception cleanup) {
                        if (operationCancelled()) throw cleanup;
                    }
                    throw new HashMismatchException();
                }
                Uri renamed = null;
                try {
                    renamed = renameDocumentCancellable(created,
                            choice.name, "完成本地下載《" + r.title + "》…");
                } catch (Exception e) {
                    if (operationCancelled()) throw e;
                }
                if (renamed != null) {
                    clearPendingCleanup(created);
                    created = renamed;
                } else {
                    // Provider cannot rename: bytes are complete
                    // and hash-verified, keep the temp-named file
                    // as the downloaded book instead of losing it.
                    result.note = appendNote(result.note,
                            "《" + r.title + "》本地同步目錄不支援改名，"
                            + "下載檔保留暫存檔名，仍可閱讀");
                    clearPendingCleanup(created);
                }
                Downloaded d = new Downloaded();
                d.uri = created.toString();
                d.hash = downloadedHash;
                return d;
            } catch (HashMismatchException e) {
                // The cloud bytes themselves are wrong; retrying
                // into internal storage would only download the
                // same bad file again. Let the caller mark it.
                throw e;
            } catch (Exception e) {
                if (operationCancelled()) throw e;
                if (created != null) {
                    try {
                        if (deleteDocumentCancellable(created,
                                "清理下載失敗的本地暫存檔《"
                                        + r.title + "》…"))
                            clearPendingCleanup(created);
                    } catch (Exception cleanup) {
                        if (operationCancelled()) throw cleanup;
                        // Pending marker stays for next sync.
                    }
                }
                result.note = appendNote(result.note,
                        "本地同步目錄無法存取（" + e.getMessage()
                        + "），已改存 軟體內，請重新選擇本地同步目錄"
                        + "（原始書庫不受影響）");
                // fall through to internal storage
            }
        }
        // Default: app internal storage filesDir/books/<hash>.<format>
        // (cloud file name when the hash is not known yet). Same
        // no-overwrite rule as the picked sync directory.
        File dir = new File(ctx.getFilesDir(), BOOKS_DIR);
        if (!dir.exists()) dir.mkdirs();
        // Clean stale internal download temps from an interrupted
        // earlier download (never final book names).
        beginStep("清理軟體內未完成的下載暫存檔…");
        File[] stale = dir.listFiles();
        if (stale != null) {
            for (File f : stale) {
                checkpoint();
                if (f.isFile() && (isTempTransferName(f.getName())
                        || f.getName().contains(".tmp-")))
                    f.delete();
            }
        }
        String desiredName = !r.hash.isEmpty()
                ? r.hash + "." + r.format : r.cloudFile;
        Map<String, String> existingHashes = new HashMap<>();
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                checkpoint();
                if (!f.isFile()) continue;
                String name = f.getName();
                boolean candidate = name.equals(desiredName)
                        || name.equals(r.cloudFile)
                        || name.startsWith(stripExt(SyncCore.cloudFileName(
                                r.title, r.hash, r.format)) + "__");
                if (!candidate) {
                    existingHashes.put(name, null);
                    continue;
                }
                beginStep("檢查軟體內既有檔案「" + name + "」…");
                try (InputStream is = new FileInputStream(f)) {
                    existingHashes.put(name, hashStream(is));
                } catch (Exception unreadable) {
                    if (operationCancelled()) throw unreadable;
                    existingHashes.put(name, null);
                }
            }
        }
        LocalDirs.DownloadChoice choice = LocalDirs.chooseDownloadName(
                desiredName, r.title, r.hash, r.format, existingHashes);
        File dest = new File(dir, choice.name);
        if (choice.reuse) {
            Downloaded d = new Downloaded();
            d.uri = Uri.fromFile(dest).toString();
            d.hash = existingHashes.get(choice.name);
            return d;
        }
        File tmp = new File(dir, tempTransferName(choice.name,
                TEMP_MARKER_DOWNLOADING));
        registerPendingCleanup(Uri.fromFile(tmp));
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        beginStep("開啟雲端書檔《" + r.title + "》…");
        try (InputStream is = openIn(cloud.uri);
             OutputStream os = new FileOutputStream(tmp)) {
            copyStream(is, os, r.size, md, progress, pctFrom, pctTo, label);
        } catch (Exception e) {
            if (!operationCancelled()) {
                tmp.delete();
                clearPendingCleanup(Uri.fromFile(tmp));
            }
            // On cancel/timeout the pending marker stays and the
            // next sync/download cleans the partial temp file.
            throw e;
        }
        String downloadedHash = hexOf(md.digest());
        if (!r.hash.isEmpty() && !r.hash.equals(downloadedHash)) {
            tmp.delete();
            clearPendingCleanup(Uri.fromFile(tmp));
            throw new HashMismatchException();
        }
        if (dest.exists()) {
            // Appeared while downloading: keep both, pick a fresh name
            // instead of overwriting whatever is there.
            existingHashes.put(choice.name, null);
            choice = LocalDirs.chooseDownloadName(
                    desiredName, r.title, r.hash, r.format, existingHashes);
            dest = new File(dir, choice.name);
        }
        beginStep("完成本地下載《" + r.title + "》…");
        checkpoint();
        if (!tmp.renameTo(dest)) {
            tmp.delete();
            clearPendingCleanup(Uri.fromFile(tmp));
            throw new IOException("無法存入軟體內");
        }
        clearPendingCleanup(Uri.fromFile(tmp));
        checkpoint();
        heartbeat();
        Downloaded d = new Downloaded();
        d.uri = Uri.fromFile(dest).toString();
        d.hash = downloadedHash;
        return d;
    }

    private static String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}
