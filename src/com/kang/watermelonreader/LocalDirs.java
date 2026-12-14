package com.kang.watermelonreader;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java rules for the two local directories (v1.8). Kang asked for
 * the user's own book collection and the sync download area to be
 * strictly separate paths, so sync can never overwrite books in the
 * original library or drop sync-generated files into it:
 *
 *   - Original library paths: the user's own collection — any number
 *     of folders and/or individual book files, accumulated over time.
 *     The app treats them as READ-ONLY — it only scans/reads books
 *     there (for the library list and cloud upload) and never writes,
 *     renames or deletes anything in them.
 *   - Local sync directory: where cross-device downloads (and only
 *     those) are stored. Default is the app's internal filesDir/books/.
 *
 * The two paths must not be the same folder, nor one inside the other.
 * This class holds the decision logic (path relation, legacy-setting
 * migration, download file naming that never overwrites) with no
 * Android dependencies so it can be unit-tested on a desktop JVM
 * (tests/LocalDirsTest.java). SyncManager/MainActivity are the shells.
 */
public final class LocalDirs {
    private LocalDirs() {}

    // ---------- path relation (same / parent / child / different) ----------

    public enum Relation { SAME, CONTAINS, CONTAINED_BY, DIFFERENT }

    /**
     * Relation between two SAF tree folders, identified by provider
     * authority + tree document id (DocumentsContract.getTreeDocumentId).
     *
     * Document ids from the external-storage provider look like
     * "primary:Books/Sub" (volume + path), so parent/child can be
     * judged by path segments. Opaque ids (Google Drive etc.) only
     * allow exact-equality judgement. Different authorities are
     * treated as different folders.
     */
    public static Relation relation(String authorityA, String docIdA,
                                    String authorityB, String docIdB) {
        if (authorityA == null || authorityB == null
                || docIdA == null || docIdB == null)
            return Relation.DIFFERENT;
        if (!authorityA.equalsIgnoreCase(authorityB))
            return Relation.DIFFERENT;
        String[] a = splitDocId(docIdA);
        String[] b = splitDocId(docIdB);
        // Volume ids ("primary", SD-card serial, ...) must match;
        // opaque ids have no volume part and compare as a whole.
        if (!a[0].equalsIgnoreCase(b[0])) return Relation.DIFFERENT;
        String pathA = a[1], pathB = b[1];
        if (pathA.equalsIgnoreCase(pathB)) return Relation.SAME;
        if (isAncestorPath(pathA, pathB)) return Relation.CONTAINS;
        if (isAncestorPath(pathB, pathA)) return Relation.CONTAINED_BY;
        return Relation.DIFFERENT;
    }

    /** True if the two folders are the same or one contains the other. */
    public static boolean conflicts(String authorityA, String docIdA,
                                    String authorityB, String docIdB) {
        return relation(authorityA, docIdA, authorityB, docIdB)
                != Relation.DIFFERENT;
    }

    /** Split "primary:Books/Sub" into {"primary", "Books/Sub"};
     *  ids without a volume prefix become {"", wholeId}. */
    private static String[] splitDocId(String docId) {
        String id = docId.trim();
        while (id.endsWith("/") && id.length() > 1)
            id = id.substring(0, id.length() - 1);
        int colon = id.indexOf(':');
        if (colon > 0 && id.indexOf('/') > colon || colon > 0
                && id.indexOf('/') < 0) {
            // Volume prefix only if the part before ':' contains no '/'
            // (a path segment with a colon is not a volume id).
            String volume = id.substring(0, colon);
            if (volume.indexOf('/') < 0)
                return new String[]{volume, id.substring(colon + 1)};
        }
        return new String[]{"", id};
    }

    /** Is path {@code ancestor} a proper ancestor of {@code path}?
     *  The empty path is the volume root and contains everything. */
    private static boolean isAncestorPath(String ancestor, String path) {
        if (ancestor.isEmpty()) return !path.isEmpty();
        String a = ancestor.toLowerCase(Locale.ROOT);
        String p = path.toLowerCase(Locale.ROOT);
        return p.startsWith(a + "/");
    }

    // ---------- legacy setting migration ----------

    /** Resolved local-directory settings after migration. */
    public static class Settings {
        public String originalDirUri = ""; // read-only original library
        public String localSyncDirUri = ""; // "" = internal storage default
        public boolean migrated = false;
    }

    /**
     * Resolve the two directory settings, migrating the pre-v1.8 single
     * "local book directory" on first run: the old folder (which Kang
     * had set to Books) becomes the READ-ONLY original library, and the
     * local sync directory starts at the internal-storage default until
     * the user picks one. Books previously downloaded into the old
     * folder stay where they are and keep working via their library
     * records; nothing is moved or deleted. Once migrated, clearing
     * the original directory never resurrects the legacy value.
     */
    public static Settings resolve(String legacyDirUri, String originalDirUri,
                                   String localSyncDirUri, boolean migrated) {
        Settings s = new Settings();
        s.originalDirUri = originalDirUri == null ? "" : originalDirUri;
        s.localSyncDirUri = localSyncDirUri == null ? "" : localSyncDirUri;
        s.migrated = true;
        if (!migrated) {
            if (s.originalDirUri.isEmpty() && legacyDirUri != null)
                s.originalDirUri = legacyDirUri;
            // Enforce separation even if stale prefs somehow point both
            // settings at the same folder: downloads fall back to the
            // internal default rather than writing into the original
            // library.
            if (!s.originalDirUri.isEmpty()
                    && s.originalDirUri.equals(s.localSyncDirUri))
                s.localSyncDirUri = "";
        }
        return s;
    }


    // ---------- original library: multiple paths (files + folders) ----------

    /**
     * Resolve the original-library path list. The pre-multi-path
     * single directory (already migrated from the legacy local book
     * directory) seeds the list on first run; afterwards the stored
     * list is authoritative, so removing every path stays removed
     * and never resurrects the old single value. Paths are stored
     * newline-joined (SAF URIs are percent-encoded, never contain a
     * raw newline), order preserved, exact duplicates dropped.
     */
    public static List<String> resolveOriginalPaths(String stored,
            String legacySingle, boolean migrated) {
        List<String> out = new ArrayList<>();
        if (stored != null) {
            for (String line : stored.split("\n")) {
                String v = line.trim();
                if (!v.isEmpty() && !out.contains(v)) out.add(v);
            }
        }
        if (!migrated && out.isEmpty() && legacySingle != null
                && !legacySingle.trim().isEmpty())
            out.add(legacySingle.trim());
        return out;
    }

    public static String encodeOriginalPaths(List<String> paths) {
        StringBuilder sb = new StringBuilder();
        if (paths != null) for (String v : paths) {
            if (v == null || v.trim().isEmpty()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(v.trim());
        }
        return sb.toString();
    }

    /** Append a path (accumulate, never replace); false if already
     *  present (exact URI) or blank. */
    public static boolean addOriginalPath(List<String> paths, String uri) {
        if (paths == null || uri == null || uri.trim().isEmpty())
            return false;
        String v = uri.trim();
        if (paths.contains(v)) return false;
        paths.add(v);
        return true;
    }

    public static boolean removeOriginalPath(List<String> paths,
                                             String uri) {
        return paths != null && uri != null && paths.remove(uri.trim());
    }

    /** One book found while scanning an original-library path. */
    public static class ScanCandidate {
        public String sourcePath = ""; // original path it came from
        public String docKey = "";     // authority|docId of the file
        public String hash = "";       // content SHA-256
        /** Name of the folder the file sits in ("" if unknown).
         *  Episode-only comic titles (第18卷) take their series
         *  name from this (ComicSeries). */
        public String parentFolder = "";
        public ScanCandidate() {}
        public ScanCandidate(String sourcePath, String docKey,
                             String hash) {
            this(sourcePath, docKey, hash, "");
        }
        public ScanCandidate(String sourcePath, String docKey,
                             String hash, String parentFolder) {
            this.sourcePath = sourcePath == null ? "" : sourcePath;
            this.docKey = docKey == null ? "" : docKey;
            this.hash = hash == null ? "" : hash;
            this.parentFolder = parentFolder == null
                    ? "" : parentFolder;
        }
    }

    /**
     * Merge scan results from several original paths (folders may
     * overlap, a picked file may also live inside a picked folder,
     * the same book may exist in two folders): keep the first
     * occurrence, drop later ones with the same document or the
     * same content hash, so each book enters the library once.
     */
    public static List<ScanCandidate> mergeScanCandidates(
            List<ScanCandidate> in) {
        List<ScanCandidate> out = new ArrayList<>();
        Map<String, ScanCandidate> keptByDoc = new java.util.HashMap<>();
        Map<String, ScanCandidate> keptByHash = new java.util.HashMap<>();
        if (in == null) return out;
        for (ScanCandidate c : in) {
            if (c == null) continue;
            ScanCandidate kept = !c.docKey.isEmpty()
                    ? keptByDoc.get(c.docKey) : null;
            if (kept == null && !c.hash.isEmpty())
                kept = keptByHash.get(c.hash);
            if (kept != null) {
                // Duplicate sighting: still harvest its parent
                // folder if the kept copy has none (a file added
                // individually first, then found inside its
                // series folder).
                if (kept.parentFolder.isEmpty()
                        && !c.parentFolder.isEmpty())
                    kept.parentFolder = c.parentFolder;
                continue;
            }
            if (!c.docKey.isEmpty()) keptByDoc.put(c.docKey, c);
            if (!c.hash.isEmpty()) keptByHash.put(c.hash, c);
            out.add(c);
        }
        return out;
    }

    // ---------- scan progress / batch display ----------

    /** Books changed since the last batch save that trigger the
     *  next save + library refresh while a scan is still running.
     *  Hashing a folder of large comics can take minutes; without
     *  batches the shelf looks unchanged until the very end. */
    public static final int SCAN_BATCH_BOOKS = 8;
    /** Time-based batch trigger, so even a few very large files
     *  appear promptly instead of waiting for a full batch. */
    public static final long SCAN_BATCH_MS = 2000L;
    /** Minimum interval between progress callbacks (e-ink friendly). */
    public static final long SCAN_REPORT_MS = 400L;

    /** Save + refresh the shelf now? True once enough books have
     *  changed, or some have changed and the batch interval passed. */
    public static boolean shouldFlushScanBatch(int pendingChanged,
                                               long elapsedMs) {
        if (pendingChanged <= 0) return false;
        return pendingChanged >= SCAN_BATCH_BOOKS
                || elapsedMs >= SCAN_BATCH_MS;
    }

    /** One-line scan progress shown while original paths are being
     *  scanned (found = supported books seen so far, processed =
     *  hashed/upserted, changed = added or relinked). */
    public static String scanProgressText(int found, int processed,
                                          int changed) {
        return "掃描中…已找到 " + Math.max(0, found) + " 本"
                + "（已處理 " + Math.max(0, processed) + " 本"
                + "，新增／更新 " + Math.max(0, changed) + " 本）";
    }

    // ---------- stale-record relocation (moved / renamed files) ----------
    //
    // A library record keeps the SAF uri from scan/import time.
    // If the file (or its folder) is later moved or renamed —
    // Kang: record pointed at Comics/JOJO冒險野郎/第1部01卷全彩
    // （94P）.cbz, actual folder Comics/JOJO with no such file —
    // opening dies with the provider's English FileNotFound
    // stack. Opening therefore verifies the document first;
    // a stale uri triggers a rescan of the added original
    // paths and the book is relocated by content hash, else
    // by file name, and the record updated. The choice logic
    // is pure Java here; SyncManager collects the candidates.

    /** One file found while rescanning for a stale record. */
    public static class RelocationCandidate {
        public String uri = "";
        public String name = "";         // file name with extension
        public String format = "";
        public long size = 0;
        public String hash = "";         // "" if not computed
        public String parentFolder = ""; // series folder, "" if loose
        public boolean comicFolder = false; // under comic/漫畫
    }

    /** Title a candidate file name represents (extension and our
     *  cloud "__hash12" suffix stripped), matching scan titles. */
    public static String candidateTitle(String fileName) {
        if (fileName == null) return "";
        return BookFormats.stripExtension(fileName)
                .replaceAll("__[0-9a-f]{12}$", "");
    }

    /**
     * Pick the file that is the stale record's book, or null.
     * Exact content hash wins (renamed/moved copy). Otherwise
     * an exact title+format file-name match, preferring the
     * recorded size; ambiguous same-name files of differing
     * sizes with no size evidence are NOT guessed — opening
     * the wrong volume is worse than a plain not-found note.
     */
    public static RelocationCandidate chooseRelocation(
            String title, String format, long size, String hash,
            List<RelocationCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) return null;
        String wantTitle = title == null ? "" : title.trim();
        if (hash != null && !hash.isEmpty()) {
            RelocationCandidate byName = null;
            for (RelocationCandidate c : candidates) {
                if (!hash.equals(c.hash)) continue;
                if (candidateTitle(c.name).equals(wantTitle))
                    return c;
                if (byName == null) byName = c;
            }
            if (byName != null) return byName;
        }
        List<RelocationCandidate> named = new ArrayList<>();
        for (RelocationCandidate c : candidates) {
            if (format != null && !format.isEmpty()
                    && !format.equals(c.format)) continue;
            if (candidateTitle(c.name).equals(wantTitle))
                named.add(c);
        }
        if (named.isEmpty()) return null;
        if (size > 0) {
            for (RelocationCandidate c : named)
                if (c.size == size) return c;
            // Same name, every copy a different size: still the
            // best evidence available when there is exactly one.
            return named.size() == 1 ? named.get(0) : null;
        }
        long firstSize = named.get(0).size;
        for (RelocationCandidate c : named)
            if (c.size != firstSize) return null; // ambiguous
        return named.get(0);
    }

    /** Plain-language not-found message (no provider stack). */
    public static String missingBookMessage(String title) {
        String t = title == null || title.trim().isEmpty()
                ? "這本書" : "《" + title.trim() + "》";
        return t + "的檔案找不到了。\n\n"
                + "可能已被移動、改名或刪除。已重新掃描你加入的"
                + "本地書庫路徑，還是沒有找到同一個檔案。\n\n"
                + "請確認檔案還在原來的資料夾裡；如果換了位置，"
                + "到設定「本地目錄」把新位置加入，或按「重新掃描"
                + "本地書庫」後再開一次。";
    }

    /**
     * Plain-language open-failure message for the reader page.
     * Provider exceptions (SAF FileNotFound "Failed to
     * determine if primary: … is child of primary: …", missing
     * file, revoked grant) must never reach the screen as an
     * English stack; classify by message markers and explain
     * in plain words instead. {@code kind} is 漫畫/PDF/書籍.
     */
    public static String openFailureMessage(String kind,
            String title, String errorMessage) {
        String t = title == null || title.trim().isEmpty()
                ? "這本書" : "《" + title.trim() + "》";
        String m = errorMessage == null ? "" : errorMessage;
        String lower = m.toLowerCase(Locale.ROOT);
        boolean missing = lower.contains("filenotfound")
                || lower.contains("no such file")
                || lower.contains("missing file")
                || lower.contains("failed to determine")
                || lower.contains("is child of")
                || lower.contains("does not exist")
                || lower.contains("not found");
        boolean denied = lower.contains("permission")
                || lower.contains("securityexception")
                || lower.contains("access denied")
                || lower.contains("revoked");
        String head = (kind == null || kind.isEmpty() ? "" : kind)
                + "開啟失敗：" + t + "\n\n";
        if (missing)
            return head + "檔案找不到了，可能已被移動、改名"
                    + "或刪除。\n\n請到設定「本地目錄」按「重新掃描"
                    + "本地書庫」，或確認檔案還在加入的資料夾裡，"
                    + "再開一次。\n\n點中央可開設定回書庫。";
        if (denied)
            return head + "沒有讀取這個檔案的權限，授權可能已失效。"
                    + "\n\n請到設定「本地目錄」重新加入它所在的"
                    + "資料夾，再開一次。\n\n點中央可開設定回書庫。";
        return head + "檔案可能已損壞，或這個格式暫時讀不了。"
                + "\n\n可以先確認檔案在其他閱讀軟體能正常開啟；"
                + "若是剛換過位置，請按「重新掃描本地書庫」後再試。"
                + "\n\n點中央可開設定回書庫。";
    }

    // ---------- download naming: never overwrite ----------

    /** Where a downloaded book should land in the local sync directory. */
    public static class DownloadChoice {
        public String name = "";
        /** True: an identical file already exists; reuse it, write nothing. */
        public boolean reuse = false;
    }

    /**
     * Pick the file name for a downloaded book inside the local sync
     * directory without ever overwriting an existing file:
     *   - desired name free            -> use it;
     *   - desired name exists with the same content hash -> reuse it;
     *   - desired name exists with different/unknown content -> save as
     *     "title__hash12.ext" (then "__2", "__3", ... if needed).
     *
     * @param desiredName        preferred name (usually the cloud name)
     * @param hash               full SHA-256 of the book, "" if unknown
     *                           yet (orphan cloud file); reuse then
     *                           requires the existing file's hash prefix
     *                           to match the hash prefix in the name
     * @param existingHashByName files already in the sync directory:
     *                           name -> content hash, or null value when
     *                           the file exists but its hash is unknown
     *                           (unreadable) — treated as a conflict
     */
    public static DownloadChoice chooseDownloadName(
            String desiredName, String title, String hash, String format,
            Map<String, String> existingHashByName) {
        String fallback = SyncCore.cloudFileName(title, hash, format);
        for (int attempt = 0; attempt < 100; attempt++) {
            String candidate;
            if (attempt == 0) candidate = desiredName;
            else if (attempt == 1 && !fallback.equals(desiredName))
                candidate = fallback;
            else candidate = numbered(fallback, attempt);
            if (candidate == null || candidate.isEmpty()) continue;
            if (!existingHashByName.containsKey(candidate)) {
                DownloadChoice c = new DownloadChoice();
                c.name = candidate;
                c.reuse = false;
                return c;
            }
            String existingHash = existingHashByName.get(candidate);
            if (existingHash != null && isSameContent(
                    candidate, hash, existingHash)) {
                DownloadChoice c = new DownloadChoice();
                c.name = candidate;
                c.reuse = true;
                return c;
            }
            // Exists with different (or unknown) content: never
            // overwrite it, try the next candidate name.
        }
        // Practically unreachable; a timestamped name still cannot
        // collide with anything checked above.
        DownloadChoice c = new DownloadChoice();
        c.name = numbered(fallback, (int) (System.currentTimeMillis() % 100000));
        c.reuse = false;
        return c;
    }

    private static boolean isSameContent(String candidateName, String hash,
                                         String existingHash) {
        if (hash != null && !hash.isEmpty())
            return hash.equals(existingHash);
        // Hash unknown until download (orphan cloud file): only reuse
        // when the existing file's hash matches the prefix embedded in
        // the sync file name.
        String prefix = SyncCore.hashPrefixOfCloudFile(candidateName);
        return prefix != null && existingHash.length() >= 12
                && prefix.equals(existingHash.substring(0, 12));
    }

    // ---------- duplicate downloaded copies (space cleanup) ----------
    //
    // Kang: if the original library already holds a book, sync
    // must not also keep a downloaded copy in the local sync
    // directory — that wastes space. Sync already scans the
    // original paths before planning, and SyncCore only
    // downloads when no readable local file exists, so a book
    // present in the original library is not downloaded again.
    // The waste case is ordering: the book was downloaded first
    // (another device uploaded it before this device added the
    // original folder), then the original copy appeared later.
    // The scan must then repoint the record at the original
    // copy, and the already-downloaded duplicate must be
    // cleanable from settings (show the wasted space, one tap
    // deletes only the sync-directory copies, original kept).

    /** Should a scan sighting replace the recorded uri?
     *  Yes whenever the scan just found the same content in
     *  the original library and the record points elsewhere
     *  (empty, stale, or a downloaded sync-directory copy):
     *  the user's own original copy is the one to keep and
     *  read from. Same uri = nothing to change. */
    public static boolean shouldPreferOriginalCopy(
            String recordedUri, String scannedUri) {
        return scannedUri != null && !scannedUri.isEmpty()
                && !scannedUri.equals(recordedUri);
    }

    /** One file in a download area (local sync directory or
     *  the internal books/ folder), with its content hash. */
    public static class DuplicateCopy {
        public String uri = "";
        public String name = "";
        public String title = "";
        public long size = 0;
        public String hash = "";
    }

    /**
     * Which download-area files are duplicates of an original-
     * library book: same content hash as a book proven present
     * in the original library, and not that original file
     * itself. Unknown-hash files and different-content files
     * are never selected — cleanup must not guess. Duplicate
     * uri sightings collapse; largest first for display.
     */
    public static List<DuplicateCopy> duplicateCopies(
            Map<String, String> originalUriByHash,
            List<DuplicateCopy> downloadAreaFiles) {
        List<DuplicateCopy> out = new ArrayList<>();
        if (originalUriByHash == null || downloadAreaFiles == null)
            return out;
        Set<String> seenUris = new HashSet<>();
        for (DuplicateCopy c : downloadAreaFiles) {
            if (c == null || c.hash == null || c.hash.isEmpty()
                    || c.uri == null || c.uri.isEmpty()) continue;
            String originalUri = originalUriByHash.get(c.hash);
            if (originalUri == null || originalUri.equals(c.uri))
                continue;
            if (!seenUris.add(c.uri)) continue;
            out.add(c);
        }
        out.sort((a, b) -> Long.compare(b.size, a.size));
        return out;
    }

    /** Human-readable byte count for the settings display. */
    public static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        String[] units = {"KB", "MB", "GB", "TB"};
        double v = bytes;
        int u = -1;
        while (v >= 1024 && u < units.length - 1) {
            v /= 1024;
            u++;
        }
        return String.format(Locale.ROOT,
                v >= 100 ? "%.0f %s" : "%.1f %s", v, units[u]);
    }

    /** Settings line: how much space duplicate downloaded
     *  copies waste. Plain words, no jargon. */
    public static String duplicateSummaryText(int count,
                                              long bytes) {
        if (count <= 0)
            return "重複副本：沒有（原始書庫已有同內容的書，"
                    + "同步目錄裡沒有再存一份）";
        return "重複副本：" + count + " 本，共約 "
                + formatBytes(bytes)
                + "（這些書原始書庫已有，同步目錄裡又存了一份）";
    }

    /** "title__hash12.ext" -> "title__hash12__2.ext" etc. */
    private static String numbered(String name, int n) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0) return name + "__" + n;
        return name.substring(0, dot) + "__" + n + name.substring(dot);
    }
}
