package com.kang.watermelonreader;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java cross-device sync core (v1.6): content-hash book identity,
 * progress merge, upload/download decisions and legacy-format migration.
 * No Android or org.json dependencies, so the whole A/B-device flow can be
 * unit-tested on a desktop JVM (tests/SyncCoreTest.java). SyncManager is
 * the Android/SAF shell around this: it supplies local records, remote
 * records (parsed from habao-progress-*.json, legacy
 * watermelon-progress-*.json / watermelon-reader-progress.json)
 * and the cloud
 * folder's book-file listing, then executes the transfers in the Plan.
 *
 * Identity: a book's cross-device id is the SHA-256 of its file content.
 * Pre-v1.6 records used id = first 16 hex chars of SHA-256("title|size")
 * (legacyId). Migration: once the content hash is known, id becomes the
 * hash and the old id is kept in legacyId, so a legacy cloud JSON entry
 * still matches the migrated local book (by legacyId, or by recomputing
 * the legacy id from its title+size) and its progress is not lost.
 */
public final class SyncCore {
    private SyncCore() {}

    /** One book as the sync logic sees it (device-local uri excluded). */
    public static class Record {
        public String id = "";        // content hash once known, else legacy id
        public String hash = "";      // full SHA-256 hex, "" if not computed yet
        public String legacyId = "";  // pre-v1.6 title+size id, "" if none
        public String title = "";
        public String format = "";    // epub / pdf
        public long size = 0;
        public int offset = 0;
        public int pdfPage = 0;
        public int pdfTotal = 0;
        public int textLen = 0;
        public boolean pdfReflow = false;
        public int pdfDirection = 0;
        public int pdfDetected = 0;
        public long updatedAt = 0;
        /** When the user explicitly jumped (progress bar / jump-to-
         *  page / TOC / bookmark) to this position. A deliberate
         *  jump back is exempt from the large-regression guard in
         *  progressWinner; ordinary page turns on a stale device
         *  are not. Synced in the progress JSON; old versions
         *  ignore it (their records simply have no exemption). */
        public long progressJumpAt = 0;
        public String cloudFile = ""; // file name inside the cloud books folder
        /** Manual bookshelf override: "" = automatic by format,
         *  "book" / "comic" = user reclassified (long-press).
         *  Synced in the progress JSON; old versions ignore the
         *  fields. Conflicts resolve by shelfUpdatedAt (newest
         *  manual move wins), independent of reading progress. */
        public String shelf = "";
        public long shelfUpdatedAt = 0;
        /** Reader marks (v2.2): 主動標記已讀完 / 收藏.
         *  Synced in the progress JSON like the manual shelf;
         *  old versions ignore the fields. Conflicts resolve
         *  by marksUpdatedAt (newest marking wins, both flags
         *  together), independent of reading progress — marking
         *  a book finished must not move its progress, and a
         *  progress merge must not un-mark it. */
        public boolean finished = false;
        public boolean favorite = false;
        public long marksUpdatedAt = 0;
        /** Parent folder name at scan/import time; episode-only
         *  comic titles (第18卷) group under this series name.
         *  Synced in the progress JSON (old versions ignore it),
         *  so a downloaded copy groups like the original. */
        public String sourceFolder = "";
        /** Found under a comic/manga/漫畫 folder: automatic
         *  comic shelf regardless of format (manual shelf
         *  wins). Synced; old versions ignore it. */
        public boolean comicFolder = false;
        /** Local file present on this device (set by the Android layer). */
        public boolean hasLocalFile = false;
        /** Local file could not be read (set by the Android layer). */
        public boolean localUnreadable = false;
        /** Classification-only shelf stub (v2.0): hash + shelf
         *  classification, no title/progress/size. Written in the
         *  progress JSON's separate "shelfStubs" array while
         *  漫畫完全不同步 is on, so other devices can tell an
         *  EPUB/MOBI/PDF cloud orphan is a comic without the
         *  comic's progress ever syncing. Old versions read only
         *  books/deleted/annotations/stats and ignore the array
         *  entirely, so a stub can never appear as a book there.
         *  A stub-only group never enters Plan.merged, downloads
         *  or noCloudFile; merged with a real record/orphan it
         *  only contributes classification. */
        public boolean stub = false;

        public Record copy() {
            Record r = new Record();
            r.id = id; r.hash = hash; r.legacyId = legacyId;
            r.title = title; r.format = format; r.size = size;
            r.offset = offset; r.pdfPage = pdfPage; r.pdfTotal = pdfTotal;
            r.textLen = textLen; r.pdfReflow = pdfReflow;
            r.pdfDirection = pdfDirection; r.pdfDetected = pdfDetected;
            r.updatedAt = updatedAt; r.progressJumpAt = progressJumpAt;
            r.cloudFile = cloudFile;
            r.shelf = shelf; r.shelfUpdatedAt = shelfUpdatedAt;
            r.finished = finished; r.favorite = favorite;
            r.marksUpdatedAt = marksUpdatedAt;
            r.sourceFolder = sourceFolder;
            r.comicFolder = comicFolder;
            r.hasLocalFile = hasLocalFile; r.localUnreadable = localUnreadable;
            r.stub = stub;
            return r;
        }

        /** Key used to match the same book across devices/records. */
        public String matchKey() {
            if (!hash.isEmpty()) return "h:" + hash;
            if (isHashId(id)) return "h:" + id;
            return "l:" + effectiveLegacyId();
        }

        public String effectiveLegacyId() {
            if (!legacyId.isEmpty()) return legacyId;
            if (!id.isEmpty() && !isHashId(id)) return id;
            return legacyId(title, size);
        }
    }

    /** Result of planning one sync round. */
    public static class Plan {
        /** Merged library after this sync (progress already merged). */
        public final List<Record> merged = new ArrayList<>();
        /** Books whose file must be uploaded to the cloud. */
        public final List<Record> uploads = new ArrayList<>();
        /** Books whose file must be downloaded from the cloud. */
        public final List<Record> downloads = new ArrayList<>();
        /** Books skipped for transfer (unreadable local file etc.). */
        public final List<Record> skipped = new ArrayList<>();
        /** How many books took newer progress from the cloud. */
        public int progressUpdated = 0;
        /** Titles whose progress came from the cloud (v1.11 diagnostics). */
        public final List<String> progressUpdatedTitles = new ArrayList<>();
        /** Cloud progress that was newer by timestamp but NOT applied,
         *  with the reason (v1.11 diagnostics: never silently drop). */
        public final List<String> progressNotApplied = new ArrayList<>();
        /**
         * Per-book merge decisions where cloud and local progress
         * differ (v1.12 diagnostics): cloud percent/time vs local
         * percent/time and which side won + why. This is what
         * distinguishes "B never saw A's new record" (cloud side
         * shows the old percent/time) from "B saw it but rejected
         * it" (cloud side newer, local kept, reason given).
         */
        public final List<String> progressDecisions = new ArrayList<>();
        /** Titles removed by an effective deletion tombstone. */
        public final List<String> deletedTitles = new ArrayList<>();
        /** Cloud book-file names to delete (tombstoned books). */
        public final List<String> cloudFilesToDelete = new ArrayList<>();
        /** Suppressed groups that had a cloud (remote) record;
         *  lets the anti-shrink guard allow intentional deletes. */
        public int deletedFromCloud = 0;
        /** Comic-shelf groups excluded by 漫畫完全不同步 that had
         *  a cloud (remote) record; anti-shrink guard allowance
         *  (their cloud records/files are left untouched). */
        public int excludedFromCloud = 0;
        /** Comic-shelf groups excluded by 漫畫完全不同步. */
        public int excludedComics = 0;
        /** Titles excluded by 漫畫完全不同步 (for explicit
         *  per-book download prompts; count alone hid why a
         *  tapped 未下載 comic never arrived). */
        public final List<String> excludedTitles = new ArrayList<>();
        /** Merged records of the excluded comic groups, so the
         *  caller can recombine a locally held copy into the
         *  local library with the group's classification
         *  applied (a local EPUB whose comic classification is
         *  only known from another device's stub/stats would
         *  otherwise vanish from the shelf while excluded).
         *  Local progress is NOT taken from these: the caller
         *  keeps its own copy's progress. */
        public final List<Record> excludedRecords = new ArrayList<>();
        /** Merged records with no local file AND no cloud book
         *  file: sync cannot download these (cloud holds only
         *  the progress record). Previously silent, so a tapped
         *  未下載 book just stayed 未下載 after 同步完成. */
        public final List<Record> noCloudFile = new ArrayList<>();
        /** 串流模式: merged records whose cloud book file exists
         *  but is deliberately NOT downloaded by this sync.
         *  They stay in merged (shelf shows them, progress /
         *  bookmarks / highlights / stats merge and write back
         *  as usual); tapping one fetches just that book into
         *  the cache dir for reading. Never a download failure. */
        public final List<Record> streamingDeferred =
                new ArrayList<>();
    }

    /**
     * Deletion tombstone: proof a book was deliberately deleted, so
     * sync removes it everywhere instead of the union merge bringing
     * it back. Identity is the content hash (legacyId / cloudFile /
     * title+size kept as fallback evidence for pre-hash records).
     * An effective tombstone (deletedAt > restoredAt) suppresses the
     * book regardless of any record's updatedAt — an unaware device
     * still reading/uploading it, a stale cloud file, or Drive
     * listing delay must not resurrect it. Manually re-importing the
     * book sets restoredAt, which propagates the revival and beats
     * older tombstones still held by other devices.
     */
    public static class Tombstone {
        public String hash = "";
        public String legacyId = "";
        public String title = "";
        public String format = "";
        public long size = 0;
        public String cloudFile = "";
        /** Manual shelf at deletion time ("" = automatic by
         *  format), so 漫畫完全不同步 can tell a comic-shelf
         *  deletion (never propagated while on) from a book-shelf
         *  one even for reclassified books. Old tombstones have
         *  no shelf and fall back to the format rule. */
        public String shelf = "";
        public long shelfUpdatedAt = 0;
        public boolean comicFolder = false;
        public long deletedAt = 0;
        public long restoredAt = 0;

        public boolean isDeleted() { return deletedAt > restoredAt; }

        public Record toRecord() {
            Record r = new Record();
            r.hash = hash;
            r.id = !hash.isEmpty() ? hash : legacyId;
            r.legacyId = legacyId;
            r.title = title; r.format = format; r.size = size;
            r.cloudFile = cloudFile;
            r.shelf = shelf; r.shelfUpdatedAt = shelfUpdatedAt;
            r.comicFolder = comicFolder;
            return r;
        }

        public static Tombstone fromRecord(Record r, long deletedAt) {
            Tombstone t = new Tombstone();
            t.hash = !r.hash.isEmpty() ? r.hash
                    : isHashId(r.id) ? r.id : "";
            t.legacyId = r.effectiveLegacyId();
            t.title = r.title; t.format = r.format; t.size = r.size;
            t.cloudFile = r.cloudFile;
            t.shelf = r.shelf; t.shelfUpdatedAt = r.shelfUpdatedAt;
            t.comicFolder = r.comicFolder;
            t.deletedAt = deletedAt;
            return t;
        }
    }

    /** Does this tombstone refer to the same book as the record? */
    public static boolean tombstoneMatches(Tombstone t, Record r) {
        return sameBook(t.toRecord(), r);
    }

    /** The effective (deleted, not restored) tombstone for a record,
     *  or null. Restored tombstones never suppress. */
    public static Tombstone effectiveTombstone(
            List<Tombstone> tombstones, Record r) {
        if (tombstones == null) return null;
        for (Tombstone t : tombstones)
            if (t.isDeleted() && tombstoneMatches(t, r)) return t;
        return null;
    }

    public static final int SCAN_IMPORT = 0;
    public static final int SCAN_SUPPRESS = 1;
    public static final int SCAN_REVIVE = 2;

    /**
     * Local original-library scan vs deletion tombstones.
     * Ordinary background scans keep deleted books deleted
     * (SCAN_SUPPRESS). A path the user has just explicitly
     * added — file or folder alike — is a manual re-import:
     * tombstoned books found through it revive and show in
     * the library again (SCAN_REVIVE). 漫畫完全不同步 only
     * gates the cloud side; it must never keep a locally
     * added comic out of the local library.
     */
    public static int scanTombstoneAction(
            List<Tombstone> tombstones, Record probe,
            boolean explicitlyAdded) {
        if (effectiveTombstone(tombstones, probe) == null)
            return SCAN_IMPORT;
        return explicitlyAdded ? SCAN_REVIVE : SCAN_SUPPRESS;
    }

    /** 漫畫完全不同步 default (Kang): ON for a fresh install
     *  (comic files are large); an existing install that never
     *  touched the switch keeps the old default OFF, and a
     *  stored choice is never overwritten. stored=null means
     *  the pref was never written. */
    public static boolean resolveComicNoSync(Boolean stored,
                                             boolean existingInstall) {
        if (stored != null) return stored;
        return !existingInstall;
    }

    // ---------- 串流模式 (streaming reading, background vc65) ----------
    //
    // Per-device switch, default OFF. When on, a full sync still
    // merges and writes back progress / bookmarks / highlights /
    // reading stats and still UPLOADS local books the cloud does
    // not have yet (this device may hold the only copy; stopping
    // uploads would hide new local books from every other device
    // and strand them if this device is lost), but it does not
    // DOWNLOAD cloud book files: they land in
    // Plan.streamingDeferred instead of Plan.downloads, stay in
    // Plan.merged with no local file, and show on the shelf as
    // 雲端 books. Tapping one fetches just that book into the
    // app cache dir (streaming/ subdir) and opens it from there;
    // closing the book / switching books / exiting deletes the
    // cached copy (and its extracted-text / comic-page caches).
    // The cached copy's uri must never be persisted as the
    // book's local file — BookStore strips streaming-cache uris
    // on save and load, so progress saves during reading cannot
    // turn the temp copy into a "downloaded" book that a later
    // sync would hash, upload from cache, or show as local.
    // 漫畫完全不同步 is orthogonal and wins for comic-shelf
    // books: they are excluded before streaming is considered,
    // and tapping one keeps the existing single-book-download
    // prompt instead of a streaming fetch (its progress would
    // not sync back under that switch anyway).

    /** Cache subdir (under the app cache dir) holding the one
     *  book currently being streamed. Dedicated to streaming so
     *  cleanup never touches other caches. */
    public static final String STREAMING_CACHE_DIR = "streaming";

    /** Formats that can be streamed: fetched whole into the
     *  cache dir on tap, then opened by the existing readers
     *  from that real file (text / EPUB / MOBI channel reads,
     *  PDF renderer fd, CBZ/ZIP extraction). CBR/RAR and
     *  CB7/7z are deliberately excluded in this first version:
     *  they need whole-archive extraction on top of the fetch,
     *  so the temp space is no better than downloading, and
     *  the user is told to single-download instead. DOC was
     *  never readable. Unknown/empty formats cannot stream. */
    public static boolean isStreamingSupported(String format) {
        if (format == null) return false;
        switch (format.toLowerCase(Locale.ROOT)) {
            case "txt": case "epub": case "mobi": case "azw":
            case "azw3": case "pdf": case "cbz": case "zip":
            case "fb2": case "docx": case "html": case "htm":
            case "md": case "markdown": case "rtf":
                return true;
            default:
                return false;
        }
    }

    /** Plain-language reason a format cannot stream, or null
     *  when it can. Shown verbatim; never a silent no-op. */
    public static String streamingUnsupportedReason(
            String format) {
        if (isStreamingSupported(format)) return null;
        String f = format == null ? "" : format.toUpperCase(
                Locale.ROOT);
        if ("cbr".equalsIgnoreCase(f) || "rar".equalsIgnoreCase(f)
                || "cb7".equalsIgnoreCase(f)
                || "7z".equalsIgnoreCase(f))
            return "串流模式暫不支援 " + f + "：這類壓縮檔要整本"
                    + "下載後解壓才能翻頁，暫存空間跟直接下載差不多。"
                    + "請改用單本下載，下載後照常閱讀。";
        if ("doc".equalsIgnoreCase(f))
            return "DOC 格式無法開啟（串流與下載都一樣），"
                    + "請先轉成 DOCX 或 EPUB。";
        return "這個格式（" + (f.isEmpty() ? "未知" : f)
                + "）不支援串流閱讀，請改用單本下載。";
    }

    /** What tapping a shelf book should do. */
    public static final int OPEN_LOCAL = 0;
    public static final int OPEN_FETCH_STREAM = 1;
    public static final int OPEN_SINGLE_DOWNLOAD_PROMPT = 2;
    public static final int OPEN_STREAM_UNSUPPORTED = 3;
    public static final int OPEN_SYNC_DOWNLOAD = 4;

    /**
     * Tap decision for one shelf book, in precedence order:
     * a local file always opens locally (streaming never
     * deletes or bypasses books already on this device);
     * a comic-shelf book under 漫畫完全不同步 keeps the
     * existing single-book-download prompt even in streaming
     * mode; then streaming fetch / unsupported-format dialog;
     * otherwise the pre-streaming behaviour (full sync, then
     * open or explain why it is still 未下載).
     */
    public static int streamingOpenAction(boolean hasLocalFile,
            boolean streamingMode, String format,
            boolean comicNoSync, boolean comicShelf) {
        if (hasLocalFile) return OPEN_LOCAL;
        if (comicNoSync && comicShelf)
            return OPEN_SINGLE_DOWNLOAD_PROMPT;
        if (streamingMode)
            return isStreamingSupported(format)
                    ? OPEN_FETCH_STREAM : OPEN_STREAM_UNSUPPORTED;
        return OPEN_SYNC_DOWNLOAD;
    }

    /** Shelf meta suffix for a book with no local file: 雲端 in
     *  streaming mode (tap to read), 未下載 otherwise. A local
     *  book gets no suffix either way. */
    public static String cloudShelfSuffix(boolean hasLocalFile,
                                          boolean streamingMode) {
        if (hasLocalFile) return "";
        return streamingMode ? "・雲端" : "・未下載";
    }

    /** Cache file name for a streamed book: content hash when
     *  known (stable, collision-free), else the cloud file's
     *  embedded hash prefix (orphan records), else the legacy
     *  title+size id. Always carries the real extension so the
     *  existing readers dispatch on format as usual. */
    public static String streamingCacheFileName(Record r) {
        String format = r == null || r.format == null
                || r.format.isEmpty() ? "bin"
                : r.format.toLowerCase(Locale.ROOT);
        if (r != null && isHashId(r.hash))
            return r.hash + "." + format;
        if (r != null && isHashId(r.id))
            return r.id + "." + format;
        String prefix = r == null ? null
                : hashPrefixOfCloudFile(r.cloudFile);
        if (prefix != null) return "cloud-" + prefix + "." + format;
        String legacy = r == null ? "unknown"
                : r.effectiveLegacyId();
        return "legacy-" + legacy + "." + format;
    }

    /** Is this uri a streaming-cache temp copy? Matches the
     *  dedicated cache subdir as a path segment sequence, so a
     *  user folder that merely contains "streaming" elsewhere
     *  (e.g. /Books/streaming/novel.epub in the original
     *  library, with no cache segment before it) is untouched.
     *  Android cache dirs end in /cache (internal) or
     *  /cache/... variants; both contain "/cache/streaming/". */
    public static boolean isStreamingCacheUri(String uri) {
        return uri != null && uri.contains(
                "/cache/" + STREAMING_CACHE_DIR + "/");
    }

    /** Does this file name look like one of ours inside the
     *  streaming cache dir (final cache copy or an interrupted
     *  fetch temp)? Cleanup only ever deletes these names, so
     *  a foreign file dropped in the dir is left alone. */
    public static boolean isStreamingCacheName(String name) {
        if (name == null || name.isEmpty()) return false;
        if (name.contains(".habao-downloading-")) return true;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        if (isHashId(base)) return true;
        if (base.startsWith("cloud-")
                && base.length() == 6 + 12) return true;
        return base.startsWith("legacy-") && base.length() > 7;
    }

    /**
     * Streaming-cache cleanup plan: given the file names in
     * the streaming cache dir and the one name to keep (the
     * book being read right now, or null/"" to clear all),
     * which names to delete. Only our own cache names are
     * ever listed; the kept book and foreign files stay.
     * Used on book close/switch/exit (keep nothing), at app
     * start (crash leftover, keep nothing) and before a fetch
     * (keep the incoming book, drop the previous one).
     */
    public static List<String> streamingCacheCleanup(
            List<String> names, String keepName) {
        List<String> out = new ArrayList<>();
        if (names == null) return out;
        for (String name : names) {
            if (name == null || name.equals(keepName)) continue;
            if (isStreamingCacheName(name)) out.add(name);
        }
        return out;
    }

    /** Effective shelf is the comic shelf (manual move wins). */
    public static boolean isComicShelf(Record r) {
        return r != null && BookFormats.SHELF_COMIC.equals(
                BookFormats.shelfOf(r.format, r.shelf,
                        r.comicFolder));
    }

    /** System error/crash log masquerading as a book (errpro_*.txt
     *  etc.): never synced, cleaned up like a deletion. */
    public static boolean isSystemLogRecord(Record r) {
        return r != null && (BookFormats.isSystemLogFile(r.title)
                || BookFormats.isSystemLogFile(r.cloudFile));
    }

    public static boolean isComicShelf(Tombstone t) {
        return t != null && BookFormats.SHELF_COMIC.equals(
                BookFormats.shelfOf(t.format, t.shelf,
                        t.comicFolder));
    }

    /** Comic-shelf tombstone, also consulting known records /
     *  shelf stubs: an EPUB comic deleted on a device that never
     *  recorded its classification leaves a tombstone that looks
     *  like a book, but another device's stub proves it is a
     *  comic, so its deletion must not propagate while
     *  漫畫完全不同步 is on. A manual shelf on the tombstone
     *  itself always wins over the known records. */
    public static boolean isComicShelf(Tombstone t,
                                       List<Record> known) {
        if (t == null) return false;
        if (!t.shelf.isEmpty() || t.comicFolder
                || BookFormats.isComic(t.format))
            return isComicShelf(t);
        if (known != null) {
            Record probe = t.toRecord();
            return knownComicShelf(probe, known);
        }
        return false;
    }

    /**
     * Classification-only stub for a comic-shelf record, or null
     * when the record is not on the comic shelf or its content
     * hash is not known yet (a stub keys on the hash alone, so
     * an unhashed comic gets its stub after the next full sync
     * hashes it). Only hash + classification travel: no title,
     * size, cloud file name or progress.
     */
    public static Record shelfStubOf(Record r) {
        if (r == null || r.stub || isSystemLogRecord(r)) return null;
        if (!isComicShelf(r)) return null;
        String hash = !r.hash.isEmpty() ? r.hash
                : isHashId(r.id) ? r.id : "";
        if (!isHashId(hash)) return null;
        Record stub = new Record();
        stub.stub = true;
        stub.id = hash;
        stub.hash = hash;
        stub.format = r.format == null ? "" : r.format;
        stub.shelf = r.shelf == null ? "" : r.shelf;
        stub.shelfUpdatedAt = r.shelfUpdatedAt;
        stub.comicFolder = r.comicFolder;
        stub.sourceFolder = r.sourceFolder == null
                ? "" : r.sourceFolder;
        return stub;
    }

    /** Stubs for every comic-shelf record in the list (the
     *  write set while 漫畫完全不同步 is on), deduplicated by
     *  hash with classification merged like any record group. */
    public static List<Record> shelfStubsOf(List<Record> records) {
        List<Record> stubs = new ArrayList<>();
        if (records != null)
            for (Record r : records) {
                Record stub = shelfStubOf(r);
                if (stub != null) stubs.add(stub);
            }
        return dedupe(stubs);
    }

    /** Comic classification from every known record matching
     *  the probe (real records, orphans and shelf stubs alike).
     *  First-match would let an unclassified orphan shadow the
     *  stub behind it, so all matches vote: comic wins unless
     *  a manual book-shelf move is newer than every comic
     *  classification. */
    private static boolean knownComicShelf(Record probe,
                                           List<Record> known) {
        long comicAt = -1;
        long bookManualAt = -1;
        for (Record r : known) {
            if (r == null || !sameBook(probe, r)) continue;
            if (isComicShelf(r))
                comicAt = Math.max(comicAt, r.shelfUpdatedAt);
            else if (BookFormats.SHELF_BOOK.equals(r.shelf))
                bookManualAt = Math.max(bookManualAt,
                        r.shelfUpdatedAt);
        }
        return comicAt >= 0 && comicAt >= bookManualAt;
    }

    /** Is this bookmark/highlight for a comic-shelf book? Uses
     *  the entry's own shelf when recorded; legacy entries fall
     *  back to matching a known book, then to the format rule. */
    public static boolean isComicAnnotation(Annotations.Entry e,
                                            List<Record> known) {
        if (e == null) return false;
        if (!e.shelf.isEmpty() || e.comicFolder)
            return BookFormats.SHELF_COMIC.equals(
                    BookFormats.shelfOf(e.format, e.shelf,
                            e.comicFolder));
        if (known != null) {
            Record probe = new Record();
            probe.hash = e.hash; probe.legacyId = e.legacyId;
            probe.id = !e.hash.isEmpty() ? e.hash : e.legacyId;
            probe.title = e.title; probe.format = e.format;
            probe.size = e.size;
            boolean anyMatch = false;
            for (Record r : known)
                if (r != null && sameBook(probe, r)) anyMatch = true;
            if (anyMatch) return knownComicShelf(probe, known);
        }
        return BookFormats.isComic(e.format);
    }

    /**
     * Merge tombstone lists from this device + every cloud progress
     * file: same-book entries converge, keeping the newest
     * deletedAt and newest restoredAt independently, so a deletion
     * on A and a later manual re-import on B resolve by time on
     * every device.
     */
    public static List<Tombstone> mergeTombstones(
            List<Tombstone> tombstones) {
        List<Tombstone> out = new ArrayList<>();
        if (tombstones == null) return out;
        for (Tombstone t : tombstones) {
            if (t == null || (t.hash.isEmpty() && t.legacyId.isEmpty()
                    && t.cloudFile.isEmpty())) continue;
            Tombstone found = null;
            for (Tombstone o : out)
                if (sameBook(o.toRecord(), t.toRecord())) {
                    found = o; break;
                }
            if (found == null) {
                Tombstone c = new Tombstone();
                c.hash = t.hash; c.legacyId = t.legacyId;
                c.title = t.title; c.format = t.format; c.size = t.size;
                c.cloudFile = t.cloudFile;
                c.shelf = t.shelf; c.shelfUpdatedAt = t.shelfUpdatedAt;
                c.comicFolder = t.comicFolder;
                c.deletedAt = t.deletedAt; c.restoredAt = t.restoredAt;
                out.add(c);
            } else {
                if (found.hash.isEmpty()) found.hash = t.hash;
                if (found.legacyId.isEmpty()) found.legacyId = t.legacyId;
                if (found.title.isEmpty()) found.title = t.title;
                if (found.format.isEmpty()) found.format = t.format;
                if (found.size <= 0) found.size = t.size;
                if (found.cloudFile.isEmpty())
                    found.cloudFile = t.cloudFile;
                if (!t.shelf.isEmpty()
                        && t.shelfUpdatedAt > found.shelfUpdatedAt) {
                    found.shelf = t.shelf;
                    found.shelfUpdatedAt = t.shelfUpdatedAt;
                }
                found.comicFolder |= t.comicFolder;
                found.deletedAt = Math.max(found.deletedAt, t.deletedAt);
                found.restoredAt = Math.max(found.restoredAt, t.restoredAt);
            }
        }
        return out;
    }

    // ---------- hashing / identity ----------

    public static boolean isHashId(String s) {
        if (s == null || s.length() != 64) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    /** Pre-v1.6 id: first 8 bytes of SHA-256("title|size") as hex. */
    public static String legacyId(String title, long size) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest((title + "|" + size).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf((title + size).hashCode());
        }
    }

    /** Streaming SHA-256 of a book file. Blocking; background thread only. */
    public static String sha256Hex(InputStream in) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest(data)) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    // ---------- incremental close-sync (progress-only) ----------

    /** Close-sync decision: write this device's progress file,
     *  or skip the cloud entirely because nothing changed. */
    public static final int CLOSE_SYNC_SKIP = 0;
    public static final int CLOSE_SYNC_WRITE = 1;

    private static void fpField(StringBuilder sb, String v) {
        if (v == null) v = "";
        sb.append(v.length()).append(':').append(v).append(';');
    }

    private static void fpField(StringBuilder sb, long v) {
        sb.append(v).append(';');
    }

    private static void fpField(StringBuilder sb, boolean v) {
        sb.append(v ? '1' : '0').append(';');
    }

    /**
     * Canonical fingerprint of exactly what this device would
     * write into its own cloud progress file: book records
     * (progress / shelf / source folder), deletion tombstones
     * and bookmarks/highlights. Device-local fields (uri,
     * addedAt, hasLocalFile) and the write timestamp
     * (exportedAt) are excluded, and entry order does not
     * matter, so the fingerprint only changes when a
     * sync-relevant change really happened. Callers pass the
     * already-filtered write set (漫畫完全不同步 exclusion
     * applied the same way as the full sync write-back).
     */
    public static String progressStateFingerprint(
            List<Record> records, List<Tombstone> tombstones,
            List<Annotations.Entry> annotations) {
        return progressStateFingerprint(records, tombstones,
                annotations, null);
    }

    public static String progressStateFingerprint(
            List<Record> records, List<Tombstone> tombstones,
            List<Annotations.Entry> annotations,
            List<ReadingStats.Entry> stats) {
        return progressStateFingerprint(records, tombstones,
                annotations, stats, null);
    }

    public static String progressStateFingerprint(
            List<Record> records, List<Tombstone> tombstones,
            List<Annotations.Entry> annotations,
            List<ReadingStats.Entry> stats,
            List<Record> shelfStubs) {
        List<String> lines = new ArrayList<>();
        if (records != null) for (Record r : records) {
            if (r == null) continue;
            StringBuilder sb = new StringBuilder("B;");
            fpField(sb, r.id); fpField(sb, r.hash);
            fpField(sb, r.legacyId); fpField(sb, r.title);
            fpField(sb, r.format); fpField(sb, r.size);
            fpField(sb, r.offset); fpField(sb, r.pdfPage);
            fpField(sb, r.pdfTotal); fpField(sb, r.textLen);
            fpField(sb, r.pdfReflow); fpField(sb, r.pdfDirection);
            fpField(sb, r.pdfDetected); fpField(sb, r.updatedAt);
            fpField(sb, r.cloudFile); fpField(sb, r.shelf);
            fpField(sb, r.shelfUpdatedAt);
            fpField(sb, r.finished); fpField(sb, r.favorite);
            fpField(sb, r.marksUpdatedAt);
            fpField(sb, r.sourceFolder);
            fpField(sb, r.comicFolder);
            lines.add(sb.toString());
        }
        if (tombstones != null) for (Tombstone t : tombstones) {
            if (t == null) continue;
            StringBuilder sb = new StringBuilder("D;");
            fpField(sb, t.hash); fpField(sb, t.legacyId);
            fpField(sb, t.title); fpField(sb, t.format);
            fpField(sb, t.size); fpField(sb, t.cloudFile);
            fpField(sb, t.shelf); fpField(sb, t.shelfUpdatedAt);
            fpField(sb, t.comicFolder);
            fpField(sb, t.deletedAt); fpField(sb, t.restoredAt);
            lines.add(sb.toString());
        }
        if (annotations != null) for (Annotations.Entry e : annotations) {
            if (e == null) continue;
            StringBuilder sb = new StringBuilder("A;");
            fpField(sb, e.id); fpField(sb, e.kind);
            fpField(sb, e.hash); fpField(sb, e.legacyId);
            fpField(sb, e.title); fpField(sb, e.format);
            fpField(sb, e.size); fpField(sb, e.shelf);
            fpField(sb, e.comicFolder);
            fpField(sb, e.offset); fpField(sb, e.endOffset);
            fpField(sb, e.pdfPage); fpField(sb, e.pdfTotal);
            fpField(sb, e.textLen); fpField(sb, e.quote);
            fpField(sb, e.color); fpField(sb, e.style);
            fpField(sb, e.createdAt); fpField(sb, e.updatedAt);
            fpField(sb, e.deletedAt);
            lines.add(sb.toString());
        }
        if (stats != null) for (ReadingStats.Entry e : stats) {
            if (e == null) continue;
            StringBuilder sb = new StringBuilder("S;");
            fpField(sb, e.device); fpField(sb, e.date);
            fpField(sb, e.hash); fpField(sb, e.legacyId);
            fpField(sb, e.title); fpField(sb, e.format);
            fpField(sb, e.shelf); fpField(sb, e.size);
            fpField(sb, e.sourceFolder);
            fpField(sb, e.comicFolder);
            fpField(sb, e.seconds);
            lines.add(sb.toString());
        }
        if (shelfStubs != null) for (Record r : shelfStubs) {
            if (r == null) continue;
            StringBuilder sb = new StringBuilder("C;");
            fpField(sb, r.hash); fpField(sb, r.format);
            fpField(sb, r.shelf); fpField(sb, r.shelfUpdatedAt);
            fpField(sb, r.comicFolder);
            fpField(sb, r.sourceFolder);
            lines.add(sb.toString());
        }
        java.util.Collections.sort(lines);
        return sha256Hex(String.join("\n", lines)
                .getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Decide the close-time incremental sync. WRITE only when
     * the current progress state differs from the last state
     * this device successfully wrote to the cloud (full sync
     * or a previous close-sync) for the same folder. An empty
     * write set never writes: creating/overwriting the cloud
     * progress file with nothing could shrink other devices'
     * records, so that case is left to the full sync's
     * anti-shrink guard. A missing baseline (first run after
     * upgrade, folder changed) writes once, then baselines.
     */
    public static int closeSyncDecision(String currentFingerprint,
            String lastWrittenFingerprint, boolean writeSetEmpty) {
        if (writeSetEmpty) return CLOSE_SYNC_SKIP;
        if (currentFingerprint == null || currentFingerprint.isEmpty())
            return CLOSE_SYNC_SKIP;
        if (currentFingerprint.equals(lastWrittenFingerprint))
            return CLOSE_SYNC_SKIP;
        return CLOSE_SYNC_WRITE;
    }

    /** Queue background close-sync only when a cloud folder is
     *  configured and either the current state differs from the
     *  last cloud write or an earlier close left a pending
     *  marker (its write may have been interrupted). */
    public static boolean shouldQueueCloseSync(boolean hasFolder,
            boolean pendingChanges, boolean pendingMarker) {
        return hasFolder && (pendingChanges || pendingMarker);
    }

    /** A close-sync attempt is settled only when no progress
     *  change remains unwritten afterwards. A nominally failed
     *  attempt that nevertheless left nothing pending (for
     *  example the folder was cleared) needs no retry; a
     *  nominally successful write followed by a newer local
     *  change still does. */
    public static boolean closeSyncNeedsRetry(boolean resultOk,
            boolean pendingAfter) {
        return pendingAfter;
    }

    /**
     * Migrate a record to content-hash identity. The previous id is kept
     * as legacyId (unless it already was the hash) so old cloud entries
     * still match. Returns true if anything changed.
     */
    public static boolean applyHash(Record r, String hash) {
        if (hash == null || !isHashId(hash)) return false;
        boolean changed = false;
        if (!hash.equals(r.hash)) { r.hash = hash; changed = true; }
        if (!hash.equals(r.id)) {
            if (r.legacyId.isEmpty() && !r.id.isEmpty() && !isHashId(r.id))
                r.legacyId = r.id;
            r.id = hash;
            changed = true;
        }
        return changed;
    }


    // ---------- per-device progress files (v1.13) ----------

    public static final String LEGACY_PROGRESS_FILE =
            "watermelon-reader-progress.json";
    public static final String LEGACY_DEVICE_PROGRESS_PREFIX =
            "watermelon-progress-";
    public static final String DEVICE_PROGRESS_PREFIX =
            "habao-progress-";

    /** Each device writes ONLY its own progress file
     *  (habao-progress-<deviceId8>.json) and reads/merges all
     *  of them, the pre-rename watermelon-progress-<deviceId8>.json
     *  files, plus the legacy single file. Renaming the write target
     *  never deletes or overwrites the old files: they stay read-only
     *  inputs, so progress recorded only there is union-merged into
     *  the new file on the first full sync. Two devices overwriting
     *  one shared JSON through Drive SAF proved unreliable in the
     *  field (Kang v1.12: B kept reading its own 9166-byte copy,
     *  never saw A's 8751-byte write, same account, one visible
     *  HabaoSync_3 folder) — provider caching / duplicate-document
     *  behaviour on same-file writes. Distinct file names make each
     *  device's write a new/own document the other device lists. */
    public static String deviceProgressFileName(String deviceId) {
        String id = deviceId == null ? "" : deviceId.replaceAll(
                "[^A-Za-z0-9]", "").toLowerCase(Locale.ROOT);
        if (id.length() > 8) id = id.substring(0, 8);
        if (id.isEmpty()) id = "unknown0";
        while (id.length() < 8) id += "0";
        return DEVICE_PROGRESS_PREFIX + id + ".json";
    }

    public static boolean isProgressFileName(String name) {
        if (name == null) return false;
        if (LEGACY_PROGRESS_FILE.equals(name)) return true;
        return name.matches("(?:habao|watermelon)-progress-"
                + "[a-z0-9]{8}\\.json");
    }

    /** The remembered own-progress document may only be written
     *  directly when it was recorded under the CURRENT file name.
     *  Pre-rename installs cached the watermelon-progress-* document;
     *  trusting that cache after the rename would keep writing the
     *  old name (close-sync skips the cloud listing), so a missing
     *  or mismatched recorded name forces one listing to find or
     *  create habao-progress-<id>.json instead. */
    public static boolean progressCacheMatches(String recordedName,
                                               String currentName) {
        return currentName != null && currentName.equals(recordedName);
    }

    /** Parse the Drive file id out of a SAF documentId.
     *  Google Drive SAF ids look like "acc=<account>;doc=<fileId>"
     *  (sometimes with extra ;key=value parts). The doc= part is
     *  the actual Drive file id and IS comparable across devices,
     *  unlike the whole tree URI / authority+docId fingerprint,
     *  which embeds per-device grant differences (v1.12 lesson:
     *  same folder, different fingerprints on A and B).
     *  Returns null when there is no doc= part. */
    public static String driveDocIdPart(String documentId) {
        if (documentId == null) return null;
        for (String part : documentId.split(";")) {
            if (part.startsWith("doc=") && part.length() > 4)
                return part.substring(4);
        }
        return null;
    }

    /** Mask the middle of an identifier for diagnostics: keep the
     *  head and tail so two devices can compare equality without
     *  printing the full id. */
    public static String maskId(String id) {
        if (id == null || id.isEmpty()) return "未知";
        if (id.length() <= 14) return id;
        return id.substring(0, 6) + "…" + id.substring(id.length() - 6)
                + "（長" + id.length() + "）";
    }

    /** Stale-listing/cache heuristic (v1.13): the newest progress
     *  file the provider listed is older than this device's last
     *  completed sync AND the exact content fingerprint is the same
     *  as last time — the provider may be serving a cached listing
     *  that hides the other device's newer write. */
    public static boolean looksLikeStaleCache(long newestModified,
            long lastSyncTime, String contentFingerprint,
            String lastContentFingerprint) {
        return lastSyncTime > 0 && newestModified > 0
                && newestModified < lastSyncTime
                && contentFingerprint != null
                && !contentFingerprint.isEmpty()
                && contentFingerprint.equals(lastContentFingerprint);
    }

    // ---------- cloud file naming ----------

    /**
     * Cloud file name for a book: recognisable title + hash prefix, e.g.
     * "好人主管的狡猾管理學__a1b2c3d4e5f6.pdf". Same title with different
     * content yields different names; same content always the same name.
     */
    public static String cloudFileName(String title, String hash, String format) {
        String base = title == null ? "" : title.trim();
        base = base.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        if (base.length() > 60) base = base.substring(0, 60).trim();
        if (base.isEmpty()) base = "book";
        String ext = (format == null || format.isEmpty())
                ? "bin" : format.toLowerCase(Locale.ROOT);
        String prefix = hash != null && hash.length() >= 12
                ? hash.substring(0, 12) : "unknownhash0";
        return base + "__" + prefix + "." + ext;
    }

    /** Hash prefix embedded in a cloud file name, or null if none. */
    public static String hashPrefixOfCloudFile(String name) {
        if (name == null) return null;
        int sep = name.lastIndexOf("__");
        if (sep < 0) return null;
        String rest = name.substring(sep + 2);
        int dot = rest.lastIndexOf('.');
        if (dot > 0) rest = rest.substring(0, dot);
        if (rest.length() != 12) return null;
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return null;
        }
        return rest;
    }

    // ---------- download skip: local same-title / bad cloud file ----------
    //
    // Kang: 《英倫魔法師1-3》 failed every sync with
    // 下載檔案雜湊不一致，已刪除 — the cloud file's content
    // does not match the record hash (corrupt/truncated upload,
    // or a different edition's file paired with this record),
    // the download is deleted, no local file remains, so the
    // next sync plans the same download forever and the sync
    // always reports 未完全成功. Two escapes:
    //   1. A same-title book already in the local original
    //      library satisfies the download: skip it, no error,
    //      no duplicate copy wasting space.
    //   2. A cloud file proven bad (hash mismatch) is marked
    //      and skipped on later syncs instead of retrying
    //      forever; the status notes it once per sync as
    //      ignorable, not as a failure. The marker keys on
    //      hash + file name + size + modified time, so a
    //      re-uploaded/fixed cloud file is retried.

    /** Title comparison key for the same-title local check:
     *  whitespace-insensitive, cloud hash suffix stripped. */
    public static String normalizeTitleForMatch(String title) {
        if (title == null) return "";
        return title.trim()
                .replaceAll("__[0-9a-f]{12}$", "")
                .replaceAll("\\s+", "")
                .toLowerCase(Locale.ROOT);
    }

    /** Same title (and format, when both known) as a local
     *  book the caller proved readable in the original
     *  library / local shelf. */
    public static boolean sameTitleBook(String titleA, String formatA,
                                        String titleB, String formatB) {
        String a = normalizeTitleForMatch(titleA);
        if (a.isEmpty() || !a.equals(normalizeTitleForMatch(titleB)))
            return false;
        return formatA == null || formatA.isEmpty()
                || formatB == null || formatB.isEmpty()
                || formatA.equalsIgnoreCase(formatB);
    }

    /** True when the cloud file name embeds a hash prefix
     *  that contradicts the record hash: downloading it can
     *  only fail verification, so skip without transferring. */
    public static boolean cloudFileHashMismatch(String recordHash,
                                                String cloudFileName) {
        String prefix = hashPrefixOfCloudFile(cloudFileName);
        return prefix != null && recordHash != null
                && recordHash.length() >= 12
                && !recordHash.startsWith(prefix);
    }

    /** Marker key for a proven-bad cloud file. Any change to
     *  the record hash or the cloud file (name/size/modified)
     *  yields a different key, so a fixed re-upload retries. */
    public static String badCloudFileKey(String recordHash,
            String cloudFileName, long size, long modified) {
        String h = recordHash == null ? "" : recordHash;
        String n = cloudFileName == null ? "" : cloudFileName;
        return h + "|" + n + "|" + size + "|" + modified;
    }

    public static boolean isBadCloudFile(
            java.util.Set<String> markers, String recordHash,
            String cloudFileName, long size, long modified) {
        return markers != null && markers.contains(badCloudFileKey(
                recordHash, cloudFileName, size, modified));
    }

    /** Does the cloud listing already hold this book's file? */
    public static String findCloudFile(Record r, List<String> cloudFiles) {
        if (cloudFiles == null) return null;
        if (!r.cloudFile.isEmpty() && cloudFiles.contains(r.cloudFile))
            return r.cloudFile;
        if (r.hash.length() >= 12) {
            String prefix = r.hash.substring(0, 12);
            for (String name : cloudFiles)
                if (prefix.equals(hashPrefixOfCloudFile(name))) return name;
        }
        return null;
    }

    /** Batch upload-confirmation decision for ONE cloud listing. */
    public static class UploadConfirmPlan {
        /** Parallel to the uploaded list: the confirmed cloud
         *  file name, or null when that upload is not visible
         *  in the listing yet. */
        public final List<String> confirmedNames = new ArrayList<>();
        /** Indices into the uploaded list not visible yet. */
        public final List<Integer> unconfirmedIndices =
                new ArrayList<>();
        public int confirmedCount = 0;
    }

    /**
     * Confirm a whole batch of finished uploads against a single
     * cloud listing taken after the last upload, instead of
     * re-listing every books/ folder plus the root after each
     * book (the listing, not the transfer, dominated sync time
     * with many small books). Each record is judged
     * independently by the same findCloudFile rule as the old
     * per-book confirmation (exact cloud name first, then the
     * embedded hash prefix, so a provider-renamed file still
     * confirms), and a confirmed name is NOT consumed: two
     * records matching the same cloud file both confirm, exactly
     * as repeated per-book listings would have judged them.
     * A record missing from the listing is merely unconfirmed —
     * Drive SAF propagation delay can hide a just-uploaded file
     * — never proof the upload failed: the caller reports it as
     * 未確認／請稍後再同步一次 (sync not fully successful) and
     * the next sync's pre-upload re-list drops it from the
     * upload plan once it becomes visible, so it is not
     * uploaded a second time. Caller supplies bare names (root
     * fallback prefix already stripped).
     */
    public static UploadConfirmPlan confirmUploadedFiles(
            List<Record> uploaded, List<String> cloudNames) {
        UploadConfirmPlan plan = new UploadConfirmPlan();
        if (uploaded == null) return plan;
        for (int i = 0; i < uploaded.size(); i++) {
            Record r = uploaded.get(i);
            String confirmed = r == null ? null
                    : findCloudFile(r, cloudNames);
            plan.confirmedNames.add(confirmed);
            if (confirmed != null) plan.confirmedCount++;
            else plan.unconfirmedIndices.add(i);
        }
        return plan;
    }

    /**
     * Is this SAF MIME type a folder? Providers disagree: the Android
     * external-storage provider uses vnd.android.document/directory,
     * Google Drive uses application/vnd.google-apps.folder, and others
     * vary. v1.6 only recognised the Android type, so on Google Drive
     * the cloud books/ folder was never found on the downloading
     * device and no book ever downloaded (Kang's v1.6 report).
     */
    public static boolean isDirectoryMime(String mime) {
        if (mime == null) return false;
        String m = mime.toLowerCase(Locale.ROOT);
        return m.equals("vnd.android.document/directory")
                || m.contains("folder")
                || m.equals("application/vnd.google-apps.folder");
    }

    /**
     * Is this cloud-folder child the books/ folder — including the
     * renamed duplicates providers create when two devices create
     * "books" at the same time (Kang 2026-12-14: Google Drive
     * showed "books" AND "books (1)", each holding some of the
     * uploaded books, and the old exact-name check never read the
     * "(1)" folder, so those books looked missing). Only the
     * provider's own duplicate suffixes count: "books",
     * "books (1)", "books (2)", ..., "books (copy)". A user's own
     * "books 2024" or "my books" folder in the sync root is NOT
     * adopted. Case-insensitive: providers that fold case would
     * treat "Books" as the same folder anyway.
     */
    public static boolean isBooksDirName(String name) {
        return booksDirRank(name) >= 0;
    }

    /**
     * Upload-target preference among books/ folders: the exact
     * "books" wins (0), then the lowest duplicate suffix, so new
     * uploads consolidate into one folder while every duplicate
     * is still read (merged) on download. -1 = not a books folder.
     */
    public static int booksDirRank(String name) {
        if (name == null) return -1;
        String n = name.trim().toLowerCase(Locale.ROOT);
        if (n.equals("books")) return 0;
        if (!n.startsWith("books (") || !n.endsWith(")")) return -1;
        String inner = n.substring(7, n.length() - 1).trim();
        if (inner.equals("copy")) return Integer.MAX_VALUE;
        if (inner.isEmpty()) return -1;
        for (int i = 0; i < inner.length(); i++)
            if (!Character.isDigit(inner.charAt(i))) return -1;
        try {
            long v = Long.parseLong(inner);
            if (v <= 0) return -1;
            return v >= Integer.MAX_VALUE
                    ? Integer.MAX_VALUE - 1 : (int) v;
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE - 1;
        }
    }

    // ---------- duplicate same-name files inside books/ ----------
    //
    // Kang 2026-12-15: Drive books/ held TWO copies of every book
    // under the identical cloud name (hash suffix included).
    // Drive allows same-name files, and the upload plan was made
    // from the listing taken at sync start: when that SAF listing
    // was stale/missing the other device's upload (or this
    // device's earlier unconfirmed upload), the book was uploaded
    // again and the temp->final rename created a second copy
    // instead of replacing. vc59 merged duplicate books FOLDERS
    // but never same-name duplicates inside one folder, and
    // cloudFileByName (a name->file map) silently collapsed them
    // so nothing downstream ever noticed.

    /** Duplicate-cleanup decision for one folder listing. */
    public static class DuplicatePlan {
        /** Indices into the input lists safe to delete. */
        public final List<Integer> deleteIndices = new ArrayList<>();
        /** Names kept in full because copies differ in size
         *  (or size is unknown): reported, never deleted. */
        public final List<String> keptDifferentSize = new ArrayList<>();
    }

    /**
     * Plan same-name duplicate cleanup for ONE books/ folder.
     * Conservative, in order:
     *  - only exact same name groups with 2+ copies are touched;
     *    a single copy is never touched;
     *  - progress files and temp transfer files are never
     *    touched (progress lives in the sync root, but the guard
     *    keeps this safe wherever it is pointed);
     *  - copies are deleted only when EVERY copy has the same
     *    known size > 0 (cloud names embed the content-hash
     *    prefix, so same name + same size = same book); the
     *    first-listed copy is kept, the rest are deleted;
     *  - any size difference or unknown (<=0) size keeps every
     *    copy and reports the name.
     * Caller orders the listing (oldest first) so the kept copy
     * is the original upload.
     */
    public static DuplicatePlan planDuplicateCleanup(
            List<String> names, List<Long> sizes) {
        DuplicatePlan plan = new DuplicatePlan();
        if (names == null || sizes == null) return plan;
        java.util.Map<String, List<Integer>> byName =
                new java.util.LinkedHashMap<>();
        int n = Math.min(names.size(), sizes.size());
        for (int i = 0; i < n; i++) {
            String name = names.get(i);
            if (name == null || name.isEmpty()) continue;
            if (isProgressFileName(name)) continue;
            if (name.contains(".habao-uploading-")
                    || name.contains(".habao-downloading-")
                    || name.contains(".habao-writing-")) continue;
            byName.computeIfAbsent(name,
                    k -> new ArrayList<>()).add(i);
        }
        for (java.util.Map.Entry<String, List<Integer>> e
                : byName.entrySet()) {
            List<Integer> idx = e.getValue();
            if (idx.size() < 2) continue;
            long size = sizes.get(idx.get(0)) == null
                    ? 0 : sizes.get(idx.get(0));
            boolean allSame = size > 0;
            for (int i : idx) {
                Long s = sizes.get(i);
                if (s == null || s != size) allSame = false;
            }
            if (!allSame) {
                plan.keptDifferentSize.add(e.getKey());
                continue;
            }
            for (int k = 1; k < idx.size(); k++)
                plan.deleteIndices.add(idx.get(k));
        }
        return plan;
    }

    /**
     * planDuplicateCleanup over a merged listing spanning several
     * books/ folders (the sync-start cloudFilesAll snapshot),
     * without re-listing each folder. The cleanup scope is
     * unchanged — duplicates are judged INSIDE one folder only:
     * entries are grouped by folderId first, each group is
     * ordered oldest-first (modified ascending, stable for ties)
     * and judged by planDuplicateCleanup, so a same-name copy in
     * a DIFFERENT books/ folder (or a root-fallback file, which
     * the caller leaves out or marks with an empty folderId)
     * never causes a deletion here; folder consolidation owns
     * the cross-folder case. Entries with a null/empty folderId
     * (location unknown) are never deleted. Delete indices refer
     * to the input lists; keptDifferentSize may repeat a name
     * once per folder that kept it, as the old per-folder
     * listings reported it. A duplicate that appears after the
     * snapshot was taken is cleaned next sync, not this one.
     */
    public static DuplicatePlan planDuplicateCleanupGrouped(
            List<String> names, List<Long> sizes,
            List<Long> modifieds, List<String> folderIds) {
        DuplicatePlan plan = new DuplicatePlan();
        if (names == null || sizes == null || folderIds == null)
            return plan;
        int n = Math.min(names.size(),
                Math.min(sizes.size(), folderIds.size()));
        Map<String, List<Integer>> byFolder = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            String folder = folderIds.get(i);
            String name = names.get(i);
            if (folder == null || folder.isEmpty()) continue;
            if (name == null || name.isEmpty()) continue;
            byFolder.computeIfAbsent(folder,
                    k -> new ArrayList<>()).add(i);
        }
        for (List<Integer> group : byFolder.values()) {
            // Oldest first so the kept copy is the original
            // upload; the sort is stable, so equal mtimes keep
            // listing order (identical name+size either way).
            group.sort((a, b) -> Long.compare(
                    modifiedAt(modifieds, a), modifiedAt(modifieds, b)));
            List<String> groupNames = new ArrayList<>();
            List<Long> groupSizes = new ArrayList<>();
            for (int i : group) {
                groupNames.add(names.get(i));
                groupSizes.add(sizes.get(i));
            }
            DuplicatePlan sub =
                    planDuplicateCleanup(groupNames, groupSizes);
            for (int idx : sub.deleteIndices)
                plan.deleteIndices.add(group.get(idx));
            plan.keptDifferentSize.addAll(sub.keptDifferentSize);
        }
        return plan;
    }

    private static long modifiedAt(List<Long> modifieds, int i) {
        if (modifieds == null || i >= modifieds.size()) return 0;
        Long m = modifieds.get(i);
        return m == null ? 0 : m;
    }

    // ---------- cloud comic cleanup under 漫畫完全不同步 ----------
    //
    // Kang 2026-12-15: comics are set to never sync, but early /
    // mistaken syncs may already have uploaded comic files into
    // the cloud books/ folder. He asked whether those can be
    // compared and removed. Deleting cloud files is destructive,
    // so the rule is deliberately narrow (see plan below): only
    // a cloud file positively identified as a comic-shelf book
    // that this device holds in its ORIGINAL library is removed.
    // Anything unknown, ambiguous, or only present as a
    // downloaded copy stays exactly where it is.

    /** Cloud-comic-cleanup decision for one books/ listing. */
    public static class ComicCleanupPlan {
        /** Indices into the input lists safe to delete. */
        public final List<Integer> deleteIndices = new ArrayList<>();
    }

    /**
     * Plan removal of mistakenly-synced comic files from the
     * cloud books/ folder(s). Conservative, in order:
     *  - comicNoSync off: delete nothing (comics sync normally);
     *  - a cloud file is deleted only when ALL hold:
     *    * its name embeds a hash prefix matching a local record
     *      the caller proved is in the ORIGINAL library
     *      (originalRecords), readable, with known hash and size;
     *    * that record's effective shelf is the comic shelf
     *      (manual move wins, comic-folder auto-shelf counts);
     *    * the cloud size is known and exactly equals the local
     *      size, and the extension matches the record format;
     *    * no local record with the same hash sits on the book
     *      shelf (conflicting classification = ambiguous, keep);
     *  - progress files and temp transfer files never touched;
     *  - cloud files with no matching original-library comic
     *    (unknown books, other devices' comics, a comic only
     *    present here as a single-book download into the sync
     *    area) are kept: this device cannot prove they are its
     *    own mistaken uploads, and deleting them could take the
     *    only copy another device relies on.
     * Reading-stats sync is unaffected (stats live in the
     * progress JSON, which is never touched here).
     */
    public static ComicCleanupPlan planCloudComicCleanup(
            boolean comicNoSync, List<Record> originalRecords,
            List<Record> allLocalRecords,
            List<String> names, List<Long> sizes) {
        ComicCleanupPlan plan = new ComicCleanupPlan();
        if (!comicNoSync || originalRecords == null
                || names == null || sizes == null) return plan;
        // Hash prefixes positively identified as original-library
        // comics, with the size/format the cloud copy must match.
        java.util.Map<String, Record> comicByPrefix =
                new java.util.LinkedHashMap<>();
        for (Record r : originalRecords) {
            if (r == null || !r.hasLocalFile || r.localUnreadable)
                continue;
            if (!isComicShelf(r)) continue;
            if (r.hash == null || r.hash.length() < 12) continue;
            if (r.size <= 0) continue;
            comicByPrefix.put(r.hash.substring(0, 12), r);
        }
        if (comicByPrefix.isEmpty()) return plan;
        // Veto: same hash classified as a book anywhere locally.
        java.util.Set<String> vetoed = new java.util.HashSet<>();
        if (allLocalRecords != null)
            for (Record r : allLocalRecords) {
                if (r == null || r.hash == null
                        || r.hash.length() < 12) continue;
                String prefix = r.hash.substring(0, 12);
                if (comicByPrefix.containsKey(prefix)
                        && !isComicShelf(r))
                    vetoed.add(prefix);
            }
        int n = Math.min(names.size(), sizes.size());
        for (int i = 0; i < n; i++) {
            String name = names.get(i);
            if (name == null || name.isEmpty()) continue;
            if (isProgressFileName(name)) continue;
            if (name.contains(".habao-uploading-")
                    || name.contains(".habao-downloading-")
                    || name.contains(".habao-writing-")) continue;
            String prefix = hashPrefixOfCloudFile(name);
            if (prefix == null || vetoed.contains(prefix)) continue;
            Record r = comicByPrefix.get(prefix);
            if (r == null) continue;
            Long size = sizes.get(i);
            if (size == null || size.longValue() != r.size) continue;
            if (r.format != null && !r.format.isEmpty()) {
                int dot = name.lastIndexOf('.');
                String ext = dot > 0 ? name.substring(dot + 1)
                        .toLowerCase(Locale.ROOT) : "";
                if (!ext.equals(r.format.toLowerCase(Locale.ROOT)))
                    continue;
            }
            plan.deleteIndices.add(i);
        }
        return plan;
    }

    /**
     * Records synthesised from cloud book files that no progress-JSON
     * entry accounts for (e.g. the uploading device wrote the book
     * file but its JSON write failed, or the JSON was lost). Without
     * this, orphaned cloud files were invisible and never downloaded.
     * The full hash is unknown until download, so hash stays empty and
     * the caller fills it in from the downloaded bytes.
     *
     * Shelf stubs in `known` do NOT account for a cloud file: the
     * orphan must still be synthesised so that (a) with
     * 漫畫完全不同步 on, plan() can exclude the orphan+stub group
     * instead of downloading it, and (b) with the switch off, the
     * comic still downloads normally with the stub's classification.
     */
    public static List<Record> orphanRecords(List<String> cloudFiles,
                                             List<Record> known) {
        return orphanRecords(cloudFiles, known, null);
    }

    /**
     * As above, additionally recovering the orphan's shelf
     * classification from reading-stats entries (v2.0, Kang:
     * device C downloaded 38 EPUB/MOBI/PDF comics). While
     * 漫畫完全不同步 is on, comic progress records are never
     * written to the cloud, so a comic file left in books/ is an
     * orphan whose only classification evidence used to be its
     * extension — and EPUB/MOBI/PDF comics look exactly like
     * books. Reading stats DO sync under the switch (only the
     * seconds travel) and each entry carries shelf/comicFolder,
     * so matching the cloud file's hash prefix against stats
     * hashes restores the classification before plan() decides.
     * No stats entry (never read, or read before stats existed)
     * leaves the orphan classified by format alone, as before;
     * the shelf stub written by a device holding the comic is
     * the other half of the fix.
     */
    public static List<Record> orphanRecords(List<String> cloudFiles,
                                             List<Record> known,
                                             List<ReadingStats.Entry> stats) {
        List<Record> orphans = new ArrayList<>();
        if (cloudFiles == null) return orphans;
        for (String name : cloudFiles) {
            if (BookFormats.isSystemLogFile(name)) continue;
            String prefix = hashPrefixOfCloudFile(name);
            if (prefix == null) continue;
            boolean accounted = false;
            if (known != null) {
                for (Record r : known) {
                    if (r == null || r.stub) continue;
                    if (name.equals(r.cloudFile)
                            || (r.hash.length() >= 12
                            && prefix.equals(r.hash.substring(0, 12)))) {
                        accounted = true;
                        break;
                    }
                }
            }
            if (accounted) continue;
            Record r = new Record();
            r.id = "cloud:" + prefix;
            r.cloudFile = name;
            String base = name.substring(0, name.lastIndexOf("__"));
            r.title = base.isEmpty() ? "雲端書籍" : base;
            int dot = name.lastIndexOf('.');
            r.format = dot > 0 ? name.substring(dot + 1)
                    .toLowerCase(Locale.ROOT) : "";
            r.hasLocalFile = false;
            applyStatsClassification(r, prefix, stats);
            orphans.add(r);
        }
        return orphans;
    }

    /** Fill an orphan's shelf/comicFolder/sourceFolder (and a
     *  fuller title) from stats entries whose hash starts with
     *  the cloud file's hash prefix. Manual shelf: the entry
     *  with the newest date wins; a same-date conflict resolves
     *  to comic, so an ambiguous orphan is kept off a
     *  漫畫完全不同步 device rather than downloaded (a shelf
     *  stub or real record with a shelfUpdatedAt still outranks
     *  this guess in mergeGroup). comicFolder is OR-ed, matching
     *  every other merge in this file. */
    private static void applyStatsClassification(
            Record orphan, String hashPrefix,
            List<ReadingStats.Entry> stats) {
        if (stats == null) return;
        String bestShelf = "";
        String bestDate = "";
        for (ReadingStats.Entry e : stats) {
            if (e == null || e.hash == null
                    || e.hash.length() < 12
                    || !e.hash.startsWith(hashPrefix)) continue;
            orphan.comicFolder |= e.comicFolder;
            if (orphan.sourceFolder.isEmpty()
                    && e.sourceFolder != null
                    && !e.sourceFolder.isEmpty())
                orphan.sourceFolder = e.sourceFolder;
            if (e.title != null
                    && e.title.length() > orphan.title.length())
                orphan.title = e.title;
            String shelf = e.shelf == null ? "" : e.shelf;
            if (!BookFormats.SHELF_BOOK.equals(shelf)
                    && !BookFormats.SHELF_COMIC.equals(shelf))
                continue;
            String date = e.date == null ? "" : e.date;
            if (bestShelf.isEmpty()
                    || date.compareTo(bestDate) > 0
                    || (date.equals(bestDate)
                    && BookFormats.SHELF_COMIC.equals(shelf))) {
                bestShelf = shelf;
                bestDate = date;
            }
        }
        if (!bestShelf.isEmpty()) orphan.shelf = bestShelf;
    }

    // ---------- merge + transfer planning (v1.10 union merge) ----------

    /**
     * Are two records the same book? Identity evidence, strongest first:
     * same content hash; same cloud file (its name embeds the hash
     * prefix); cloud-file hash prefix matching the other's hash; same
     * legacy title+size id. Legacy evidence is rejected when both sides
     * know different content hashes (same title+size, different edition
     * must stay two books), and when a cloud-file hash prefix contradicts
     * the other side's hash (orphan file of a different edition).
     */
    public static boolean sameBook(Record a, Record b) {
        String ha = !a.hash.isEmpty() ? a.hash : isHashId(a.id) ? a.id : "";
        String hb = !b.hash.isEmpty() ? b.hash : isHashId(b.id) ? b.id : "";
        if (!ha.isEmpty() && !hb.isEmpty()) return ha.equals(hb);
        String pa = hashPrefixOfCloudFile(a.cloudFile);
        String pb = hashPrefixOfCloudFile(b.cloudFile);
        if (pa != null && !hb.isEmpty()) return hb.startsWith(pa);
        if (pb != null && !ha.isEmpty()) return ha.startsWith(pb);
        if (!a.cloudFile.isEmpty() && a.cloudFile.equals(b.cloudFile))
            return true;
        if (pa != null && pb != null) return pa.equals(pb);
        // Orphan cloud records carry id "cloud:<hash12>".
        if (a.id.startsWith("cloud:") && !hb.isEmpty())
            return hb.startsWith(a.id.substring(6));
        if (b.id.startsWith("cloud:") && !ha.isEmpty())
            return ha.startsWith(b.id.substring(6));
        // Legacy evidence: stored legacyId, or the id recomputed
        // from current title+size (titles can change after migration
        // when metadata is read, leaving the stored legacyId stale).
        if (a.size <= 0 || a.size != b.size) return false;
        java.util.Set<String> la = new java.util.HashSet<>();
        la.add(a.effectiveLegacyId());
        la.add(legacyId(a.title, a.size));
        return la.contains(b.effectiveLegacyId())
                || la.contains(legacyId(b.title, b.size));
    }

    private static double progressFraction(Record r) {
        // v1.12: mode-aware, same definition as the display
        // (ProgressCore). Before, textLen won even for PDF-original
        // records, so a stale reflow offset could make a 72%
        // original-mode record look like ~38% to the merge guards.
        double p = ProgressCore.percent(r.format, r.pdfReflow,
                r.offset, r.textLen, r.pdfPage, r.pdfTotal);
        if (p > 0) return p;
        return r.offset > 0 || r.pdfPage > 0 ? 0.5 : 0;
    }

    private static String pctText(Record r) {
        return Math.round(progressFraction(r) * 100) + "%";
    }

    private static String timeText(long epochMs) {
        if (epochMs <= 0) return "無時間";
        return new java.text.SimpleDateFormat("MM/dd HH:mm:ss",
                java.util.Locale.TAIWAN)
                .format(new java.util.Date(epochMs));
    }

    private static boolean hasProgress(Record r) {
        return r.offset > 0 || r.pdfPage > 0;
    }

    /** Fraction is only comparable when a denominator is known;
     *  progressFraction's 0.5 fallback for denominator-less
     *  records must not trigger the regression guard. */
    private static boolean hasDenominator(Record r) {
        return r.textLen > 0 || r.pdfTotal > 0;
    }

    /**
     * Pick the record whose progress wins inside one book component.
     * Newest updatedAt wins, EXCEPT that a zero-progress record never
     * overrides real progress: opening a book (or scanning/downloading
     * it) used to stamp "now" onto a 0%/page-snapped record, which then
     * beat the other device's genuine progress (Kang v1.9: B opened a
     * downloaded PDF at 0% and outranked A's 72%). v1.10 also stops
     * stamping time on open, but this guard repairs already-polluted
     * records. Trade-off: deliberately jumping back to page 1 does not
     * propagate over nonzero progress on another device.
     */
    private static Record progressWinner(List<Record> group) {
        Record best = null;
        for (Record r : group) {
            if (best == null
                    || r.updatedAt > best.updatedAt
                    || (r.updatedAt == best.updatedAt
                    && progressFraction(r) > progressFraction(best)))
                best = r;
        }
        // Near-zero guard (v1.11): opening a downloaded PDF and
        // flipping one page stamps "now" onto a ~0% record
        // (pdfPage=1 of 300 displays 0% but hasProgress() is true).
        // That must not outrank the other device's substantial
        // progress (Kang: B opened 邪惡力量 at ~0% 12:04, A was at
        // 72%). A deliberate restart from the beginning only
        // propagates once it passes the near-zero band.
        if (best != null && progressFraction(best) < 0.02) {
            Record bestSubstantial = null;
            for (Record r : group) {
                if (progressFraction(r) <= 0.10) continue;
                if (bestSubstantial == null
                        || r.updatedAt > bestSubstantial.updatedAt)
                    bestSubstantial = r;
            }
            if (bestSubstantial != null) return bestSubstantial;
        }
        // Large-regression guard (v2.2 vc69): newest-wins let a
        // stale device that flipped a few pages at an old position
        // (6%, newer timestamp) overwrite another device's real
        // progress (33%, older timestamp) — Kang 2026-12-18,
        // device D vs C. A newest record more than 10 percentage
        // points behind another copy is treated as a conflict:
        // keep the higher progress instead of silently applying
        // the regression. Deliberate jump-back stays possible:
        // an explicit jump stamps progressJumpAt after the other
        // copy's updatedAt and is exempt. Reading backwards page
        // by page past the threshold is blocked the same way;
        // the sync result says so and names jump-to-page as the
        // way to confirm the lower position.
        if (best != null && hasDenominator(best)) {
            Record highest = null;
            for (Record r : group) {
                if (!hasDenominator(r)) continue;
                if (highest == null
                        || progressFraction(r)
                                > progressFraction(highest)
                        || (progressFraction(r)
                                == progressFraction(highest)
                            && r.updatedAt > highest.updatedAt))
                    highest = r;
            }
            if (highest != null && highest != best
                    && progressFraction(highest)
                            - progressFraction(best) > 0.10
                    && best.progressJumpAt <= highest.updatedAt)
                return highest;
        }
        if (best != null && !hasProgress(best)) {
            Record bestNonZero = null;
            for (Record r : group) {
                if (!hasProgress(r)) continue;
                if (bestNonZero == null
                        || r.updatedAt > bestNonZero.updatedAt
                        || (r.updatedAt == bestNonZero.updatedAt
                        && progressFraction(r)
                        > progressFraction(bestNonZero)))
                    bestNonZero = r;
            }
            if (bestNonZero != null) best = bestNonZero;
        }
        return best;
    }

    /** Merge all records known to be one book into a single record. */
    private static Record mergeGroup(List<Record> group) {
        Record winner = progressWinner(group);
        Record m = winner.copy();
        // Identity + descriptive fields: take the most complete values
        // from any member; progress fields stay the winner's.
        for (Record r : group) {
            String h = !r.hash.isEmpty() ? r.hash
                    : isHashId(r.id) ? r.id : "";
            if (!h.isEmpty() && m.hash.isEmpty()) m.hash = h;
            if (m.legacyId.isEmpty() && !r.legacyId.isEmpty())
                m.legacyId = r.legacyId;
            if (m.cloudFile.isEmpty() && !r.cloudFile.isEmpty())
                m.cloudFile = r.cloudFile;
            if (r.title.length() > m.title.length()) m.title = r.title;
            if (m.format.isEmpty()) m.format = r.format;
            if (r.size > m.size) m.size = r.size;
            if (r.textLen > m.textLen) m.textLen = r.textLen;
            if (r.pdfTotal > m.pdfTotal) m.pdfTotal = r.pdfTotal;
            // Manual shelf: newest manual move wins, regardless of
            // which copy won the reading-progress merge. A winner
            // with no manual shelf at all also takes another
            // copy's shelf at the same timestamp (shelf stubs and
            // stats-classified orphans carry shelfUpdatedAt 0 when
            // the move predates the field; without this their
            // classification would be dropped in the merge).
            if (!r.shelf.isEmpty()
                    && (r.shelfUpdatedAt > m.shelfUpdatedAt
                    || (m.shelf.isEmpty()
                    && r.shelfUpdatedAt == m.shelfUpdatedAt))) {
                m.shelf = r.shelf;
                m.shelfUpdatedAt = r.shelfUpdatedAt;
            }
            // Reader marks: newest marking wins both flags,
            // like the manual shelf. A copy that never marked
            // (marksUpdatedAt 0, old version) never clears a
            // mark; at equal timestamps flags union, so two
            // devices marking different flags in the same
            // millisecond keep both.
            if (r.marksUpdatedAt > m.marksUpdatedAt) {
                m.finished = r.finished;
                m.favorite = r.favorite;
                m.marksUpdatedAt = r.marksUpdatedAt;
            } else if (r.marksUpdatedAt == m.marksUpdatedAt
                    && r.marksUpdatedAt > 0) {
                m.finished |= r.finished;
                m.favorite |= r.favorite;
            }
            // Source folder: any copy that knows it fills the
            // gap (old-version records without it never clear
            // it); the progress winner's value stands when set.
            if (m.sourceFolder.isEmpty() && !r.sourceFolder.isEmpty())
                m.sourceFolder = r.sourceFolder;
            // Comic-folder hint: any copy found under a comic
            // folder shelves it as a comic everywhere (manual
            // move still wins); old records without the field
            // never clear it.
            m.comicFolder |= r.comicFolder;
            m.hasLocalFile |= r.hasLocalFile;
            m.localUnreadable |= r.localUnreadable;
        }
        // v1.12: totals are the group maximum (above); rescale the
        // winner's position onto that basis so its percentage does
        // not change just because another copy knew a different
        // extracted-text length / page total.
        m.offset = ProgressCore.rescaleOffset(winner.offset,
                winner.textLen, m.textLen);
        if (winner.pdfTotal > 0 && m.pdfTotal > winner.pdfTotal)
            m.pdfPage = ProgressCore.pageForFraction(
                    (winner.pdfPage + 1) / (double) winner.pdfTotal,
                    m.pdfTotal);
        // Keep the two PDF position fields consistent with each
        // other: switching original<->reflow must land at the same
        // percentage, not at whichever stale field the other mode
        // last wrote (72% original vs 38% reflow, Kang v1.11).
        if ("pdf".equals(m.format) && m.textLen > 0 && m.pdfTotal > 0) {
            if (m.pdfReflow) {
                m.pdfPage = ProgressCore.pageForFraction(
                        m.offset / (double) m.textLen, m.pdfTotal);
            } else {
                m.offset = ProgressCore.offsetForFraction(
                        (m.pdfPage + 1) / (double) m.pdfTotal,
                        m.textLen);
            }
        }
        if (m.hasLocalFile) m.localUnreadable = false;
        // A group is a stub only when every member is one; any
        // real record/orphan makes the merged record a real book
        // that merely borrowed the stub's classification.
        m.stub = true;
        for (Record r : group) if (!r.stub) m.stub = false;
        if (!m.hash.isEmpty()) {
            if (m.legacyId.isEmpty() && !m.id.isEmpty()
                    && !isHashId(m.id) && !m.id.startsWith("cloud:"))
                m.legacyId = m.id;
            m.id = m.hash;
        } else if (m.id.startsWith("cloud:") && !m.legacyId.isEmpty()) {
            m.id = m.legacyId;
        }
        if (m.legacyId.isEmpty()) m.legacyId = m.effectiveLegacyId();
        // updatedAt is the progress winner's, NOT the group maximum:
        // a polluted newer zero-progress stamp must not keep winning.
        m.updatedAt = winner.updatedAt;
        return m;
    }

    /** Group records into same-book components (union-find over
     *  sameBook evidence). Order of first appearance is preserved. */
    private static List<List<Record>> components(List<Record> records) {
        int n = records.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        for (int i = 0; i < n; i++)
            for (int j = i + 1; j < n; j++)
                if (sameBook(records.get(i), records.get(j))) {
                    int ri = i, rj = j;
                    while (parent[ri] != ri) ri = parent[ri];
                    while (parent[rj] != rj) rj = parent[rj];
                    if (ri != rj) parent[rj] = ri;
                }
        Map<Integer, List<Record>> byRoot = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            int r = i;
            while (parent[r] != r) r = parent[r];
            byRoot.computeIfAbsent(r, k -> new ArrayList<>())
                    .add(records.get(i));
        }
        return new ArrayList<>(byRoot.values());
    }

    /**
     * Collapse duplicate records of the same book (hash record +
     * legacy record + downloaded record + orphan record) into one.
     * Used for the cloud JSON, the local library and diagnostics, so
     * counts are stable across syncs instead of inflating while
     * duplicates exist and shrinking once hashes converge (Kang v1.9:
     * 18 records one sync, 15 the next).
     */
    public static List<Record> dedupe(List<Record> records) {
        List<Record> out = new ArrayList<>();
        if (records == null) return out;
        for (List<Record> group : components(records))
            out.add(mergeGroup(group));
        return out;
    }

    /**
     * Reattach a pre-clear snapshot record to the same book after
     * 「清空書庫並重新掃描」: the fresh record (rescanned file,
     * cloud record, manual re-open) carries the current file
     * identity, the snapshot carries the reading progress /
     * manual shelf / cloud file name that clearing the local
     * library must not lose (comic-no-sync progress exists
     * nowhere else). Progress resolves by the usual winner
     * guards, so a fresh record with genuinely newer progress
     * (e.g. from the cloud) still wins, and a fresh zero-progress
     * rescan record (mtime-stamped) never erases real progress.
     * Fresh title / source folder win when known: the rescan is
     * ground truth for where the file lives now.
     */
    public static Record restoreClearedSnapshot(Record fresh,
                                                Record snapshot) {
        if (fresh == null) return snapshot == null ? null
                : snapshot.copy();
        if (snapshot == null) return fresh.copy();
        List<Record> both = new ArrayList<>();
        both.add(fresh);
        both.add(snapshot);
        Record m = mergeGroup(both);
        if (!fresh.title.isEmpty()) m.title = fresh.title;
        if (!fresh.sourceFolder.isEmpty())
            m.sourceFolder = fresh.sourceFolder;
        if (!fresh.format.isEmpty()) m.format = fresh.format;
        if (fresh.size > 0) m.size = fresh.size;
        return m;
    }

    /**
     * Plan one sync round as a UNION merge (v1.10): every distinct
     * book on either side survives; records of the same book under
     * different identity keys (content hash / legacy id / cloud file)
     * converge into one. Nothing is dropped except books with an
     * effective deletion tombstone (see plan(..., tombstones)).
     *
     * @param local      this device's books (hash filled where computable;
     *                   hasLocalFile/localUnreadable set by the caller)
     * @param remote     books from the cloud progress JSON (may be legacy
     *                   format: id = legacy id, no hash/cloudFile)
     * @param cloudFiles file names present in the cloud books folder
     *                   (or prefixed names in the root fallback)
     */
    public static Plan plan(List<Record> local, List<Record> remote,
                            List<String> cloudFiles) {
        return plan(local, remote, cloudFiles, null);
    }

    /**
     * Plan with deletion tombstones: a book with an effective
     * tombstone is excluded from the merged library, never uploaded
     * or downloaded, and its cloud book file(s) are listed in
     * cloudFilesToDelete — even if a stale record/file reappears
     * (other device on an old version, Drive delay). Only a
     * restoredAt newer than deletedAt (manual re-import) revives it.
     */
    public static Plan plan(List<Record> local, List<Record> remote,
                            List<String> cloudFiles,
                            List<Tombstone> tombstones) {
        return plan(local, remote, cloudFiles, tombstones, false);
    }

    /**
     * Plan with 漫畫完全不同步 (Kang): when excludeComics is on,
     * comic-shelf books (effective shelf, manual move wins,
     * resolved per same-book group by newest manual move) take
     * no part in sync at all — not in the merged write-back set,
     * never uploaded, never downloaded (cloud records and orphan
     * cloud files alike), and comic deletion tombstones neither
     * suppress books nor delete cloud files. Classification
     * may come from a shelf stub or stats-classified orphan
     * (v2.0) merged into the group; a stub-only group (no local
     * book, no cloud record, no cloud file) is never merged,
     * shown or downloaded, switch on or off. Existing cloud
     * comics are handled only by planCloudComicCleanup (narrow:
     * original-library comics positively identified by hash). The caller keeps
     * local comic records aside and recombines them into the
     * local library; Plan.merged holds only synced books.
     */
    public static Plan plan(List<Record> local, List<Record> remote,
                            List<String> cloudFiles,
                            List<Tombstone> tombstones,
                            boolean excludeComics) {
        return plan(local, remote, cloudFiles, tombstones,
                excludeComics, false);
    }

    /**
     * Plan with 串流模式: when streamingMode is on, a merged
     * book with no local file but a cloud book file goes to
     * Plan.streamingDeferred instead of Plan.downloads — the
     * sync downloads no book files at all, while merged,
     * progress merge, uploads of local-only books, tombstones
     * and noCloudFile behave exactly as without the switch.
     * Uploads deliberately keep the old behaviour (see the
     * streaming section above): only downloads stop, so a
     * streaming device can still contribute new local books
     * and never affects what other devices receive. With
     * excludeComics also on, comic-shelf groups are excluded
     * first and never reach streamingDeferred.
     */
    public static Plan plan(List<Record> local, List<Record> remote,
                            List<String> cloudFiles,
                            List<Tombstone> tombstones,
                            boolean excludeComics,
                            boolean streamingMode) {
        Plan plan = new Plan();
        List<Record> all = new ArrayList<>();
        List<Boolean> isRemote = new ArrayList<>();
        for (Record r : local) { all.add(r); isRemote.add(false); }
        for (Record r : remote) { all.add(r); isRemote.add(true); }
        List<Tombstone> tombs = mergeTombstones(tombstones);
        if (excludeComics) {
            // Comic tombstones do not propagate while the switch
            // is on: they neither suppress a book nor delete its
            // cloud file (old cloud comics stay put). Known
            // records/stubs classify tombstones that carry no
            // classification of their own (EPUB comic deleted on
            // an unaware device), so the cloud-file sweep below
            // cannot delete a stub-proven comic either.
            List<Tombstone> kept = new ArrayList<>();
            for (Tombstone t : tombs)
                if (!isComicShelf(t, all)) kept.add(t);
            tombs = kept;
        }
        // Cloud files belonging to tombstoned books must be deleted
        // even when no record mentions them any more (orphan file
        // left behind, or re-uploaded by an old-version device).
        if (cloudFiles != null) {
            for (String name : cloudFiles) {
                Record probe = new Record();
                probe.cloudFile = name;
                String prefix = hashPrefixOfCloudFile(name);
                if (prefix != null) probe.id = "cloud:" + prefix;
                if ((effectiveTombstone(tombs, probe) != null
                        || BookFormats.isSystemLogFile(name))
                        && !plan.cloudFilesToDelete.contains(name))
                    plan.cloudFilesToDelete.add(name);
            }
        }
        for (List<Record> group : components(all)) {
            Record merged = mergeGroup(group);
            // hasLocalFile must reflect THIS device only: remote copies
            // in the group may carry a stale flag from their device.
            boolean localFile = false, localUnreadable = false;
            Record localWinner = null, remoteWinner = null;
            List<Record> localGroup = new ArrayList<>();
            List<Record> remoteGroup = new ArrayList<>();
            for (Record r : group) {
                if (isRemote.get(all.indexOf(r))) remoteGroup.add(r);
                else localGroup.add(r);
            }
            for (Record r : localGroup) {
                localFile |= r.hasLocalFile;
                localUnreadable |= r.localUnreadable;
            }
            merged.hasLocalFile = localFile;
            merged.localUnreadable = !localFile && localUnreadable;
            // Real (non-stub) remote presence, for the caller's
            // anti-shrink accounting: stubs are not cloud books.
            boolean remoteReal = false;
            for (Record r : remoteGroup) if (!r.stub) remoteReal = true;
            if (merged.stub) {
                // Classification only, nothing behind it on this
                // device or in the cloud listing: never shown,
                // never downloaded, never written back as a book.
                continue;
            }
            if (isSystemLogRecord(merged)) {
                // Already-imported system log: drop it from the
                // merged library and delete its cloud file, so
                // every device cleans up on its next sync and it
                // is never uploaded/downloaded again.
                plan.deletedTitles.add(merged.title);
                if (remoteReal) plan.deletedFromCloud++;
                String inCloudSys = findCloudFile(merged, cloudFiles);
                if (inCloudSys != null
                        && !plan.cloudFilesToDelete.contains(inCloudSys))
                    plan.cloudFilesToDelete.add(inCloudSys);
                if (!merged.cloudFile.isEmpty() && cloudFiles != null
                        && cloudFiles.contains(merged.cloudFile)
                        && !plan.cloudFilesToDelete
                                .contains(merged.cloudFile))
                    plan.cloudFilesToDelete.add(merged.cloudFile);
                continue;
            }
            if (excludeComics && isComicShelf(merged)) {
                plan.excludedComics++;
                plan.excludedTitles.add(merged.title);
                plan.excludedRecords.add(merged);
                if (remoteReal) plan.excludedFromCloud++;
                continue;
            }
            // Deletion tombstone wins over every record in the
            // group, however new its progress is: the book leaves
            // the merged library and its cloud file is deleted.
            if (effectiveTombstone(tombs, merged) != null) {
                plan.deletedTitles.add(merged.title);
                if (remoteReal) plan.deletedFromCloud++;
                String inCloud = findCloudFile(merged, cloudFiles);
                if (inCloud != null
                        && !plan.cloudFilesToDelete.contains(inCloud))
                    plan.cloudFilesToDelete.add(inCloud);
                if (!merged.cloudFile.isEmpty() && cloudFiles != null
                        && cloudFiles.contains(merged.cloudFile)
                        && !plan.cloudFilesToDelete
                                .contains(merged.cloudFile))
                    plan.cloudFilesToDelete.add(merged.cloudFile);
                continue;
            }
            // Progress winners consider real records only: a stub
            // carries no progress and must not look like a cloud
            // copy at 0% in the merge decision log.
            List<Record> localReal = new ArrayList<>();
            List<Record> remoteRealGroup = new ArrayList<>();
            for (Record r : localGroup) if (!r.stub) localReal.add(r);
            for (Record r : remoteGroup)
                if (!r.stub) remoteRealGroup.add(r);
            if (!localReal.isEmpty())
                localWinner = progressWinner(localReal);
            if (!remoteRealGroup.isEmpty())
                remoteWinner = progressWinner(remoteRealGroup);
            List<Record> realGroup = new ArrayList<>(localReal);
            realGroup.addAll(remoteRealGroup);
            Record winner = progressWinner(realGroup);
            boolean winnerIsRemote = remoteWinner != null
                    && winner == remoteWinner;
            if (winnerIsRemote && (localWinner == null
                    || winner.offset != localWinner.offset
                    || winner.pdfPage != localWinner.pdfPage
                    || winner.updatedAt != localWinner.updatedAt)) {
                plan.progressUpdated++;
                plan.progressUpdatedTitles.add(merged.title);
            }
            if (remoteWinner != null && !winnerIsRemote
                    && localWinner != null
                    && remoteWinner.updatedAt > localWinner.updatedAt
                    && (remoteWinner.offset != winner.offset
                    || remoteWinner.pdfPage != winner.pdfPage))
                plan.progressNotApplied.add(merged.title
                        + "（進度衝突：雲端 " + pctText(remoteWinner)
                        + " 時間較新，但比本機 " + pctText(localWinner)
                        + " 倒退太多，未套用，保留較高的進度；"
                        + "若是故意往回讀，請用跳頁跳到該位置再同步）");
            if (winnerIsRemote && localWinner != null
                    && localWinner.updatedAt > remoteWinner.updatedAt
                    && (localWinner.offset != winner.offset
                    || localWinner.pdfPage != winner.pdfPage))
                plan.progressNotApplied.add(merged.title
                        + "（進度衝突：本機 " + pctText(localWinner)
                        + " 時間較新，但比雲端 " + pctText(remoteWinner)
                        + " 倒退太多，未套用，保留較高的進度；"
                        + "若是故意往回讀，請用跳頁跳到該位置再同步）");
            // v1.12 decision log: only where the two sides actually
            // disagree, so the settings diagnostics stay readable.
            if (localWinner != null && remoteWinner != null
                    && (localWinner.offset != remoteWinner.offset
                    || localWinner.pdfPage != remoteWinner.pdfPage
                    || localWinner.updatedAt != remoteWinner.updatedAt)) {
                String verdict;
                if (winnerIsRemote)
                    verdict = "套用雲端";
                else if (remoteWinner.updatedAt > localWinner.updatedAt)
                    verdict = "保留本機（雲端較新但進度倒退太多，衝突未套用）";
                else if (remoteWinner.updatedAt == localWinner.updatedAt)
                    verdict = "保留本機（時間相同）";
                else
                    verdict = "保留本機（本機較新）";
                plan.progressDecisions.add("《" + merged.title + "》雲端 "
                        + pctText(remoteWinner) + "（"
                        + timeText(remoteWinner.updatedAt) + "） vs 本機 "
                        + pctText(localWinner) + "（"
                        + timeText(localWinner.updatedAt) + "）→ "
                        + verdict);
            }

            plan.merged.add(merged);
            String inCloud = findCloudFile(merged, cloudFiles);
            if (inCloud != null) merged.cloudFile = inCloud;
            if (merged.hasLocalFile) {
                if (merged.hash.isEmpty()) {
                    plan.skipped.add(merged);
                } else if (inCloud == null) {
                    if (merged.cloudFile.isEmpty())
                        merged.cloudFile = cloudFileName(
                                merged.title, merged.hash, merged.format);
                    plan.uploads.add(merged);
                }
            } else if (inCloud != null) {
                // 串流模式: cloud file stays in the cloud; the
                // book shows on the shelf and is fetched to
                // cache only when tapped. Not a failure, not
                // noCloudFile — the file is right there.
                if (streamingMode)
                    plan.streamingDeferred.add(merged);
                else
                    plan.downloads.add(merged);
            } else if (merged.localUnreadable) {
                plan.skipped.add(merged);
            } else {
                // Cloud-only record, no book file in the cloud:
                // nothing to download. Record it so the UI can
                // say so instead of reporting plain success.
                plan.noCloudFile.add(merged);
            }
        }
        plan.merged.sort((a, b) -> Long.compare(b.updatedAt, a.updatedAt));
        return plan;
    }
}
