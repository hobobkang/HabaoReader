package com.kang.watermelonreader;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.*;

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
     *  full-sync write). */
    private static final Object SYNC_LOCK = new Object();

    private final Context ctx;
    private final BookStore store;
    private final SharedPreferences prefs;

    public SyncManager(Context ctx, BookStore store) {
        this.ctx = ctx.getApplicationContext();
        this.store = store;
        this.prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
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
     *  tombstones/bookmarks do not propagate. Comics already
     *  in the cloud are left untouched (never auto-deleted).
     *  Default off = sync everything as before. Per-device
     *  setting; local comic records/progress are kept, so
     *  turning it back off resumes normal comic sync. */
    public boolean isComicNoSync() {
        return safePrefBool("comicNoSync");
    }

    public void setComicNoSync(boolean on) {
        prefs.edit().putBoolean("comicNoSync", on).apply();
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
            try (Cursor c = ctx.getContentResolver().query(uri,
                    new String[]{DocumentsContract.Document
                            .COLUMN_DISPLAY_NAME}, null, null, null)) {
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
            Cursor c = ctx.getContentResolver().query(docUri,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                    null, null, null);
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
        if (l != null) {
            try { l.onStage(percent, stage); } catch (Exception ignored) {}
        }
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
        public String status = "";
        public boolean ok = false;
        public int uploaded = 0;
        public int downloaded = 0;
        public int deleted = 0;       // books removed by tombstone
        public int deleteFailed = 0;  // cloud files not yet deleted
        public final List<String> deletedTitles = new ArrayList<>();
        public int progressUpdated = 0;
        public int excludedComics = 0; // 漫畫完全不同步 skipped
        // Diagnostics (v1.7): distinguish "cloud empty" from "already
        // local" from "listing/parse failed" when downloads are 0.
        public int cloudRootEntries = 0;
        public int cloudBooks = 0;      // records in progress JSON
        public int cloudFiles = 0;      // book files in cloud listing
        public int cloudOrphans = 0;    // cloud files without JSON entry
        public int cloudProgressFiles = 0; // progress JSON copies found
        public int localBooks = 0;
        public int localUnreadable = 0;
        public int plannedUploads = 0;
        public int plannedDownloads = 0;
        public int uploadUnconfirmed = 0;
        public final List<String> skippedTitles = new ArrayList<>();
        // v1.11 diagnostics: which progress files were seen (with
        // modification times), which books took cloud progress, and
        // which newer cloud progress was deliberately not applied.
        public final List<String> progressFileDetails = new ArrayList<>();
        public final List<String> progressUpdatedTitles = new ArrayList<>();
        public final List<String> progressNotApplied = new ArrayList<>();
        // v1.12: per-book cloud-vs-local merge decisions, and
        // identity fingerprints so two devices can prove they are
        // really syncing the same folder/file — Drive allows
        // duplicate names, so "HabaoSync1" on both screens does not
        // prove it (Kang's Test/HabaoSync/HabaoSync1 saga).
        public final List<String> progressDecisions = new ArrayList<>();
        public String syncFolderName = "";
        public String syncFolderFingerprint = "";
        // v1.13 SAF identity diagnostics: full authority, tree URI
        // type, masked root documentId and its parsed Drive doc=
        // part (comparable across devices, unlike fingerprints).
        public String safAuthority = "";
        public String safTreeType = "";
        public String safRootDocIdMasked = "";
        public String safRootDriveDocMasked = "";
        public String ownProgressFile = "";
        public String note = ""; // e.g. local-dir fallback explanation
    }

    // ---------- SAF helpers ----------

    private static class Child {
        String docId; String name; String mime; long size; long modified;
        Uri uri;
        /** Name of the folder this file sits in (scan only;
         *  "" elsewhere). Comics take their series name from
         *  it (ComicSeries) — but only from a subfolder: a
         *  loose file directly in the added root folder gets
         *  no series folder, so the root (e.g. Comics) never
         *  becomes one giant series. */
        String parentName = "";
        boolean inSubfolder = false;
    }

    private List<Child> listChildren(Uri tree, String parentDocId) throws Exception {
        List<Child> out = new ArrayList<>();
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                tree, parentDocId);
        Cursor c = ctx.getContentResolver().query(childrenUri, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED},
                null, null, null);
        if (c == null)
            throw new IOException("資料夾列舉失敗（provider 未回傳資料）");
        try {
            while (c.moveToNext()) {
                Child ch = new Child();
                ch.docId = c.getString(0);
                ch.name = c.isNull(1) ? "" : c.getString(1);
                ch.mime = c.isNull(2) ? "" : c.getString(2);
                ch.size = c.isNull(3) ? 0 : c.getLong(3);
                ch.modified = c.isNull(4) ? 0 : c.getLong(4);
                ch.uri = DocumentsContract.buildDocumentUriUsingTree(tree, ch.docId);
                out.add(ch);
            }
        } finally { c.close(); }
        return out;
    }

    private InputStream openIn(Uri uri) throws Exception {
        if ("file".equals(uri.getScheme()))
            return new FileInputStream(new File(uri.getPath()));
        InputStream is = ctx.getContentResolver().openInputStream(uri);
        if (is == null) throw new IOException("無法開啟檔案");
        return is;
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
    public synchronized boolean relocateStaleBook(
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
            } catch (Exception ignored) {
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
        if (!found.hash.isEmpty()) {
            SyncCore.Record r = book.toRecord();
            SyncCore.applyHash(r, found.hash);
            String keepUri = book.uri;
            book.applyRecord(r);
            book.uri = keepUri;
            book.sourceFolder = found.parentFolder;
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
                c.hash = SyncCore.sha256Hex(is);
                scanCache.put(docKey, c.hash + "|" + ch.size
                        + "|" + ch.modified);
                cacheChanged[0] = true;
            } catch (Exception ignored) {
                return; // unreadable candidate: not a relocation
            }
        }
        out.add(c);
    }

    private String readAll(Uri uri) throws Exception {
        try (InputStream is = openIn(uri)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** Copy with throttled progress callbacks; returns bytes copied.
     *  If digest != null it is updated with the copied bytes. */
    private long copyStream(InputStream in, OutputStream out, long totalBytes,
                            MessageDigest digest, ProgressListener progress,
                            int percentFrom, int percentTo, String label)
            throws Exception {
        byte[] buf = new byte[64 * 1024];
        long done = 0;
        long lastReport = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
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
        out.flush();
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

    public synchronized int scanOriginalDir() {
        return scanOriginalDir(Collections.emptySet(), null);
    }

    public synchronized int scanOriginalDir(Set<String> reviveSourceUris) {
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
    public synchronized int scanOriginalDir(Set<String> reviveSourceUris,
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
                                ch -> session.accept(ch, sourcePath),
                                new HashSet<>(), 0, new int[1]);
                    } else {
                        Child one = querySingleFile(path);
                        if (one != null) session.accept(one, sourcePath);
                    }
                    accessible++;
                } catch (Exception e) {
                    // One inaccessible path must not block the rest.
                }
            }
            session.finish();
            if (accessible == 0) return -1;
            return session.changed;
        } catch (Exception e) {
            try { session.finish(); } catch (Exception ignored) {}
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
            if (SyncCore.isDirectoryMime(ch.mime)) return;
            found++;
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
                    hash = SyncCore.sha256Hex(is);
                } catch (Exception e) {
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
                        || folderFixedHashes.contains(scanned.hash))
                    cur.sourceFolder = scanned.sourceFolder;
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
            String parentName, ChildSink sink,
            Set<String> visitedDirs, int depth,
            int[] fileCount) throws Exception {
        if (depth > 12 || fileCount[0] > 20000) return;
        if (!visitedDirs.add(parentDocId)) return;
        for (Child ch : listChildren(tree, parentDocId)) {
            if (SyncCore.isDirectoryMime(ch.mime)) {
                try {
                    collectTree(tree, ch.docId, ch.name, sink,
                            visitedDirs, depth + 1, fileCount);
                } catch (Exception ignored) {
                    // Unreadable subfolder: skip it, keep the rest.
                }
            } else {
                ch.parentName = parentName == null ? "" : parentName;
                ch.inSubfolder = depth > 0;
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
        ch.name = describeOriginalPath(uri);
        ch.mime = ctx.getContentResolver().getType(uri);
        if (ch.mime == null) ch.mime = "";
        try (Cursor c = ctx.getContentResolver().query(uri, new String[]{
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED},
                null, null, null)) {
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
        // Verify readability now so a dead grant counts this path
        // inaccessible instead of silently adding nothing.
        try (InputStream is = openIn(uri)) {
            if (is.read() < 0 && ch.size > 0)
                throw new IOException("檔案讀不到");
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
        String fingerprint = "";
        boolean isEmpty() {
            return books.isEmpty() && tombstones.isEmpty()
                    && annotations.isEmpty() && stats.isEmpty();
        }
    }

    private ProgressWriteSet localProgressWriteSet() {
        boolean excludeComics = isComicNoSync();
        ProgressWriteSet ws = new ProgressWriteSet();
        List<SyncCore.Record> records = new ArrayList<>();
        for (BookStore.Book b : store.load()) {
            SyncCore.Record r = b.toRecord();
            records.add(r);
            if (!excludeComics || !SyncCore.isComicShelf(r))
                ws.books.add(b);
        }
        for (SyncCore.Tombstone t : store.loadTombstones())
            if (!excludeComics || !SyncCore.isComicShelf(t))
                ws.tombstones.add(t);
        for (Annotations.Entry e : store.loadAnnotations())
            if (!excludeComics
                    || !SyncCore.isComicAnnotation(e, records))
                ws.annotations.add(e);
        // Reading stats ride along; comic-shelf entries obey
        // 漫畫完全不同步 like comic progress/bookmarks.
        for (ReadingStats.Entry e : store.loadStats())
            if (!excludeComics || !ReadingStats.isComic(e))
                ws.stats.add(e);
        List<SyncCore.Record> writeRecords = new ArrayList<>();
        for (BookStore.Book b : ws.books) writeRecords.add(b.toRecord());
        ws.fingerprint = SyncCore.progressStateFingerprint(
                writeRecords, ws.tombstones, ws.annotations,
                ws.stats);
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
            List<ReadingStats.Entry> stats) throws Exception {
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
        return out.toString(2).getBytes(StandardCharsets.UTF_8);
    }

    private void writeBytes(Uri uri, byte[] bytes) throws Exception {
        try (OutputStream os = ctx.getContentResolver()
                .openOutputStream(uri, "wt")) {
            if (os == null) throw new IOException("無法寫入同步檔案");
            os.write(bytes);
            os.flush();
        }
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
        Result result;
        synchronized (SYNC_LOCK) {
            result = syncProgressOnlyLocked();
        }
        clearPendingIfSettled();
        return result;
    }

    private Result syncProgressOnlyLocked() {
        Result result = new Result();
        long startedAt = System.currentTimeMillis();
        Uri tree = getFolderUri();
        if (tree == null) {
            result.status = "尚未選擇同步資料夾";
            result.ok = true;
            return result;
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
                return result;
            }
            byte[] bytes = buildProgressBytes(
                    ws.books, ws.tombstones, ws.annotations,
                    ws.stats);
            String ownName = ownProgressFileName();
            Uri writtenUri = null;
            // Fast path: write straight to the remembered own
            // progress file — no cloud listing at all.
            String cachedDocId = safePrefString("ownProgressDocId");
            // Only trust the cached document when it was recorded
            // under the current habao-progress-* name; a pre-rename
            // cache points at watermelon-progress-* and must not be
            // written again.
            if (!cachedDocId.isEmpty() && tree.toString().equals(
                    safePrefString("ownProgressFolder"))
                    && SyncCore.progressCacheMatches(
                            safePrefString("ownProgressFileName"),
                            ownName)) {
                try {
                    Uri uri = DocumentsContract
                            .buildDocumentUriUsingTree(tree, cachedDocId);
                    writeBytes(uri, bytes);
                    writtenUri = uri;
                } catch (Exception ignored) {
                    // Stale cache (file moved/deleted): fall
                    // through to one root listing below.
                }
            }
            if (writtenUri == null) {
                // One root listing only (never books/, never
                // other progress files) to find or create our
                // own progress file.
                String rootDocId =
                        DocumentsContract.getTreeDocumentId(tree);
                Child own = null;
                for (Child ch : listChildren(tree, rootDocId))
                    if (ownName.equals(ch.name)) { own = ch; break; }
                if (own != null) {
                    writeBytes(own.uri, bytes);
                    writtenUri = own.uri;
                } else {
                    Uri parent = DocumentsContract
                            .buildDocumentUriUsingTree(tree, rootDocId);
                    Uri created = DocumentsContract.createDocument(
                            ctx.getContentResolver(), parent,
                            "application/json", ownName);
                    if (created == null)
                        throw new IOException("無法在同步資料夾建立檔案");
                    writeBytes(created, bytes);
                    writtenUri = created;
                }
            }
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
            return result;
        } catch (Exception e) {
            result.status = "關閉增量同步失敗：" + e.getMessage()
                    + "（本機進度已保存，下次開啟完整同步會再寫）";
            result.note = "elapsedMs="
                    + (System.currentTimeMillis() - startedAt);
            setStatus(result.status);
            return result;
        }
    }

    /** Blocking; call from a background thread. Serialized
     *  process-wide with the close-sync service/job so a
     *  reopened app's full sync and a still-running background
     *  progress write cannot interleave. A settled full sync
     *  also clears any pending close-sync marker (next-open
     * retry path). */
    public Result syncNow(ProgressListener progress) {
        Result result;
        synchronized (SYNC_LOCK) {
            result = syncNowLocked(progress);
        }
        clearPendingIfSettled();
        return result;
    }

    private Result syncNowLocked(ProgressListener progress) {
        Result result = new Result();
        final boolean excludeComics = isComicNoSync();
        Uri tree = getFolderUri();
        if (tree == null) {
            result.status = "尚未選擇同步資料夾";
            setStatus(result.status);
            return result;
        }
        try {
            stage(progress, 5, "連接雲端資料夾…");
            String rootDocId = DocumentsContract.getTreeDocumentId(tree);
            final String ownName = ownProgressFileName();
            if (queryDisplayName(DocumentsContract
                    .buildDocumentUriUsingTree(tree, rootDocId)) == null)
                throw new IOException("無法存取雲端資料夾（請確認雲端 App "
                        + "已登入、資料夾權限仍有效），已中止同步（未寫回雲端）");
            List<Child> rootChildren;
            try {
                rootChildren = listChildren(tree, rootDocId);
            } catch (Exception e) {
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
                if (BOOKS_DIR.equals(ch.name)
                        && (SyncCore.isDirectoryMime(ch.mime)
                        || ch.mime == null || ch.mime.isEmpty()))
                    booksDirs.add(ch);
            }
            result.cloudRootEntries = rootChildren.size();
            result.cloudProgressFiles = progressFiles.size();
            String folderName = getFolderDisplayName(tree);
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
                result.note = "原始書庫路徑無法存取，請重新選擇"
                        + "（掃描與上傳可能略過；下載不受影響，"
                        + "仍存入本地同步目錄）。";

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
                    try (InputStream is = openIn(Uri.parse(b.uri))) {
                        readable = is.read() >= 0 || b.size == 0;
                    } catch (Exception ignored) {}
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
                        String hash = SyncCore.sha256Hex(is);
                        SyncCore.applyHash(r, hash);
                        b.applyRecord(r);
                    } catch (Exception e) {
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
                        JSONArray arr = root.optJSONArray("books");
                        if (arr == null) continue;
                        for (int i = 0; i < arr.length(); i++)
                            allRemote.add(BookStore.Book
                                    .fromJson(arr.getJSONObject(i))
                                    .toRecord());
                    } catch (Exception e) {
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
                    for (Child ch : listChildren(tree, dir.docId)) {
                        cloudFileByName.put(ch.name, ch);
                        cloudFilesAll.computeIfAbsent(ch.name,
                                k -> new ArrayList<>()).add(ch);
                    }
                } catch (Exception e) {
                    result.note = appendNote(result.note,
                            "列舉雲端 books/ 資料夾失敗：" + e.getMessage());
                }
            }
            for (Child ch : rootChildren)
                if (ch.name.startsWith(FALLBACK_PREFIX)) {
                    String bare = ch.name.substring(
                            FALLBACK_PREFIX.length());
                    cloudFileByName.put(bare, ch);
                    cloudFilesAll.computeIfAbsent(bare,
                            k -> new ArrayList<>()).add(ch);
                }
            List<String> cloudNames = new ArrayList<>(cloudFileByName.keySet());
            result.cloudFiles = cloudNames.size();

            // Cloud files with no progress-JSON entry (upload wrote the
            // file but not the JSON, JSON lost, ...) must still download.
            List<SyncCore.Record> known = new ArrayList<>(localRecords);
            known.addAll(remoteRecords);
            List<SyncCore.Record> orphans =
                    SyncCore.orphanRecords(cloudNames, known);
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
                if (!excludeComics || !SyncCore.isComicShelf(t))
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
            // Reading stats: union merge, same device+date+book
            // keeps max seconds (no double count). Comic stats
            // are not imported while 漫畫完全不同步 is on.
            List<ReadingStats.Entry> allStats =
                    new ArrayList<>(store.loadStats());
            for (ReadingStats.Entry e : remoteStats)
                if (!excludeComics || !ReadingStats.isComic(e))
                    allStats.add(e);
            List<ReadingStats.Entry> mergedStats =
                    ReadingStats.merge(allStats);
            SyncCore.Plan plan = SyncCore.plan(
                    localRecords, remoteRecords, cloudNames,
                    mergedTombstones, excludeComics);
            result.excludedComics = plan.excludedComics;
            if (excludeComics)
                result.note = appendNote(result.note,
                        "漫畫完全不同步已開啟：漫畫櫃 "
                        + plan.excludedComics
                        + " 本未同步（不寫入進度檔、不上傳、"
                        + "不下載、刪除不傳）；已在雲端的舊漫畫"
                        + "保留不自動刪除");
            result.deleted = plan.deletedTitles.size();
            result.deletedTitles.addAll(plan.deletedTitles);
            result.progressUpdated = plan.progressUpdated;
            result.progressUpdatedTitles.addAll(plan.progressUpdatedTitles);
            result.progressNotApplied.addAll(plan.progressNotApplied);
            result.progressDecisions.addAll(plan.progressDecisions);
            result.plannedUploads = plan.uploads.size();
            result.plannedDownloads = plan.downloads.size();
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
                        if (!DocumentsContract.deleteDocument(
                                ctx.getContentResolver(), copy.uri))
                            throw new IOException("provider 拒絕刪除");
                    } catch (Exception e) {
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

            // Ensure upload target: existing books/ folder if any,
            // else create it; root+prefix fallback if creation fails.
            Child booksDir = booksDirs.isEmpty() ? null : booksDirs.get(0);
            boolean useSubfolder = booksDir != null;
            if (!plan.uploads.isEmpty() && booksDir == null) {
                try {
                    Uri parent = DocumentsContract.buildDocumentUriUsingTree(
                            tree, rootDocId);
                    Uri created = DocumentsContract.createDocument(
                            ctx.getContentResolver(), parent,
                            DocumentsContract.Document.MIME_TYPE_DIR, BOOKS_DIR);
                    if (created != null) {
                        booksDir = new Child();
                        booksDir.docId = DocumentsContract.getDocumentId(created);
                        booksDir.uri = DocumentsContract
                                .buildDocumentUriUsingTree(tree, booksDir.docId);
                        booksDir.name = BOOKS_DIR;
                        useSubfolder = true;
                    }
                } catch (Exception ignored) {}
                if (!useSubfolder)
                    result.note = appendNote(result.note,
                            "雲端不支援建立 " + BOOKS_DIR
                            + "/ 子資料夾，書籍改存同步資料夾根目錄"
                            + "（檔名加 " + FALLBACK_PREFIX + " 前綴）");
            }

            // Uploads, each verified afterwards by re-listing the cloud
            // folder: an upload only counts when the file is actually
            // visible in the cloud listing.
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
                    created = DocumentsContract.createDocument(
                            ctx.getContentResolver(), parent,
                            BookFormats.mimeOf(r.format), name);
                    if (created == null) throw new IOException("無法建立雲端檔案");
                    long copied;
                    try (InputStream is = openIn(Uri.parse(local.uri));
                         OutputStream os = ctx.getContentResolver()
                                 .openOutputStream(created, "wt")) {
                        if (os == null) throw new IOException("無法寫入雲端檔案");
                        copied = copyStream(is, os, r.size, null, progress,
                                pctFrom, pctTo,
                                "上傳書籍 " + (i + 1) + "/" + upTotal
                                        + "《" + r.title + "》");
                    }
                    if (r.size > 0 && copied != r.size)
                        throw new IOException("上傳位元組數不符（"
                                + copied + "/" + r.size + "）");
                    // Verify: provider may rename the file (extension
                    // handling); adopt the actual display name, then
                    // confirm it appears in a fresh cloud listing.
                    String actualName = queryDisplayName(created);
                    if (actualName != null && !actualName.isEmpty()) {
                        r.cloudFile = useSubfolder ? actualName
                                : actualName.startsWith(FALLBACK_PREFIX)
                                ? actualName.substring(FALLBACK_PREFIX.length())
                                : actualName;
                    }
                    String confirmed = confirmCloudFile(tree, rootDocId,
                            booksDirs, booksDir, r);
                    if (confirmed != null) {
                        r.cloudFile = confirmed;
                        result.uploaded++;
                    } else {
                        result.uploadUnconfirmed++;
                        result.skippedTitles.add(r.title
                                + "（上傳後雲端清單未確認，請稍後再同步一次）");
                    }
                } catch (Exception e) {
                    result.skippedTitles.add(r.title
                            + "（上傳失敗：" + e.getMessage() + "）");
                    if (created != null) {
                        try {
                            DocumentsContract.deleteDocument(
                                    ctx.getContentResolver(), created);
                        } catch (Exception ignored) {}
                    }
                }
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
                        continue;
                    }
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
                } catch (Exception e) {
                    result.skippedTitles.add(r.title
                            + "（下載失敗：" + e.getMessage() + "）");
                }
            }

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
            // Lost-update guard (v1.11): re-read the cloud progress
            // files right before writing. If they changed since our
            // first read, another device synced meanwhile — re-merge
            // its fresh records into ours instead of overwriting
            // them with a stale snapshot.
            try {
                List<Child> freshFiles = new ArrayList<>();
                for (Child ch : listChildren(tree, rootDocId))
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
                    for (Child pf : freshFiles) {
                        String json = readAll(pf.uri);
                        if (json.trim().isEmpty()) continue;
                        JSONObject freshRoot = new JSONObject(json);
                        JSONArray del = freshRoot.optJSONArray("deleted");
                        if (del != null)
                            for (int i = 0; i < del.length(); i++) {
                                SyncCore.Tombstone t = BookStore
                                        .tombstoneFromJson(
                                                del.getJSONObject(i));
                                if (!excludeComics
                                        || !SyncCore.isComicShelf(t))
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
                        for (ReadingStats.Entry e
                                : statsOf(freshRoot))
                            if (!excludeComics
                                    || !ReadingStats.isComic(e))
                                freshStats.add(e);
                    }
                    mergedTombstones =
                            SyncCore.mergeTombstones(freshTombs);
                    mergedAnnotations =
                            Annotations.merge(freshAnnotations);
                    mergedStats = ReadingStats.merge(freshStats);
                    List<SyncCore.Record> mine = new ArrayList<>();
                    for (BookStore.Book b : mergedBooks)
                        mine.add(b.toRecord());
                    SyncCore.Plan replan = SyncCore.plan(
                            mine, SyncCore.dedupe(freshRemote), cloudNames,
                            mergedTombstones, excludeComics);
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
                throw new IOException("寫回前重新讀取雲端進度失敗，已中止同步"
                        + "（未寫回雲端，避免覆蓋其他裝置進度）："
                        + e.getMessage());
            }
            // v1.10 anti-shrink guard: the union merge must never
            // produce fewer books than the cloud already knows. If it
            // somehow does, keep the cloud records and abort the
            // write-back instead of letting sync eat records.
            if (mergedBooks.size() < result.cloudBooks
                    - plan.deletedFromCloud - plan.excludedFromCloud) {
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
                    if (!SyncCore.isComicShelf(b.toRecord()))
                        continue;
                    boolean represented = false;
                    for (BookStore.Book m : mergedBooks)
                        if (SyncCore.sameBook(b.toRecord(),
                                m.toRecord())) {
                            represented = true;
                            break;
                        }
                    if (!represented) localLibrary.add(b);
                }
            }
            store.save(localLibrary);
            store.saveTombstones(mergedTombstones);
            store.saveAnnotations(mergedAnnotations);
            store.saveStats(mergedStats);

            stage(progress, 94, "寫回雲端…");
            // Write-back set: comic tombstones/annotations never
            // leave this device while the switch is on.
            List<SyncCore.Tombstone> writeTombstones =
                    new ArrayList<>();
            for (SyncCore.Tombstone t : mergedTombstones)
                if (!excludeComics || !SyncCore.isComicShelf(t))
                    writeTombstones.add(t);
            List<SyncCore.Record> knownForAnnotations =
                    new ArrayList<>(localRecords);
            knownForAnnotations.addAll(remoteRecords);
            List<Annotations.Entry> writeAnnotations =
                    new ArrayList<>();
            for (Annotations.Entry e : mergedAnnotations)
                if (!excludeComics || !SyncCore.isComicAnnotation(
                        e, knownForAnnotations))
                    writeAnnotations.add(e);
            List<ReadingStats.Entry> writeStats = new ArrayList<>();
            for (ReadingStats.Entry e : mergedStats)
                if (!excludeComics || !ReadingStats.isComic(e))
                    writeStats.add(e);
            boolean hasEffectiveTombstone = false;
            for (SyncCore.Tombstone t : writeTombstones)
                if (t.isDeleted()) hasEffectiveTombstone = true;
            if (mergedBooks.isEmpty() && !hasEffectiveTombstone
                    && writeAnnotations.isEmpty()
                    && writeStats.isEmpty()) {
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
                return result;
            }
            if (progressFile == null) {
                // Double-check the listing before creating a new JSON:
                // if a progress file is actually there, our first
                // listing missed it and writing would clobber it.
                for (Child ch : listChildren(tree, rootDocId)) {
                    if (ownName.equals(ch.name))
                        throw new IOException("雲端進度檔列舉不一致"
                                + "（第二次列舉才找到進度檔），已中止同步"
                                + "（未寫回雲端），請再同步一次");
                }
            }
            byte[] bytes = buildProgressBytes(mergedBooks,
                    writeTombstones, writeAnnotations, writeStats);
            Uri progressUri;
            if (progressFile != null) {
                progressUri = progressFile.uri;
            } else {
                Uri parent = DocumentsContract.buildDocumentUriUsingTree(
                        tree, rootDocId);
                progressUri = DocumentsContract.createDocument(
                        ctx.getContentResolver(), parent,
                        "application/json", ownName);
                if (progressUri == null)
                    throw new IOException("無法在同步資料夾建立檔案");
            }
            long writeStartedAt = System.currentTimeMillis();
            try (OutputStream os = ctx.getContentResolver()
                    .openOutputStream(progressUri, "wt")) {
                if (os == null) throw new IOException("無法寫入同步檔案");
                os.write(bytes);
                os.flush();
            }
            // v1.13: write ONLY our own device file (every duplicate
            // copy of that same name, if the provider made some).
            // Legacy and other devices' files are never overwritten.
            for (Child pf : progressFiles) {
                if (!ownName.equals(pf.name)) continue;
                if (pf.uri.equals(progressUri)) continue;
                try (OutputStream os = ctx.getContentResolver()
                        .openOutputStream(pf.uri, "wt")) {
                    if (os != null) { os.write(bytes); os.flush(); }
                } catch (Exception e) {
                    result.note = appendNote(result.note,
                            "同名進度檔副本（指紋 "
                            + fingerprint(pf.docId)
                            + "）寫入失敗：" + e.getMessage());
                }
            }
            // Write-back verification (v1.11): read the progress file
            // back and confirm every merged record (count + progress
            // + updatedAt) is really there. Drive may create a
            // duplicate file or serve a stale copy; either way the
            // user must not see a false "同步成功". One retry after a
            // short wait covers provider propagation lag.
            String verifyError = verifyProgressWrite(progressUri, mergedBooks, writeTombstones);
            if (verifyError != null) {
                try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
                verifyError = verifyProgressWrite(progressUri, mergedBooks, writeTombstones);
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
                                writeAnnotations, writeStats),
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
                    for (Child ch : listChildren(tree, rootDocId)) {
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
                } catch (Exception ignored) {}
                if (listingNote == null && attempt == 0) {
                    try { Thread.sleep(1500); }
                    catch (InterruptedException ignored) {}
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
            if (result.plannedDownloads == 0) {
                sb.append("；未下載原因：");
                if (result.cloudBooks == 0 && result.cloudFiles == 0)
                    sb.append("雲端資料夾裡沒有書籍紀錄也沒有書籍檔"
                            + "（請確認另一台裝置已同步上傳、"
                            + "且兩台選的是同一個雲端資料夾）");
                else if (result.cloudFiles == 0)
                    sb.append("雲端有進度紀錄但沒有書籍檔"
                            + "（上傳裝置可能未成功上傳書檔，"
                            + "請在該裝置再同步一次）");
                else
                    sb.append("雲端的書都已在本機");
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
                sb.append("；雲端進度未套用：")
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
            return result;
        } catch (Exception e) {
            result.status = "同步失敗：" + e.getMessage()
                    + "（雲端 " + result.cloudBooks + " 本／雲端檔案 "
                    + result.cloudFiles + " 個、本機 " + result.localBooks
                    + " 本、應下載 " + result.plannedDownloads
                    + " 本、實際下載 " + result.downloaded + " 本）";
            setStatus(result.status);
            return result;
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

    private String verifyProgressWrite(Uri progressUri,
                                       List<BookStore.Book> mergedBooks,
                                       List<SyncCore.Tombstone> tombstones) {
        try {
            String json = readAll(progressUri);
            JSONArray arr = new JSONObject(json).optJSONArray("books");
            if (arr == null) return "讀回的進度檔沒有 books 清單";
            List<SyncCore.Record> back = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++)
                back.add(BookStore.Book.fromJson(arr.getJSONObject(i))
                        .toRecord());
            JSONArray delBack = new JSONObject(json)
                    .optJSONArray("deleted");
            int delCount = delBack == null ? 0 : delBack.length();
            if (delCount < tombstones.size())
                return "讀回刪除墓碑數 " + delCount + " 少於寫入的 "
                        + tombstones.size() + " 筆";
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
        try {
            Cursor c = ctx.getContentResolver().query(docUri,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                    null, null, null);
            if (c != null) {
                try {
                    if (c.moveToFirst() && !c.isNull(0)) return c.getString(0);
                } finally { c.close(); }
            }
        } catch (Exception ignored) {}
        return null;
    }

    /** Re-list the cloud folder after an upload and confirm the book
     *  file is really there. Returns the confirmed cloud file name
     *  (without the root-fallback prefix), or null if not visible yet. */
    private String confirmCloudFile(Uri tree, String rootDocId,
                                    List<Child> booksDirs, Child uploadDir,
                                    SyncCore.Record r) {
        List<String> names = new ArrayList<>();
        List<Child> dirs = new ArrayList<>(booksDirs);
        if (uploadDir != null && !dirs.contains(uploadDir))
            dirs.add(uploadDir);
        for (Child dir : dirs) {
            try {
                for (Child ch : listChildren(tree, dir.docId))
                    names.add(ch.name);
            } catch (Exception ignored) {}
        }
        try {
            for (Child ch : listChildren(tree, rootDocId))
                if (ch.name.startsWith(FALLBACK_PREFIX))
                    names.add(ch.name.substring(FALLBACK_PREFIX.length()));
        } catch (Exception ignored) {}
        return SyncCore.findCloudFile(r, names);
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
    }

    /** Content hash of a found file, using the scan hash cache
     *  (docKey -> hash|size|modified) when it still matches. */
    private String hashChildCached(Child ch, JSONObject cache) {
        String docKey = ch.uri.getAuthority() + "|" + ch.docId;
        try {
            String[] parts = cache.optString(docKey, "").split("\\|");
            if (parts.length == 3 && SyncCore.isHashId(parts[0])
                    && Long.parseLong(parts[1]) == ch.size
                    && Long.parseLong(parts[2]) == ch.modified)
                return parts[0];
        } catch (Exception ignored) {}
        try (InputStream is = openIn(ch.uri)) {
            String hash = SyncCore.sha256Hex(is);
            try {
                cache.put(docKey,
                        hash + "|" + ch.size + "|" + ch.modified);
            } catch (Exception ignored) {}
            return hash;
        } catch (Exception e) {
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
                            found::add, new HashSet<>(), 0, new int[1]);
                } else {
                    Child one = querySingleFile(path);
                    if (one != null) found.add(one);
                }
            } catch (Exception ignored) {
                // One inaccessible path must not block the rest.
            }
        }
        for (Child ch : found) {
            String format = BookFormats.fromName(ch.name);
            if (format.isEmpty()) format = BookFormats.fromMime(ch.mime);
            if (format.isEmpty() || "doc".equals(format)) continue;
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
                    for (Child ch : listChildren(syncTree, rootDocId)) {
                        if (SyncCore.isDirectoryMime(ch.mime)) continue;
                        if (seen.add(ch.uri.toString())) out.add(ch);
                    }
                } catch (Exception e) {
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
    public synchronized DuplicateReport findSyncDuplicates() {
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
            String hash;
            try (InputStream is = openIn(ch.uri)) {
                hash = SyncCore.sha256Hex(is);
            } catch (Exception unreadable) {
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
    public synchronized DuplicateCleanup deleteSyncDuplicates(
            List<LocalDirs.DuplicateCopy> copies) {
        DuplicateCleanup result = new DuplicateCleanup();
        if (copies == null || copies.isEmpty()) return result;
        Map<String, Child> originals = originalInventory();
        List<BookStore.Book> books = store.load();
        boolean booksChanged = false;
        for (LocalDirs.DuplicateCopy copy : copies) {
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
                    originalHash = SyncCore.sha256Hex(is);
                }
                if (!copy.hash.equals(originalHash))
                    throw new IOException("原始檔案內容已改變");
                String copyHash;
                try (InputStream is = openIn(copyUri)) {
                    copyHash = SyncCore.sha256Hex(is);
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
                    deleted = new File(copyUri.getPath()).delete();
                } else {
                    deleted = DocumentsContract.deleteDocument(
                            ctx.getContentResolver(), copyUri);
                }
                if (!deleted) throw new IOException("provider 拒絕刪除");
                result.deleted++;
                result.bytes += copy.size;
            } catch (Exception e) {
                result.failed++;
            }
        }
        if (booksChanged) store.save(books);
        return result;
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
                for (Child ch : listChildren(syncTree, rootDocId))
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
                    try (InputStream is = openIn(e.getValue().uri)) {
                        existingHashes.put(name, SyncCore.sha256Hex(is));
                    } catch (Exception unreadable) {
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
                created = DocumentsContract.createDocument(
                        ctx.getContentResolver(), parent, mime, choice.name);
                if (created == null) throw new IOException("無法建立檔案");
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (InputStream is = openIn(cloud.uri);
                     OutputStream os = ctx.getContentResolver()
                             .openOutputStream(created, "wt")) {
                    if (os == null) throw new IOException("無法寫入本地同步目錄");
                    copyStream(is, os, r.size, md, progress,
                            pctFrom, pctTo, label);
                }
                String downloadedHash = hexOf(md.digest());
                if (!r.hash.isEmpty() && !r.hash.equals(downloadedHash)) {
                    try {
                        DocumentsContract.deleteDocument(
                                ctx.getContentResolver(), created);
                    } catch (Exception ignored) {}
                    throw new HashMismatchException();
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
                if (created != null) {
                    try {
                        DocumentsContract.deleteDocument(
                                ctx.getContentResolver(), created);
                    } catch (Exception ignored) {}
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
        String desiredName = !r.hash.isEmpty()
                ? r.hash + "." + r.format : r.cloudFile;
        Map<String, String> existingHashes = new HashMap<>();
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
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
                try (InputStream is = new FileInputStream(f)) {
                    existingHashes.put(name, SyncCore.sha256Hex(is));
                } catch (Exception unreadable) {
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
        File tmp = new File(dir, choice.name + ".tmp-"
                + System.nanoTime());
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream is = openIn(cloud.uri);
             OutputStream os = new FileOutputStream(tmp)) {
            copyStream(is, os, r.size, md, progress, pctFrom, pctTo, label);
        } catch (Exception e) {
            tmp.delete();
            throw e;
        }
        String downloadedHash = hexOf(md.digest());
        if (!r.hash.isEmpty() && !r.hash.equals(downloadedHash)) {
            tmp.delete();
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
        if (!tmp.renameTo(dest)) {
            tmp.delete();
            throw new IOException("無法存入軟體內");
        }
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
