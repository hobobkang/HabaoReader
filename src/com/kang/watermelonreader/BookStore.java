package com.kang.watermelonreader;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Local book list + reading progress, stored as JSON in SharedPreferences. */
public class BookStore {
    public static class Book {
        public String id = "";
        public String uri = "";       // SAF uri, device-local
        public String title = "";
        public String format = "";    // epub/pdf/txt/mobi/fb2/cbz/... (BookFormats)
        public long size = 0;
        public int offset = 0;        // text mode char offset
        public int pdfPage = 0;       // pdf original mode page
        public int pdfTotal = 0;
        public int textLen = 0;
        public boolean pdfReflow = false;
        public int pdfDirection = 0;   // 0 auto, 1 vertical, 2 horizontal (original layout)
        public int pdfDetected = 0;    // 0 unknown, 1 vertical, 2 horizontal
        public long updatedAt = 0;
        // Explicit jump-to-position time (v2.2 vc69); exempts a
        // deliberate jump back from the sync regression guard.
        public long progressJumpAt = 0;
        // v1.6 cross-device identity: id becomes the content SHA-256 once
        // computed; the pre-v1.6 title+size id is kept in legacyId so old
        // local/cloud progress still matches (see SyncCore).
        public String hash = "";
        public String legacyId = "";
        public String cloudFile = ""; // file name in the cloud books folder
        // Manual bookshelf override ("" auto / "book" / "comic")
        // + when it was set; synced via the progress JSON.
        public String shelf = "";
        public long shelfUpdatedAt = 0;
        // Reader marks (v2.2): 已讀完 / 收藏, synced via the
        // progress JSON (SyncCore.Record); marksUpdatedAt is
        // when the user last changed either flag.
        public boolean finished = false;
        public boolean favorite = false;
        public long marksUpdatedAt = 0;
        // Parent folder name where the file was found when
        // scanned/imported ("" if unknown). Episode-only comic
        // titles (第18卷) take their series name from this;
        // synced via the progress JSON so downloaded copies
        // group into the same series (ComicSeries).
        public String sourceFolder = "";
        // Found under a comic/manga/漫畫 folder when scanned or
        // imported: automatic comic-shelf classification even
        // for MOBI/PDF/EPUB (manual shelf still wins). Synced
        // via the progress JSON so other devices shelve it the
        // same; a rescan refreshes it for already-imported
        // books (Kang: MOBI under comic/ sat in 書籍櫃).
        public boolean comicFolder = false;
        // When the book first joined THIS device's library
        // (加入時間 sort). Device-local: deliberately not in
        // SyncCore.Record, so sync never rewrites it; 0 for
        // books added before the field existed (sort falls
        // back to updatedAt, see LibrarySort).
        public long addedAt = 0;

        public double percent() {
            // v1.12: one definition for display, footer and sync
            // merge (ProgressCore), so the same stored position
            // shows the same percentage on every device/mode.
            return ProgressCore.percent(format, pdfReflow, offset,
                    textLen, pdfPage, pdfTotal);
        }

        public JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id); o.put("uri", uri); o.put("title", title);
            o.put("format", format); o.put("size", size);
            o.put("offset", offset); o.put("pdfPage", pdfPage);
            o.put("pdfTotal", pdfTotal); o.put("textLen", textLen);
            o.put("pdfReflow", pdfReflow); o.put("updatedAt", updatedAt);
            o.put("progressJumpAt", progressJumpAt);
            o.put("pdfDirection", pdfDirection); o.put("pdfDetected", pdfDetected);
            o.put("hash", hash); o.put("legacyId", legacyId);
            o.put("cloudFile", cloudFile);
            o.put("shelf", shelf);
            o.put("shelfUpdatedAt", shelfUpdatedAt);
            o.put("finished", finished);
            o.put("favorite", favorite);
            o.put("marksUpdatedAt", marksUpdatedAt);
            o.put("sourceFolder", sourceFolder);
            o.put("comicFolder", comicFolder);
            o.put("addedAt", addedAt);
            o.put("percent", percent());
            return o;
        }

        public static Book fromJson(JSONObject o) {
            Book b = new Book();
            b.id = o.optString("id"); b.uri = o.optString("uri");
            b.title = o.optString("title"); b.format = o.optString("format");
            b.size = o.optLong("size"); b.offset = o.optInt("offset");
            b.pdfPage = o.optInt("pdfPage"); b.pdfTotal = o.optInt("pdfTotal");
            b.textLen = o.optInt("textLen"); b.pdfReflow = o.optBoolean("pdfReflow");
            b.updatedAt = o.optLong("updatedAt");
            b.progressJumpAt = o.optLong("progressJumpAt");
            b.pdfDirection = o.optInt("pdfDirection"); b.pdfDetected = o.optInt("pdfDetected");
            b.hash = o.optString("hash"); b.legacyId = o.optString("legacyId");
            b.cloudFile = o.optString("cloudFile");
            b.shelf = o.optString("shelf");
            b.shelfUpdatedAt = o.optLong("shelfUpdatedAt");
            b.finished = o.optBoolean("finished");
            b.favorite = o.optBoolean("favorite");
            b.marksUpdatedAt = o.optLong("marksUpdatedAt");
            b.sourceFolder = o.optString("sourceFolder");
            b.comicFolder = o.optBoolean("comicFolder");
            b.addedAt = o.optLong("addedAt");
            if (b.hash.isEmpty() && SyncCore.isHashId(b.id)) b.hash = b.id;
            return b;
        }

        public SyncCore.Record toRecord() {
            SyncCore.Record r = new SyncCore.Record();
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
            r.hasLocalFile = uri != null && !uri.isEmpty();
            return r;
        }

        /** Copy sync-relevant fields back from a merged record (uri kept). */
        public void applyRecord(SyncCore.Record r) {
            id = r.id; hash = r.hash; legacyId = r.legacyId;
            title = r.title; format = r.format; size = r.size;
            offset = r.offset; pdfPage = r.pdfPage; pdfTotal = r.pdfTotal;
            textLen = r.textLen; pdfReflow = r.pdfReflow;
            pdfDirection = r.pdfDirection; pdfDetected = r.pdfDetected;
            updatedAt = r.updatedAt; progressJumpAt = r.progressJumpAt;
            cloudFile = r.cloudFile;
            shelf = r.shelf; shelfUpdatedAt = r.shelfUpdatedAt;
            finished = r.finished; favorite = r.favorite;
            marksUpdatedAt = r.marksUpdatedAt;
            sourceFolder = r.sourceFolder;
            comicFolder = r.comicFolder;
        }

        public static Book fromRecord(SyncCore.Record r, String uri) {
            Book b = new Book();
            b.applyRecord(r);
            b.uri = uri == null ? "" : uri;
            return b;
        }
    }

    private final SharedPreferences prefs;
    private final Context appContext;
    /** Set when a stored JSON blob was corrupt and quarantined;
     *  MainActivity surfaces it once so the user knows some
     *  records were rebuilt instead of silently vanishing. */
    public volatile String quarantineNote = "";
    /** Pre-clear snapshot cache (null = not loaded yet). After
     *  「清空書庫並重新掃描」 the cleared records live under the
     *  "clearedSnapshot" key so progress / manual shelf can be
     *  reattached as each book comes back (rescan, sync, manual
     *  re-open); an entry is dropped once reattached, so later
     *  deliberate progress changes are never overridden by it. */
    private List<Book> clearedSnapshotCache = null;

    public BookStore(Context ctx) {
        appContext = ctx.getApplicationContext();
        prefs = ctx.getSharedPreferences("books", Context.MODE_PRIVATE);
    }

    /**
     * Corrupt-data quarantine: a stored JSON blob that no
     * longer parses (interrupted write, damaged state behind
     * Kang's startup crash loop) is backed up verbatim under
     * files/quarantine/ and the key reset to an empty array,
     * so the app rebuilds instead of crash-looping or letting
     * the next save silently overwrite the only copy. Library
     * paths/settings live in other preference files and are
     * untouched; books reappear on the next folder scan.
     */
    private void quarantine(String key, String raw, String what) {
        try {
            File dir = new File(appContext.getFilesDir(),
                    "quarantine");
            if (!dir.exists()) dir.mkdirs();
            String stamp = new SimpleDateFormat(
                    "yyyyMMdd-HHmmss", Locale.TAIWAN)
                    .format(new Date());
            File backup = new File(dir,
                    key + "-" + stamp + ".json");
            try (FileOutputStream os =
                    new FileOutputStream(backup)) {
                os.write(raw.getBytes(StandardCharsets.UTF_8));
            }
            quarantineNote = what + "資料損壞，已備份隔離（"
                    + backup.getName() + "）並重建；"
                    + "書庫路徑與設定保留，重新掃描後書會回來。";
        } catch (Exception ignored) {
            quarantineNote = what + "資料損壞，已重建；"
                    + "書庫路徑與設定保留。";
        }
        prefs.edit().putString(key, "[]").commit();
    }

    /** Parse a stored JSON array; null (after quarantining)
     *  when the blob itself is corrupt. Individual bad
     *  entries are skipped by callers, not fatal. */
    private JSONArray loadArray(String key, String what) {
        String raw;
        try {
            raw = prefs.getString(key, "[]");
        } catch (ClassCastException e) {
            quarantine(key, "(type mismatch)", what);
            return null;
        }
        if (raw == null || raw.isEmpty()) return new JSONArray();
        try {
            return new JSONArray(raw);
        } catch (Exception e) {
            quarantine(key, raw, what);
            return null;
        }
    }

    /** Pre-v1.6 id (title+size). New books get a content-hash id once
     *  hashed; this remains for legacy matching/migration. */
    public static String makeId(String title, long size) {
        return SyncCore.legacyId(title, size);
    }

    /** Copy for persistence with a streaming-cache uri removed.
     *  The in-memory reading copy keeps its cache uri (the
     *  reader is using that file right now); what lands on
     *  disk must say "no local file", or the temp copy would
     *  masquerade as a downloaded book after it is deleted —
     *  shelf showing it as local, sync hashing/uploading from
     *  cache, open failing on a missing file. Non-streaming
     *  books are returned as-is (no copy, no behaviour change). */
    public static Book copyForSave(Book b) {
        if (b == null || !SyncCore.isStreamingCacheUri(b.uri))
            return b;
        Book c = new Book();
        c.applyRecord(b.toRecord());
        c.uri = "";
        c.addedAt = b.addedAt;
        return c;
    }

    public synchronized List<Book> load() {
        List<Book> list = new ArrayList<>();
        JSONArray arr = loadArray("list", "書庫");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                try {
                    Book b = Book.fromJson(arr.getJSONObject(i));
                    // A streaming temp uri persisted by an older
                    // build / crash path is not a local file:
                    // the cache copy is gone or going, the book
                    // is a cloud book again.
                    if (SyncCore.isStreamingCacheUri(b.uri))
                        b.uri = "";
                    list.add(b);
                } catch (Exception ignored) {
                    // One bad record must not lose the library.
                }
            }
        }
        return converge(list);
    }

    /**
     * Display/record convergence (v1.11): the same book can exist as
     * an original-library scan record, a downloaded record and a
     * legacy progress record. Every reader of the library (display,
     * sync, saveProgress) must see ONE record per book carrying the
     * merged progress, or the library can show a stale duplicate
     * while sync merged into another copy. Uri: prefer a usable
     * local file link from any copy.
     */
    static List<Book> converge(List<Book> list) {
        if (list.size() < 2) return list;
        List<SyncCore.Record> records = new ArrayList<>();
        for (Book b : list) records.add(b.toRecord());
        List<SyncCore.Record> merged = SyncCore.dedupe(records);
        if (merged.size() == list.size()) return list;
        List<Book> out = new ArrayList<>();
        for (SyncCore.Record r : merged) {
            String uri = "";
            long addedAt = 0;
            for (Book b : list) {
                if (!SyncCore.sameBook(r, b.toRecord())) continue;
                // Streaming temp copies never win the uri slot:
                // they are deleted on book close.
                if (uri.isEmpty() && !b.uri.isEmpty()
                        && !SyncCore.isStreamingCacheUri(b.uri))
                    uri = b.uri;
                // Earliest known join time across the copies.
                if (b.addedAt > 0 && (addedAt == 0
                        || b.addedAt < addedAt))
                    addedAt = b.addedAt;
            }
            Book mergedBook = Book.fromRecord(r, uri);
            mergedBook.addedAt = addedAt;
            out.add(mergedBook);
        }
        out.sort((a, b) -> Long.compare(b.updatedAt, a.updatedAt));
        return out;
    }

    public synchronized void save(List<Book> list) {
        reattachClearedSnapshot(list);
        try {
            JSONArray arr = new JSONArray();
            for (Book b : list) arr.put(copyForSave(b).toJson());
            prefs.edit().putString("list", arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    // ---------- clear library, keep progress (v1.29) ----------
    // 「清空書庫並重新掃描」: the book list is wiped so a rescan
    // rebuilds it from the files, but progress lives IN these
    // records (and comic-no-sync progress exists nowhere else),
    // so clearing first snapshots them. Bookmarks/highlights,
    // tombstones and reading stats are separate keys and are
    // not touched at all. Original files and the cloud are
    // never touched by clearing.

    private synchronized List<Book> loadClearedSnapshot() {
        if (clearedSnapshotCache != null) return clearedSnapshotCache;
        List<Book> list = new ArrayList<>();
        JSONArray arr = loadArray("clearedSnapshot", "清空前進度快照");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                try {
                    list.add(Book.fromJson(arr.getJSONObject(i)));
                } catch (Exception ignored) {}
            }
        }
        clearedSnapshotCache = converge(list);
        return clearedSnapshotCache;
    }

    private void persistClearedSnapshot() {
        try {
            JSONArray arr = new JSONArray();
            for (Book b : clearedSnapshotCache)
                arr.put(copyForSave(b).toJson());
            prefs.edit().putString("clearedSnapshot",
                    arr.toString()).commit();
        } catch (Exception ignored) {}
    }

    /**
     * Snapshot the current library (merged with any snapshot
     * still waiting for books that have not come back yet, so
     * clearing twice mid-rescan loses nothing), then wipe the
     * book list. Returns how many records were cleared.
     * Synchronous commit: a crash right after must not leave a
     * half-cleared library with no snapshot.
     */
    public synchronized int clearLibraryPreservingProgress() {
        List<Book> current = load();
        List<Book> merged = new ArrayList<>(loadClearedSnapshot());
        merged.addAll(current);
        clearedSnapshotCache = converge(merged);
        persistClearedSnapshot();
        prefs.edit().putString("list", "[]").commit();
        return current.size();
    }

    /** Merge snapshot progress/shelf back into books that have
     *  come back into the list being saved, then drop those
     *  snapshot entries. Books not in the list keep their
     *  snapshot entry until they return. */
    private synchronized void reattachClearedSnapshot(
            List<Book> list) {
        if (list == null || list.isEmpty()) return;
        List<Book> snapshot = loadClearedSnapshot();
        if (snapshot.isEmpty()) return;
        Map<String, Book> byHash = new HashMap<>();
        Map<String, Book> byLegacy = new HashMap<>();
        Map<String, Book> byCloudFile = new HashMap<>();
        for (Book s : snapshot) {
            if (!s.hash.isEmpty()) byHash.put(s.hash, s);
            if (SyncCore.isHashId(s.id)) byHash.put(s.id, s);
            String legacy = s.toRecord().effectiveLegacyId();
            if (!legacy.isEmpty()) byLegacy.put(legacy, s);
            if (!s.cloudFile.isEmpty())
                byCloudFile.put(s.cloudFile, s);
        }
        Set<Book> consumed = new HashSet<>();
        for (Book b : list) {
            Book snap = null;
            if (!b.hash.isEmpty()) snap = byHash.get(b.hash);
            if (snap == null && SyncCore.isHashId(b.id))
                snap = byHash.get(b.id);
            if (snap == null && !b.cloudFile.isEmpty())
                snap = byCloudFile.get(b.cloudFile);
            if (snap == null) {
                String legacy = b.toRecord().effectiveLegacyId();
                Book cand = byLegacy.get(legacy);
                // Legacy title+size evidence only, and never when
                // both sides know different content hashes (same
                // title+size, different edition).
                if (cand != null && SyncCore.sameBook(
                        b.toRecord(), cand.toRecord()))
                    snap = cand;
            }
            if (snap == null || consumed.contains(snap)) continue;
            consumed.add(snap);
            // A snapshot streaming-cache uri is not a local
            // file to restore; the reading copy's own cache
            // uri (b.uri) is kept in memory and stripped by
            // save() before it reaches disk.
            String keepUri = !b.uri.isEmpty() ? b.uri
                    : SyncCore.isStreamingCacheUri(snap.uri)
                    ? "" : snap.uri;
            long addedAt = b.addedAt;
            if (snap.addedAt > 0 && (addedAt == 0
                    || snap.addedAt < addedAt))
                addedAt = snap.addedAt;
            b.applyRecord(SyncCore.restoreClearedSnapshot(
                    b.toRecord(), snap.toRecord()));
            b.uri = keepUri;
            b.addedAt = addedAt;
        }
        if (!consumed.isEmpty()) {
            snapshot.removeAll(consumed);
            persistClearedSnapshot();
        }
    }

    public synchronized Book find(String id) {
        for (Book b : load()) if (b.id.equals(id)) return b;
        return null;
    }

    /** Force all queued apply() writes (book list, tombstones,
     *  annotations, stats) to disk before the activity finishes
     *  immediately on close. Re-putting the current raw values
     *  makes the commit write the whole preferences file
     *  synchronously, so progress cannot be lost if the
     *  process is killed right after closing. */
    public synchronized void commitPending() {
        try {
            SharedPreferences.Editor ed = prefs.edit();
            for (String key : new String[]{
                    "list", "tombstones", "annotations", "stats",
                    "clearedSnapshot"}) {
                try {
                    String raw = prefs.getString(key, null);
                    if (raw != null) ed.putString(key, raw);
                } catch (ClassCastException ignored) {}
            }
            ed.commit();
        } catch (Exception ignored) {}
    }

    // ---------- deletion tombstones ----------
    // Persisted separately from the book list so a deleted book
    // stays deleted across restarts, original-library scans and
    // syncs until the user manually re-imports it (restoredAt).

    public static org.json.JSONObject tombstoneToJson(
            SyncCore.Tombstone t) throws Exception {
        org.json.JSONObject o = new org.json.JSONObject();
        o.put("hash", t.hash); o.put("legacyId", t.legacyId);
        o.put("title", t.title); o.put("format", t.format);
        o.put("size", t.size); o.put("cloudFile", t.cloudFile);
        o.put("shelf", t.shelf);
        o.put("shelfUpdatedAt", t.shelfUpdatedAt);
        o.put("comicFolder", t.comicFolder);
        o.put("deletedAt", t.deletedAt); o.put("restoredAt", t.restoredAt);
        return o;
    }

    public static SyncCore.Tombstone tombstoneFromJson(
            org.json.JSONObject o) {
        SyncCore.Tombstone t = new SyncCore.Tombstone();
        t.hash = o.optString("hash"); t.legacyId = o.optString("legacyId");
        t.title = o.optString("title"); t.format = o.optString("format");
        t.size = o.optLong("size"); t.cloudFile = o.optString("cloudFile");
        t.shelf = o.optString("shelf");
        t.shelfUpdatedAt = o.optLong("shelfUpdatedAt");
        t.comicFolder = o.optBoolean("comicFolder");
        t.deletedAt = o.optLong("deletedAt");
        t.restoredAt = o.optLong("restoredAt");
        return t;
    }

    public synchronized List<SyncCore.Tombstone> loadTombstones() {
        List<SyncCore.Tombstone> list = new ArrayList<>();
        JSONArray arr = loadArray("tombstones", "刪除記錄");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                try {
                    list.add(tombstoneFromJson(
                            arr.getJSONObject(i)));
                } catch (Exception ignored) {}
            }
        }
        return SyncCore.mergeTombstones(list);
    }

    public synchronized void saveTombstones(
            List<SyncCore.Tombstone> list) {
        try {
            JSONArray arr = new JSONArray();
            for (SyncCore.Tombstone t : SyncCore.mergeTombstones(list))
                arr.put(tombstoneToJson(t));
            prefs.edit().putString("tombstones", arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    /** Record a deliberate deletion (merges with any existing
     *  tombstone/restore markers for the same book). */
    public synchronized void addTombstone(SyncCore.Tombstone t) {
        List<SyncCore.Tombstone> list = loadTombstones();
        list.add(t);
        saveTombstones(list);
    }

    /** Batch version for multi-select delete: one load/save. */
    public synchronized void addTombstones(
            List<SyncCore.Tombstone> tombs) {
        if (tombs == null || tombs.isEmpty()) return;
        List<SyncCore.Tombstone> list = loadTombstones();
        list.addAll(tombs);
        saveTombstones(list);
    }

    /** Manual re-import revives a deleted book: stamp restoredAt
     *  so the revival propagates and beats older tombstones held
     *  by other devices. No-op when the book was never deleted. */
    public synchronized void restoreTombstone(SyncCore.Record r,
                                              long now) {
        List<SyncCore.Tombstone> list = loadTombstones();
        boolean changed = false;
        for (SyncCore.Tombstone t : list) {
            if (SyncCore.tombstoneMatches(t, r)
                    && t.restoredAt < now) {
                t.restoredAt = now;
                if (t.hash.isEmpty() && !r.hash.isEmpty())
                    t.hash = r.hash;
                changed = true;
            }
        }
        if (changed) saveTombstones(list);
    }

    public synchronized boolean isTombstoned(SyncCore.Record r) {
        return SyncCore.effectiveTombstone(loadTombstones(), r) != null;
    }

    public synchronized void upsert(Book book) {
        // Anti-resurrection: a tombstoned book must not re-enter
        // the library via a stale reader session, scan or sync.
        // Manual re-import clears the tombstone first
        // (restoreTombstone), so it is unaffected.
        if (isTombstoned(book.toRecord())) return;
        List<Book> list = load();
        // v1.10: converge duplicates of the same book (hash record +
        // legacy record + downloaded record) into this one entry, so
        // the library never lists the same book twice and sync counts
        // stay stable. Identity evidence is SyncCore.sameBook.
        SyncCore.Record mine = book.toRecord();
        List<Book> kept = new ArrayList<>();
        boolean matched = false;
        for (Book b : list) {
            if (b.id.equals(book.id)
                    || SyncCore.sameBook(mine, b.toRecord())) {
                matched = true;
                // Join time is the earliest known; a progress
                // save must never restamp it.
                if (b.addedAt > 0 && (book.addedAt == 0
                        || b.addedAt < book.addedAt))
                    book.addedAt = b.addedAt;
                if (book.uri.isEmpty() && !b.uri.isEmpty())
                    book.uri = b.uri; // keep a usable local file link
                if (book.cloudFile.isEmpty()) book.cloudFile = b.cloudFile;
                if (book.legacyId.isEmpty()) book.legacyId = b.legacyId;
                if (book.hash.isEmpty()) book.hash = b.hash;
                // Manual shelf survives re-import/scan upserts:
                // newest manual move wins.
                if (!b.shelf.isEmpty()
                        && b.shelfUpdatedAt > book.shelfUpdatedAt) {
                    book.shelf = b.shelf;
                    book.shelfUpdatedAt = b.shelfUpdatedAt;
                }
                // Reader marks survive a stale-copy upsert the
                // same way: newest marking wins, a progress
                // save from an older snapshot never un-marks.
                if (b.marksUpdatedAt > book.marksUpdatedAt) {
                    book.finished = b.finished;
                    book.favorite = b.favorite;
                    book.marksUpdatedAt = b.marksUpdatedAt;
                }
                // A re-open/scan copy without folder info must
                // not erase the recorded source folder.
                if (book.sourceFolder.isEmpty())
                    book.sourceFolder = b.sourceFolder;
                // A re-open copy without path info must not
                // lose the comic-folder classification.
                book.comicFolder |= b.comicFolder;
                continue;
            }
            kept.add(b);
        }
        // Truly new to this library: stamp the join time.
        // Existing books keep theirs (or 0 = pre-field, sort
        // falls back to updatedAt).
        if (!matched && book.addedAt == 0)
            book.addedAt = System.currentTimeMillis();
        kept.add(0, book);
        list = kept;
        // Most recently updated first.
        list.sort((a, b) -> Long.compare(b.updatedAt, a.updatedAt));
        save(list);
    }

    // ---------- bookmarks / highlights (v1.21) ----------
    // Stored separately from the book list; merged by UUID with
    // deletion tombstones (Annotations.merge) and synced inside
    // each device's progress JSON ("annotations" array). Older
    // versions ignore the extra field, and because every device
    // writes only its own file, union merge preserves them.

    public static JSONObject annotationToJson(Annotations.Entry e)
            throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", e.id); o.put("kind", e.kind);
        o.put("hash", e.hash); o.put("legacyId", e.legacyId);
        o.put("title", e.title); o.put("format", e.format);
        o.put("size", e.size); o.put("shelf", e.shelf);
        o.put("comicFolder", e.comicFolder);
        o.put("offset", e.offset); o.put("endOffset", e.endOffset);
        o.put("pdfPage", e.pdfPage); o.put("pdfTotal", e.pdfTotal);
        o.put("textLen", e.textLen);
        o.put("quote", e.quote); o.put("color", e.color);
        o.put("style", e.style);
        o.put("createdAt", e.createdAt); o.put("updatedAt", e.updatedAt);
        o.put("deletedAt", e.deletedAt);
        return o;
    }

    public static Annotations.Entry annotationFromJson(JSONObject o) {
        Annotations.Entry e = new Annotations.Entry();
        e.id = o.optString("id"); e.kind = o.optString("kind",
                Annotations.KIND_BOOKMARK);
        e.hash = o.optString("hash"); e.legacyId = o.optString("legacyId");
        e.title = o.optString("title"); e.format = o.optString("format");
        e.size = o.optLong("size"); e.shelf = o.optString("shelf");
        e.comicFolder = o.optBoolean("comicFolder");
        e.offset = o.optInt("offset"); e.endOffset = o.optInt("endOffset");
        e.pdfPage = o.optInt("pdfPage", -1);
        e.pdfTotal = o.optInt("pdfTotal"); e.textLen = o.optInt("textLen");
        e.quote = o.optString("quote");
        e.color = o.optString("color", Annotations.COLOR_YELLOW);
        e.style = o.optString("style");
        e.createdAt = o.optLong("createdAt");
        e.updatedAt = o.optLong("updatedAt");
        e.deletedAt = o.optLong("deletedAt");
        return e;
    }

    public synchronized List<Annotations.Entry> loadAnnotations() {
        List<Annotations.Entry> list = new ArrayList<>();
        JSONArray arr = loadArray("annotations", "書籤／畫線");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                try {
                    list.add(annotationFromJson(
                            arr.getJSONObject(i)));
                } catch (Exception ignored) {}
            }
        }
        return Annotations.merge(list);
    }

    public synchronized void saveAnnotations(
            List<Annotations.Entry> list) {
        try {
            JSONArray arr = new JSONArray();
            for (Annotations.Entry e : Annotations.merge(list))
                arr.put(annotationToJson(e));
            prefs.edit().putString("annotations", arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    // ---------- shelf stubs (v2.0) ----------
    // Classification-only comic records written in the progress
    // JSON's separate "shelfStubs" array while 漫畫完全不同步
    // is on (SyncCore.shelfStubOf): hash + shelf classification,
    // no title/progress. Old versions read only
    // books/deleted/annotations/stats, so they ignore the array
    // entirely and a stub can never show up as a book there;
    // files written by old versions simply have no such array.

    public static JSONObject shelfStubToJson(SyncCore.Record stub)
            throws Exception {
        JSONObject o = new JSONObject();
        o.put("hash", stub.hash);
        o.put("format", stub.format);
        o.put("shelf", stub.shelf);
        o.put("shelfUpdatedAt", stub.shelfUpdatedAt);
        o.put("comicFolder", stub.comicFolder);
        o.put("sourceFolder", stub.sourceFolder);
        return o;
    }

    /** Parse one shelf stub; null when it carries no valid
     *  content hash (a stub keys on the hash alone). */
    public static SyncCore.Record shelfStubFromJson(JSONObject o) {
        String hash = o.optString("hash");
        if (!SyncCore.isHashId(hash)) return null;
        SyncCore.Record stub = new SyncCore.Record();
        stub.stub = true;
        stub.id = hash;
        stub.hash = hash;
        stub.format = o.optString("format");
        stub.shelf = o.optString("shelf");
        stub.shelfUpdatedAt = o.optLong("shelfUpdatedAt");
        stub.comicFolder = o.optBoolean("comicFolder");
        stub.sourceFolder = o.optString("sourceFolder");
        return stub;
    }

    // ---------- reading statistics ----------
    // Daily per-device aggregates (ReadingStats), stored
    // separately and synced inside each device's progress
    // JSON ("stats" array); older versions ignore the field.

    public static JSONObject statToJson(ReadingStats.Entry e)
            throws Exception {
        JSONObject o = new JSONObject();
        o.put("device", e.device); o.put("date", e.date);
        o.put("hash", e.hash); o.put("legacyId", e.legacyId);
        o.put("title", e.title); o.put("format", e.format);
        o.put("shelf", e.shelf); o.put("size", e.size);
        o.put("sourceFolder", e.sourceFolder);
        o.put("comicFolder", e.comicFolder);
        o.put("seconds", e.seconds);
        return o;
    }

    public static ReadingStats.Entry statFromJson(JSONObject o) {
        ReadingStats.Entry e = new ReadingStats.Entry();
        e.device = o.optString("device");
        e.date = o.optString("date");
        e.hash = o.optString("hash");
        e.legacyId = o.optString("legacyId");
        e.title = o.optString("title");
        e.format = o.optString("format");
        e.shelf = o.optString("shelf");
        e.sourceFolder = o.optString("sourceFolder");
        e.comicFolder = o.optBoolean("comicFolder");
        e.size = o.optLong("size");
        e.seconds = o.optLong("seconds");
        return e;
    }

    public synchronized List<ReadingStats.Entry> loadStats() {
        List<ReadingStats.Entry> list = new ArrayList<>();
        JSONArray arr = loadArray("stats", "閱讀統計");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                try {
                    list.add(statFromJson(arr.getJSONObject(i)));
                } catch (Exception ignored) {}
            }
        }
        return ReadingStats.merge(list);
    }

    public synchronized void saveStats(
            List<ReadingStats.Entry> list) {
        try {
            JSONArray arr = new JSONArray();
            for (ReadingStats.Entry e : ReadingStats.merge(list))
                arr.put(statToJson(e));
            prefs.edit().putString("stats", arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    /** Add or update one annotation (merge keeps tombstones). */
    public synchronized void upsertAnnotation(Annotations.Entry e) {
        List<Annotations.Entry> list = loadAnnotations();
        list.add(e);
        saveAnnotations(list);
    }
}
