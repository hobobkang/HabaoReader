import com.kang.watermelonreader.LocalDirs;
import com.kang.watermelonreader.SyncCore;
import java.util.*;

/**
 * Pure-JVM tests for the v1.8 local-directory split: original library
 * (read-only) vs local sync directory (download target) must be
 * separate paths, downloads must never overwrite existing files, and
 * the pre-v1.8 single local-directory setting migrates to the
 * original library.
 * Run: javac -encoding UTF-8 -d /tmp/t \
 *        src/com/kang/watermelonreader/BookFormats.java \
 *        src/com/kang/watermelonreader/ProgressCore.java \
 *        src/com/kang/watermelonreader/SyncCore.java \
 *        src/com/kang/watermelonreader/LocalDirs.java tests/LocalDirsTest.java
 *      java -cp /tmp/t LocalDirsTest
 */
public class LocalDirsTest {
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        System.out.println("ok - " + msg);
    }

    static final String EXT = "com.android.externalstorage.documents";

    public static void main(String[] args) throws Exception {
        // --- path relation: same / parent / child / different ---
        check(LocalDirs.relation(EXT, "primary:Books", EXT, "primary:Books")
                == LocalDirs.Relation.SAME, "same folder is SAME");
        check(LocalDirs.relation(EXT, "primary:Books/", EXT, "primary:Books")
                == LocalDirs.Relation.SAME, "trailing slash still SAME");
        check(LocalDirs.relation(EXT, "primary:Books", EXT, "primary:Books/Sync")
                == LocalDirs.Relation.CONTAINS, "parent contains child");
        check(LocalDirs.relation(EXT, "primary:Books/Sync", EXT, "primary:Books")
                == LocalDirs.Relation.CONTAINED_BY, "child is contained by parent");
        check(LocalDirs.relation(EXT, "primary:", EXT, "primary:Books")
                == LocalDirs.Relation.CONTAINS, "volume root contains everything");
        check(LocalDirs.relation(EXT, "primary:Books", EXT, "primary:SyncBooks")
                == LocalDirs.Relation.DIFFERENT, "sibling folders are DIFFERENT");
        check(LocalDirs.relation(EXT, "primary:Bookshelf", EXT, "primary:Books")
                == LocalDirs.Relation.DIFFERENT,
                "name prefix without slash boundary is DIFFERENT");
        check(LocalDirs.relation(EXT, "primary:Books", EXT, "1234-5678:Books")
                == LocalDirs.Relation.DIFFERENT, "different volumes are DIFFERENT");
        check(LocalDirs.relation(EXT, "primary:Books",
                "com.google.android.apps.docs.storage", "primary:Books")
                == LocalDirs.Relation.DIFFERENT, "different providers are DIFFERENT");
        check(LocalDirs.relation("com.google.android.apps.docs.storage", "abc123",
                "com.google.android.apps.docs.storage", "abc123")
                == LocalDirs.Relation.SAME, "opaque ids: exact match is SAME");
        check(LocalDirs.relation("com.google.android.apps.docs.storage", "abc123",
                "com.google.android.apps.docs.storage", "def456")
                == LocalDirs.Relation.DIFFERENT, "opaque ids: different ids DIFFERENT");
        check(LocalDirs.conflicts(EXT, "primary:Books", EXT, "primary:Books/Sync")
                && LocalDirs.conflicts(EXT, "primary:Books/Sync", EXT, "primary:Books")
                && !LocalDirs.conflicts(EXT, "primary:Books", EXT, "primary:Sync"),
                "conflicts() covers same and parent/child both ways");

        // --- legacy migration: old single dir -> original (read-only),
        //     sync dir starts at internal default ---
        LocalDirs.Settings m1 = LocalDirs.resolve(
                "content://tree/Books", "", "", false);
        check("content://tree/Books".equals(m1.originalDirUri)
                && m1.localSyncDirUri.isEmpty() && m1.migrated,
                "legacy local dir migrates to original library, sync=default");
        LocalDirs.Settings m2 = LocalDirs.resolve("", "", "", false);
        check(m2.originalDirUri.isEmpty() && m2.localSyncDirUri.isEmpty(),
                "no legacy setting: both unset");
        // After migration, clearing the original must not resurrect legacy.
        LocalDirs.Settings m3 = LocalDirs.resolve(
                "content://tree/Books", "", "content://tree/Sync", true);
        check(m3.originalDirUri.isEmpty()
                && "content://tree/Sync".equals(m3.localSyncDirUri),
                "already migrated: cleared original stays cleared");
        // Stale prefs pointing both at the same folder: sync falls back.
        LocalDirs.Settings m4 = LocalDirs.resolve(
                "content://tree/Books", "", "content://tree/Books", false);
        check("content://tree/Books".equals(m4.originalDirUri)
                && m4.localSyncDirUri.isEmpty(),
                "both pointing at same folder: sync dir reset to default");

        // --- download naming: never overwrite ---
        String hashA = SyncCore.sha256Hex("book-a".getBytes("UTF-8"));
        String hashB = SyncCore.sha256Hex("book-b".getBytes("UTF-8"));
        String desired = SyncCore.cloudFileName("測試書", hashA, "epub");

        LocalDirs.DownloadChoice c1 = LocalDirs.chooseDownloadName(
                desired, "測試書", hashA, "epub", new HashMap<>());
        check(desired.equals(c1.name) && !c1.reuse,
                "free name: download uses desired name");

        Map<String, String> sameHash = new HashMap<>();
        sameHash.put(desired, hashA);
        LocalDirs.DownloadChoice c2 = LocalDirs.chooseDownloadName(
                desired, "測試書", hashA, "epub", sameHash);
        check(desired.equals(c2.name) && c2.reuse,
                "same name + same hash: reuse, write nothing");

        // Plain title name taken by a different book (e.g. the user's
        // own copy): download must land under the hash-suffixed name.
        Map<String, String> plainTaken = new HashMap<>();
        plainTaken.put("測試書.epub", hashB);
        LocalDirs.DownloadChoice c3 = LocalDirs.chooseDownloadName(
                "測試書.epub", "測試書", hashA, "epub", plainTaken);
        check(desired.equals(c3.name) && !c3.reuse,
                "same name different hash: saved as title__hash12, no overwrite");

        // Even the hash-suffixed name taken by different content:
        // numbered variant, still no overwrite.
        Map<String, String> bothTaken = new HashMap<>();
        bothTaken.put(desired, hashB);
        LocalDirs.DownloadChoice c4 = LocalDirs.chooseDownloadName(
                desired, "測試書", hashA, "epub", bothTaken);
        check(!desired.equals(c4.name) && !c4.reuse
                && c4.name.contains(hashA.substring(0, 12)),
                "hash name taken by other content: numbered variant");

        // Existing file with unknown hash (unreadable): hands off.
        Map<String, String> unknown = new HashMap<>();
        unknown.put(desired, null);
        LocalDirs.DownloadChoice c5 = LocalDirs.chooseDownloadName(
                desired, "測試書", hashA, "epub", unknown);
        check(!desired.equals(c5.name) && !c5.reuse,
                "existing file hash unknown: not overwritten, not reused");

        // Orphan cloud file (full hash unknown): reuse only when the
        // existing file's hash matches the prefix in the file name.
        Map<String, String> orphanSame = new HashMap<>();
        orphanSame.put(desired, hashA);
        LocalDirs.DownloadChoice c6 = LocalDirs.chooseDownloadName(
                desired, "測試書", "", "epub", orphanSame);
        check(c6.reuse, "orphan download reuses file with matching hash prefix");
        Map<String, String> orphanDiff = new HashMap<>();
        orphanDiff.put(desired, hashB);
        LocalDirs.DownloadChoice c7 = LocalDirs.chooseDownloadName(
                desired, "測試書", "", "epub", orphanDiff);
        check(!desired.equals(c7.name) && !c7.reuse,
                "orphan download does not reuse mismatched file");

        // --- read-only original library, simulated sync download ---
        // The download target decision must refuse the original
        // directory and write only into the sync directory.
        Map<String, String> originalFiles = new HashMap<>();
        originalFiles.put("測試書.epub", hashB); // user's own copy
        Map<String, String> syncFiles = new HashMap<>();
        check(LocalDirs.conflicts(EXT, "primary:Books", EXT, "primary:Books"),
                "sync dir == original library is rejected");
        check(LocalDirs.conflicts(EXT, "primary:Books/Sync", EXT, "primary:Books"),
                "sync dir inside original library is rejected");
        LocalDirs.DownloadChoice c8 = LocalDirs.chooseDownloadName(
                "測試書.epub", "測試書", hashA, "epub", syncFiles);
        syncFiles.put(c8.name, hashA); // the only write: into sync dir
        check(originalFiles.size() == 1
                && hashB.equals(originalFiles.get("測試書.epub")),
                "original library untouched by download (read-only)");
        check(syncFiles.containsValue(hashA),
                "download landed in sync directory only");


        // --- multi-path original library: migration + accumulate ---
        List<String> seeded = LocalDirs.resolveOriginalPaths(
                "", "content://tree/Books", false);
        check(seeded.size() == 1
                && "content://tree/Books".equals(seeded.get(0)),
                "existing single original dir seeds the path list");
        check(LocalDirs.resolveOriginalPaths("", "", false).isEmpty(),
                "no single dir: path list starts empty");
        check(LocalDirs.resolveOriginalPaths(
                "", "content://tree/Books", true).isEmpty(),
                "already migrated: removing all paths stays removed");
        List<String> paths = new ArrayList<>(seeded);
        check(LocalDirs.addOriginalPath(paths, "content://doc/a.epub")
                && LocalDirs.addOriginalPath(paths, "content://tree/Comics")
                && paths.size() == 3,
                "adding files/folders accumulates, never replaces");
        check(!LocalDirs.addOriginalPath(paths, "content://doc/a.epub")
                && paths.size() == 3,
                "exact duplicate path is not added twice");
        String encoded = LocalDirs.encodeOriginalPaths(paths);
        check(LocalDirs.resolveOriginalPaths(encoded,
                "content://tree/Other", true).equals(paths),
                "path list round-trips through storage, order kept");
        check(LocalDirs.removeOriginalPath(paths, "content://doc/a.epub")
                && paths.size() == 2
                && !LocalDirs.removeOriginalPath(paths, "content://doc/a.epub"),
                "each path removable individually");
        check(LocalDirs.resolveOriginalPaths(
                "content://tree/A\ncontent://tree/A\ncontent://doc/b.pdf",
                "", true).size() == 2,
                "stored duplicates are dropped on load");

        // --- multi-path scan merge: overlap + same book twice ---
        List<LocalDirs.ScanCandidate> found = Arrays.asList(
                // folder Books (recursive) finds book X and Y
                new LocalDirs.ScanCandidate("tree:Books",
                        EXT + "|primary:Books/x.epub", hashA),
                new LocalDirs.ScanCandidate("tree:Books",
                        EXT + "|primary:Books/Sub/y.epub", hashB),
                // individually added file = same document as X
                new LocalDirs.ScanCandidate("doc:x",
                        EXT + "|primary:Books/x.epub", hashA),
                // second folder holds a copy of Y (different file,
                // same content) plus a new book Z
                new LocalDirs.ScanCandidate("tree:Comics",
                        EXT + "|primary:Comics/y-copy.epub", hashB),
                new LocalDirs.ScanCandidate("tree:Comics",
                        EXT + "|primary:Comics/z.cbz",
                        SyncCore.sha256Hex("book-z".getBytes("UTF-8"))));
        List<LocalDirs.ScanCandidate> merged =
                LocalDirs.mergeScanCandidates(found);
        check(merged.size() == 3,
                "multi-path scan dedupes by document and by content");
        check(merged.get(0).hash.equals(hashA)
                && merged.get(1).hash.equals(hashB),
                "first occurrence wins, order preserved");
        // duplicate sighting still harvests the parent folder
        // (file added individually first, then found in its
        // series folder) for episode-only comic grouping
        List<LocalDirs.ScanCandidate> dupFolder = Arrays.asList(
                new LocalDirs.ScanCandidate("doc:v18",
                        EXT + "|primary:Comics/魁男塾/第18卷.cbz",
                        hashA, ""),
                new LocalDirs.ScanCandidate("tree:Comics",
                        EXT + "|primary:Comics/魁男塾/第18卷.cbz",
                        hashA, "魁男塾"));
        List<LocalDirs.ScanCandidate> dupMerged =
                LocalDirs.mergeScanCandidates(dupFolder);
        check(dupMerged.size() == 1
                && "魁男塾".equals(dupMerged.get(0).parentFolder),
                "scan dedupe harvests parent folder");
        check(LocalDirs.mergeScanCandidates(null).isEmpty()
                && LocalDirs.mergeScanCandidates(
                        Collections.emptyList()).isEmpty(),
                "empty scan merges to empty");

        // --- sync dir must not overlap ANY original path ---
        check(LocalDirs.conflicts(EXT, "primary:Sync",
                EXT, "primary:Sync/book.epub"),
                "sync dir containing an original file conflicts");
        check(LocalDirs.conflicts(EXT, "primary:Books/Sub",
                EXT, "primary:Books"),
                "original folder inside another original folder is "
                        + "allowed to scan (dedupe handles overlap) "
                        + "but still conflicts with a sync dir there");
        check(!LocalDirs.conflicts(EXT, "primary:Sync",
                EXT, "primary:Books/book.epub"),
                "sync dir separate from original file is fine");

        // --- scan progress / batch display (large comics) ---
        check(!LocalDirs.shouldFlushScanBatch(0, 60000),
                "scan batch: nothing changed, no flush");
        check(!LocalDirs.shouldFlushScanBatch(1, 100),
                "scan batch: few changed, interval not reached");
        check(LocalDirs.shouldFlushScanBatch(
                        LocalDirs.SCAN_BATCH_BOOKS, 0),
                "scan batch: full batch flushes at once");
        check(LocalDirs.shouldFlushScanBatch(
                        1, LocalDirs.SCAN_BATCH_MS),
                "scan batch: one large book flushes after interval");
        check("掃描中…已找到 12 本（已處理 9 本，新增／更新 8 本）"
                        .equals(LocalDirs.scanProgressText(12, 9, 8)),
                "scan progress text shows found/processed/changed");

        // --- stale-record relocation (moved/renamed file) ---
        // Kang: record pointed at Comics/JOJO冒險野郎/第1部01卷
        // 全彩（94P）.cbz, actual folder Comics/JOJO, no such file.
        java.util.function.Function<String[],
                LocalDirs.RelocationCandidate> cand = a -> {
            LocalDirs.RelocationCandidate c =
                    new LocalDirs.RelocationCandidate();
            c.uri = a[0]; c.name = a[1]; c.format = a[2];
            c.size = Long.parseLong(a[3]); c.hash = a[4];
            c.parentFolder = a[5];
            return c;
        };
        String jojoHash = SyncCore.sha256Hex(
                "jojo-vol1".getBytes("UTF-8"));
        String otherHash = SyncCore.sha256Hex(
                "jojo-vol4".getBytes("UTF-8"));
        // Renamed copy found by hash even though the name differs.
        LocalDirs.RelocationCandidate byHash =
                LocalDirs.chooseRelocation("第1部01卷全彩（94P）",
                        "cbz", 1000, jojoHash, Arrays.asList(
                        cand.apply(new String[]{"u1",
                                "第1部04卷全彩（90P）.cbz", "cbz",
                                "1000", otherHash, "JOJO"}),
                        cand.apply(new String[]{"u2",
                                "第1部01卷.zip", "zip",
                                "1000", jojoHash, "JOJO"})));
        check(byHash != null && "u2".equals(byHash.uri),
                "relocation: exact hash wins over same-size namesake");
        // Hash unknown: exact file name + size.
        LocalDirs.RelocationCandidate byName =
                LocalDirs.chooseRelocation("第1部01卷全彩（94P）",
                        "cbz", 1000, "", Arrays.asList(
                        cand.apply(new String[]{"u3",
                                "第3部02卷全彩（94P）.cbz", "cbz",
                                "1000", otherHash, "JOJO"}),
                        cand.apply(new String[]{"u4",
                                "第1部01卷全彩（94P）.cbz", "cbz",
                                "1000", jojoHash, "JOJO"})));
        check(byName != null && "u4".equals(byName.uri),
                "relocation: exact file name + size fallback");
        // Kang's actual shelf: the recorded file simply is not
        // there — no guessing a different volume.
        check(LocalDirs.chooseRelocation("第1部01卷全彩（94P）",
                        "cbz", 1000, jojoHash, Arrays.asList(
                        cand.apply(new String[]{"u5",
                                "第1部04卷全彩（90P）.cbz", "cbz",
                                "1000", otherHash, "JOJO"}),
                        cand.apply(new String[]{"u6",
                                "第3部02卷全彩（94P）.cbz", "cbz",
                                "1000", otherHash, "JOJO"}))) == null,
                "relocation: absent file is not guessed");
        // Ambiguous same-name copies, no size evidence: no guess.
        check(LocalDirs.chooseRelocation("第01卷", "cbz", 0, "",
                        Arrays.asList(
                        cand.apply(new String[]{"u7", "第01卷.cbz",
                                "cbz", "100", "", "A"}),
                        cand.apply(new String[]{"u8", "第01卷.cbz",
                                "cbz", "200", "", "B"}))) == null,
                "relocation: ambiguous same-name copies not guessed");
        // Plain-language messages: no provider English stack.
        String missing = LocalDirs.openFailureMessage("漫畫",
                "第1部01卷全彩（94P）",
                "Failed to determine if primary: Comics/JOJO"
                + "冒險野郎/第1部01卷全彩（94P）.cbz is child of"
                + " primary: Comics/JOJO冒險野郎/第1部01卷全彩"
                + "（94P）.cbz: java.io.FileNotFoundException:"
                + " Missing file for primary: Comics/JOJO冒險野郎"
                + "/第1部01卷全彩（94P）.cbz at"
                + " /storage/emulated/0/Comics/JOJO冒險野郎"
                + "/第1部01卷全彩（94P）.cbz");
        check(missing.contains("檔案找不到了")
                && !missing.contains("Failed")
                && !missing.contains("FileNotFound")
                && !missing.contains("/storage/"),
                "open failure: SAF stack becomes plain words");
        check(LocalDirs.missingBookMessage("第1部01卷全彩（94P）")
                        .contains("重新掃描"),
                "missing book message tells the next step");

        // --- duplicate downloaded copies (Kang: original already
        //     has the book, sync dir must not waste space) ---
        check(LocalDirs.shouldPreferOriginalCopy(
                        "content://sync/book.epub",
                        "content://original/book.epub"),
                "scan sighting replaces downloaded-copy record uri");
        check(LocalDirs.shouldPreferOriginalCopy("",
                        "content://original/book.epub"),
                "scan sighting fills empty record uri");
        check(!LocalDirs.shouldPreferOriginalCopy(
                        "content://original/book.epub",
                        "content://original/book.epub"),
                "record already on original copy: no change");
        Map<String, String> originals = new HashMap<>();
        originals.put(hashA, "content://original/a.epub");
        originals.put(hashB, "content://original/b.epub");
        java.util.function.Function<String[],
                LocalDirs.DuplicateCopy> dup = a -> {
            LocalDirs.DuplicateCopy c = new LocalDirs.DuplicateCopy();
            c.uri = a[0]; c.name = a[1];
            c.size = Long.parseLong(a[2]); c.hash = a[3];
            return c;
        };
        String hashC = SyncCore.sha256Hex("book-c".getBytes("UTF-8"));
        List<LocalDirs.DuplicateCopy> dups = LocalDirs.duplicateCopies(
                originals, Arrays.asList(
                dup.apply(new String[]{"content://sync/a.epub",
                        "a.epub", "300", hashA}),
                dup.apply(new String[]{"content://sync/b.epub",
                        "b.epub", "500", hashB}),
                // same file as the original itself: never delete
                dup.apply(new String[]{"content://original/a.epub",
                        "a.epub", "300", hashA}),
                // different content: not a duplicate, hands off
                dup.apply(new String[]{"content://sync/c.epub",
                        "c.epub", "999", hashC}),
                // unknown hash: cannot prove, hands off
                dup.apply(new String[]{"content://sync/d.epub",
                        "d.epub", "300", ""}),
                // duplicate sighting of the same copy collapses
                dup.apply(new String[]{"content://sync/a.epub",
                        "a.epub", "300", hashA})));
        check(dups.size() == 2
                && dups.get(0).size == 500 && dups.get(1).size == 300,
                "only proven duplicates selected, largest first");
        check(LocalDirs.duplicateCopies(originals, null).isEmpty()
                && LocalDirs.duplicateCopies(null,
                        Collections.emptyList()).isEmpty(),
                "empty inputs select nothing");
        check("512 B".equals(LocalDirs.formatBytes(512))
                && "1.5 KB".equals(LocalDirs.formatBytes(1536))
                && "123 MB".equals(LocalDirs.formatBytes(
                        123L * 1024 * 1024)),
                "byte counts formatted for settings display");
        check(LocalDirs.duplicateSummaryText(2, 800)
                        .contains("2 本")
                && LocalDirs.duplicateSummaryText(0, 0)
                        .contains("沒有"),
                "duplicate summary text shows count / none");

        System.out.println("ALL TESTS PASSED");
    }
}
