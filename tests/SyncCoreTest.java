import com.kang.watermelonreader.SyncCore;
import com.kang.watermelonreader.Annotations;
import com.kang.watermelonreader.ReadingStats;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * Pure-JVM tests for the v1.6 cross-device sync core. Simulates two
 * devices (A and B) sharing one fake cloud directory: transfers are
 * executed by really copying files according to SyncCore.Plan, the same
 * decisions SyncManager executes over SAF.
 * Run: javac -encoding UTF-8 -cp <android.jar> -d /tmp/t src/com/kang/watermelonreader/BookFormats.java src/com/kang/watermelonreader/ProgressCore.java src/com/kang/watermelonreader/Annotations.java src/com/kang/watermelonreader/ComicSeries.java src/com/kang/watermelonreader/BookStore.java src/com/kang/watermelonreader/ReadingStats.java src/com/kang/watermelonreader/SyncCore.java tests/SyncCoreTest.java
 *      java -cp /tmp/t:<android.jar> SyncCoreTest
 */
public class SyncCoreTest {
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        System.out.println("ok - " + msg);
    }

    /** One simulated device: local book files + records. */
    static class Device {
        final Path dir;
        List<SyncCore.Record> records = new ArrayList<>();
        Device(Path dir) { this.dir = dir; }

        Path fileFor(SyncCore.Record r) { return dir.resolve(r.hash + "." + r.format); }

        SyncCore.Record addBook(String title, String format, byte[] content,
                                long updatedAt) throws Exception {
            SyncCore.Record r = new SyncCore.Record();
            r.title = title; r.format = format; r.size = content.length;
            r.hash = SyncCore.sha256Hex(content);
            r.id = r.hash;
            r.legacyId = SyncCore.legacyId(title, content.length);
            r.updatedAt = updatedAt;
            r.hasLocalFile = true;
            Files.write(fileFor(r), content);
            records.add(r);
            return r;
        }

        SyncCore.Record find(String hash) {
            for (SyncCore.Record r : records) if (hash.equals(r.hash)) return r;
            return null;
        }
    }

    static class Cloud {
        final Path booksDir;
        List<SyncCore.Record> records = new ArrayList<>(); // progress JSON
        Cloud(Path root) throws Exception {
            booksDir = root.resolve("books");
            Files.createDirectories(booksDir);
        }
        List<String> listFiles() throws Exception {
            List<String> names = new ArrayList<>();
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(booksDir)) {
                for (Path p : ds) names.add(p.getFileName().toString());
            }
            return names;
        }
    }

    /** Execute one sync round for a device against the fake cloud,
     *  mirroring SyncManager: plan, upload, download+verify, merge. */
    static SyncCore.Plan sync(Device dev, Cloud cloud) throws Exception {
        // Refresh hasLocalFile from disk.
        for (SyncCore.Record r : dev.records)
            r.hasLocalFile = !r.hash.isEmpty() && Files.exists(dev.fileFor(r));
        SyncCore.Plan plan = SyncCore.plan(dev.records, cloud.records,
                cloud.listFiles());
        for (SyncCore.Record up : plan.uploads)
            Files.copy(dev.fileFor(up), cloud.booksDir.resolve(up.cloudFile),
                    StandardCopyOption.REPLACE_EXISTING);
        for (SyncCore.Record down : plan.downloads) {
            Path src = cloud.booksDir.resolve(down.cloudFile);
            byte[] data = Files.readAllBytes(src);
            check(down.hash.equals(SyncCore.sha256Hex(data)),
                    "download hash verifies for " + down.title);
            Files.write(dev.fileFor(down), data);
            down.hasLocalFile = true;
        }
        dev.records = plan.merged;
        // Write merged progress back to the cloud (uri-less records).
        cloud.records = new ArrayList<>();
        for (SyncCore.Record r : plan.merged) {
            SyncCore.Record c = r.copy();
            c.hasLocalFile = false;
            cloud.records.add(c);
        }
        return plan;
    }

    /** One 串流模式 sync round, mirroring SyncManager with the
     *  switch on: uploads execute, downloads must be empty
     *  (cloud books defer), merged progress writes back. */
    static SyncCore.Plan syncStreaming(Device dev, Cloud cloud)
            throws Exception {
        for (SyncCore.Record r : dev.records)
            r.hasLocalFile = !r.hash.isEmpty()
                    && Files.exists(dev.fileFor(r));
        SyncCore.Plan plan = SyncCore.plan(dev.records,
                cloud.records, cloud.listFiles(),
                new ArrayList<>(), false, true);
        check(plan.downloads.isEmpty(),
                "streaming sync plans no downloads");
        for (SyncCore.Record up : plan.uploads)
            Files.copy(dev.fileFor(up),
                    cloud.booksDir.resolve(up.cloudFile),
                    StandardCopyOption.REPLACE_EXISTING);
        dev.records = plan.merged;
        cloud.records = new ArrayList<>();
        for (SyncCore.Record r : plan.merged) {
            SyncCore.Record c = r.copy();
            c.hasLocalFile = false;
            cloud.records.add(c);
        }
        return plan;
    }

    static SyncCore.Record streamRecord(String title, String format,
            String seed, long updatedAt) throws Exception {
        SyncCore.Record r = new SyncCore.Record();
        r.title = title; r.format = format;
        r.size = 1000 + seed.length();
        r.hash = SyncCore.sha256Hex(seed.getBytes("UTF-8"));
        r.id = r.hash;
        r.legacyId = SyncCore.legacyId(title, r.size);
        r.updatedAt = updatedAt;
        r.cloudFile = SyncCore.cloudFileName(title, r.hash, format);
        return r;
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("synccore-test");
        Cloud cloud = new Cloud(tmp.resolve("cloud"));
        Device a = new Device(Files.createDirectories(tmp.resolve("a")));
        Device b = new Device(Files.createDirectories(tmp.resolve("b")));

        // --- A has a book, reads to offset 500, syncs: upload book+progress
        byte[] bookBytes = "哈寶寶測試書內容".repeat(200).getBytes("UTF-8");
        SyncCore.Record bookA = a.addBook("測試書", "pdf", bookBytes, 1000);
        bookA.offset = 500; bookA.textLen = 5000;
        SyncCore.Plan p1 = sync(a, cloud);
        check(p1.uploads.size() == 1, "A first sync uploads the book");
        check(p1.downloads.isEmpty(), "A first sync downloads nothing");
        check(cloud.listFiles().size() == 1
                && cloud.listFiles().get(0).startsWith("測試書__")
                && cloud.listFiles().get(0).endsWith(".pdf"),
                "cloud file name is recognisable title + hash prefix");

        // --- A syncs again: cloud already has it, no re-upload
        SyncCore.Plan p2 = sync(a, cloud);
        check(p2.uploads.isEmpty() && p2.downloads.isEmpty(),
                "A second sync does not re-upload");

        // --- B (empty) syncs: downloads book + progress
        SyncCore.Plan p3 = sync(b, cloud);
        check(p3.downloads.size() == 1, "B sync downloads the book");
        SyncCore.Record bookB = b.find(bookA.hash);
        check(bookB != null && bookB.offset == 500,
                "B receives A's progress (offset 500)");
        check(Files.exists(b.fileFor(bookB)), "B has the book file locally");

        // --- B reads further, syncs; A syncs and catches up, no transfers
        bookB.offset = 1200; bookB.updatedAt = 2000;
        sync(b, cloud);
        SyncCore.Plan p5 = sync(a, cloud);
        check(p5.uploads.isEmpty() && p5.downloads.isEmpty(),
                "progress-only sync transfers no files");
        check(a.find(bookA.hash).offset == 1200,
                "A catches up to B's progress (offset 1200)");
        check(p5.progressUpdated >= 1, "progressUpdated counted");

        // --- Same title, different content: distinct books, no clash
        byte[] otherBytes = "另一本同名書".repeat(150).getBytes("UTF-8");
        SyncCore.Record other = a.addBook("測試書", "pdf", otherBytes, 3000);
        check(!other.hash.equals(bookA.hash), "same title different content, different hash");
        SyncCore.Plan p6 = sync(a, cloud);
        check(p6.uploads.size() == 1, "same-title different book uploads separately");
        check(cloud.listFiles().size() == 2, "cloud holds both same-title books");
        sync(b, cloud);
        check(b.records.size() == 2, "B ends up with both books");

        // --- Legacy migration: pre-v1.6 cloud JSON (legacy id, no hash,
        //     no cloud file) + local book migrated to hash identity.
        Cloud legacyCloud = new Cloud(tmp.resolve("legacy-cloud"));
        SyncCore.Record legacyRemote = new SyncCore.Record();
        legacyRemote.title = "舊書"; legacyRemote.format = "epub";
        legacyRemote.size = 12345;
        legacyRemote.id = SyncCore.legacyId("舊書", 12345);
        legacyRemote.offset = 777; legacyRemote.textLen = 9000;
        legacyRemote.updatedAt = 5000;
        legacyCloud.records.add(legacyRemote);

        Device c = new Device(Files.createDirectories(tmp.resolve("c")));
        byte[] legacyBytes = new byte[12345];
        Arrays.fill(legacyBytes, (byte) 7);
        // Local record starts as a legacy record, then gets hashed.
        SyncCore.Record localLegacy = new SyncCore.Record();
        localLegacy.title = "舊書"; localLegacy.format = "epub";
        localLegacy.size = 12345;
        localLegacy.id = SyncCore.legacyId("舊書", 12345);
        localLegacy.offset = 100; localLegacy.updatedAt = 4000;
        localLegacy.hasLocalFile = true;
        String hash = SyncCore.sha256Hex(legacyBytes);
        check(SyncCore.applyHash(localLegacy, hash), "applyHash migrates identity");
        check(localLegacy.id.equals(hash)
                && localLegacy.legacyId.equals(SyncCore.legacyId("舊書", 12345)),
                "id becomes hash, legacyId preserved");
        Files.write(c.dir.resolve(hash + ".epub"), legacyBytes);
        c.records.add(localLegacy);

        SyncCore.Plan p7 = sync(c, legacyCloud);
        check(c.records.size() == 1, "legacy remote matches migrated local (no duplicate)");
        check(c.records.get(0).offset == 777,
                "legacy cloud progress (newer) is preserved, not lost");
        check(p7.uploads.size() == 1,
                "book file uploads so other devices can download it");
        check(legacyCloud.records.get(0).hash.equals(hash),
                "cloud JSON upgraded to hash identity");

        // --- Legacy cloud-only progress, no file anywhere: kept, no crash
        Cloud orphanCloud = new Cloud(tmp.resolve("orphan-cloud"));
        SyncCore.Record orphan = new SyncCore.Record();
        orphan.title = "只有進度的書"; orphan.format = "pdf"; orphan.size = 999;
        orphan.id = SyncCore.legacyId("只有進度的書", 999);
        orphan.offset = 42; orphan.updatedAt = 6000;
        orphanCloud.records.add(orphan);
        Device d = new Device(Files.createDirectories(tmp.resolve("d")));
        SyncCore.Plan p8 = sync(d, orphanCloud);
        check(p8.downloads.isEmpty() && d.records.size() == 1
                && d.records.get(0).offset == 42,
                "legacy cloud-only progress kept without transfer");

        // --- Unreadable local file: skipped, sync still merges progress
        Device e = new Device(Files.createDirectories(tmp.resolve("e")));
        SyncCore.Record unreadable = new SyncCore.Record();
        unreadable.title = "讀不到的書"; unreadable.format = "pdf";
        unreadable.size = 555;
        unreadable.id = SyncCore.legacyId("讀不到的書", 555);
        unreadable.hasLocalFile = true;
        unreadable.localUnreadable = true;
        unreadable.updatedAt = 7000;
        e.records.add(unreadable);
        Cloud emptyCloud = new Cloud(tmp.resolve("empty-cloud"));
        SyncCore.Plan p9 = sync(e, emptyCloud);
        check(p9.uploads.isEmpty() && p9.skipped.size() == 1,
                "unreadable local book skipped, not uploaded");
        check(emptyCloud.records.size() == 1,
                "its progress still syncs");

        // --- Naming helpers
        check(SyncCore.hashPrefixOfCloudFile("書名__a1b2c3d4e5f6.pdf")
                .equals("a1b2c3d4e5f6"), "hash prefix parsed from cloud name");
        check(SyncCore.hashPrefixOfCloudFile("random.pdf") == null,
                "non-sync file name has no hash prefix");
        check(SyncCore.cloudFileName("a/b:c", hash, "epub")
                .startsWith("a_b_c__"), "cloud name sanitises path characters");

        // --- v1.7: provider folder MIME types (Google Drive bug)
        check(SyncCore.isDirectoryMime("vnd.android.document/directory"),
                "Android directory MIME recognised");
        check(SyncCore.isDirectoryMime("application/vnd.google-apps.folder"),
                "Google Drive folder MIME recognised (v1.6 download bug)");
        check(!SyncCore.isDirectoryMime("application/pdf"),
                "file MIME is not a folder");

        // --- v1.7: orphan cloud file (no JSON entry) still downloads
        String orphanHash = SyncCore.sha256Hex("orphan".getBytes("UTF-8"));
        String orphanName = SyncCore.cloudFileName("孤兒書", orphanHash, "txt");
        List<SyncCore.Record> orphans = SyncCore.orphanRecords(
                Arrays.asList(orphanName), new ArrayList<>());
        check(orphans.size() == 1 && "孤兒書".equals(orphans.get(0).title)
                && "txt".equals(orphans.get(0).format),
                "orphan cloud file synthesises a record");
        SyncCore.Plan pOrphan = SyncCore.plan(new ArrayList<>(), orphans,
                Arrays.asList(orphanName));
        check(pOrphan.downloads.size() == 1,
                "orphan cloud book is planned for download");
        check(SyncCore.orphanRecords(Arrays.asList(orphanName), orphans)
                .isEmpty(), "known cloud file is not an orphan");

        // --- Kang: original library already has the book ->
        //     sync must NOT download a second copy into the
        //     local sync directory (wasted space). Local record
        //     is the scanned original copy (same hash, readable
        //     local file); cloud holds the same book + file.
        SyncCore.Record originalCopy = new SyncCore.Record();
        originalCopy.title = "孤兒書";
        originalCopy.format = "txt";
        originalCopy.size = 1234;
        SyncCore.applyHash(originalCopy, orphanHash);
        originalCopy.hasLocalFile = true;
        SyncCore.Record cloudCopy = originalCopy.copy();
        cloudCopy.hasLocalFile = false;
        cloudCopy.cloudFile = orphanName;
        SyncCore.Plan pOriginal = SyncCore.plan(
                Arrays.asList(originalCopy), Arrays.asList(cloudCopy),
                Arrays.asList(orphanName));
        check(pOriginal.downloads.isEmpty()
                && pOriginal.uploads.isEmpty()
                && pOriginal.merged.size() == 1,
                "book already in original library: no download");
        check(SyncCore.orphanRecords(Arrays.asList(orphanName),
                        Arrays.asList(originalCopy)).isEmpty(),
                "cloud file matching original hash is not an orphan");

        // --- Kang: 《英倫魔法師1-3》 hash-mismatch download
        //     failed every sync forever. Same-title local book
        //     skips the download; a proven-bad cloud file is
        //     marked and skipped until it changes.
        check(SyncCore.sameTitleBook("英倫魔法師1-3", "epub",
                        "英倫魔法師 1-3", "epub"),
                "same-title local book matches despite spacing");
        check(!SyncCore.sameTitleBook("英倫魔法師1-3", "epub",
                        "英倫魔法師4", "epub"),
                "different title does not skip download");
        check(!SyncCore.sameTitleBook("英倫魔法師1-3", "epub",
                        "英倫魔法師1-3", "pdf"),
                "same title different format does not skip");
        String badName = SyncCore.cloudFileName(
                "英倫魔法師1-3", orphanHash, "epub");
        String otherHash = SyncCore.sha256Hex(
                "other-edition".getBytes("UTF-8"));
        check(SyncCore.cloudFileHashMismatch(otherHash, badName),
                "cloud file prefix contradicting record hash is bad");
        check(!SyncCore.cloudFileHashMismatch(orphanHash, badName),
                "matching cloud file prefix is not bad");
        java.util.Set<String> badMarkers = new java.util.HashSet<>();
        badMarkers.add(SyncCore.badCloudFileKey(
                otherHash, badName, 1000, 555));
        check(SyncCore.isBadCloudFile(badMarkers,
                        otherHash, badName, 1000, 555),
                "marked bad cloud file is skipped next sync");
        check(!SyncCore.isBadCloudFile(badMarkers,
                        otherHash, badName, 1000, 777),
                "re-uploaded cloud file (new modified) retries");
        check(!SyncCore.isBadCloudFile(badMarkers,
                        otherHash, badName, 2000, 555),
                "re-uploaded cloud file (new size) retries");

        // --- Kang v1.6 scenario: legacy library (no hash) + legacy
        // cloud JSON (progress only, no book file) must upload the file
        // and keep progress. Caller backfills the hash first, exactly
        // as SyncManager does at sync start.
        SyncCore.Record kangLocal = new SyncCore.Record();
        kangLocal.title = "好人主管的狡猾管理學";
        kangLocal.format = "pdf";
        kangLocal.size = 6600000;
        kangLocal.id = SyncCore.legacyId(kangLocal.title, kangLocal.size);
        kangLocal.offset = 1500;
        kangLocal.updatedAt = 1000;
        kangLocal.hasLocalFile = true;
        String kangHash = SyncCore.sha256Hex(
                "kang-book".getBytes("UTF-8"));
        SyncCore.applyHash(kangLocal, kangHash);
        SyncCore.Record kangRemote = new SyncCore.Record();
        kangRemote.title = kangLocal.title;
        kangRemote.format = "pdf";
        kangRemote.size = kangLocal.size;
        kangRemote.id = SyncCore.legacyId(kangRemote.title, kangRemote.size);
        kangRemote.offset = 900; // older progress in legacy JSON
        kangRemote.updatedAt = 500;
        SyncCore.Plan pKang = SyncCore.plan(
                Arrays.asList(kangLocal), Arrays.asList(kangRemote),
                new ArrayList<>());
        check(pKang.uploads.size() == 1,
                "legacy book + legacy JSON (no cloud file) plans upload");
        check(pKang.merged.size() == 1
                && pKang.merged.get(0).offset == 1500,
                "newer local progress kept during migration upload");
        // JSON record claims a cloudFile but the file is not in the
        // cloud listing: still must upload (decision by actual listing).
        SyncCore.Record claimed = kangLocal.copy();
        claimed.cloudFile = SyncCore.cloudFileName(
                claimed.title, claimed.hash, claimed.format);
        SyncCore.Plan pClaimed = SyncCore.plan(
                Arrays.asList(claimed), Arrays.asList(kangRemote),
                new ArrayList<>());
        check(pClaimed.uploads.size() == 1,
                "JSON record without actual cloud file still uploads");

        // --- Kang v1.9 scenario (v1.10 union merge): A has 14 books,
        // B has 6 (4 overlapping, as legacy records without hash);
        // B opens downloaded books without turning pages (polluted
        // newer zero/low progress); A reads further. Counts must be
        // stable and idempotent, B progress must catch up to A.
        Cloud kangCloud = new Cloud(tmp.resolve("kang-cloud"));
        Device ka = new Device(Files.createDirectories(tmp.resolve("ka")));
        Device kb = new Device(Files.createDirectories(tmp.resolve("kb")));
        List<SyncCore.Record> aBooks = new ArrayList<>();
        for (int i = 0; i < 14; i++) {
            byte[] content = ("kang-book-" + i + "-").repeat(100)
                    .getBytes("UTF-8");
            SyncCore.Record r = ka.addBook("書" + i, "epub", content,
                    1000 + i);
            r.offset = 100 * i;
            r.textLen = 10000;
            aBooks.add(r);
        }
        // The three books Kang compared: A progress 57/38/72%.
        aBooks.get(0).title = "卡住你的不是人生，是選擇";
        aBooks.get(0).offset = 5700; aBooks.get(0).updatedAt = 5000;
        aBooks.get(1).title = "不便利的便利店2";
        aBooks.get(1).offset = 3800; aBooks.get(1).updatedAt = 4900;
        aBooks.get(2).title = "邪惡力量";
        aBooks.get(2).format = "pdf";
        aBooks.get(2).pdfPage = 72; aBooks.get(2).pdfTotal = 100;
        aBooks.get(2).offset = 0; aBooks.get(2).updatedAt = 4800;
        Files.copy(ka.dir.resolve(aBooks.get(2).hash + ".epub"),
                ka.fileFor(aBooks.get(2)));
        sync(ka, kangCloud);
        check(kangCloud.records.size() == 14
                && kangCloud.listFiles().size() == 14,
                "Kang A records=" + kangCloud.records.size() + " files=" + kangCloud.listFiles() + " local=" + ka.records.size());

        // B: 4 overlapping books as legacy (no-hash) records with
        // older progress, plus 2 books only B has.
        for (int i = 0; i < 4; i++) {
            SyncCore.Record src = aBooks.get(i);
            SyncCore.Record legacy = new SyncCore.Record();
            legacy.title = src.title;
            legacy.format = src.format;
            legacy.size = src.size;
            legacy.id = SyncCore.legacyId(src.title, src.size);
            legacy.legacyId = legacy.id;
            legacy.offset = i == 0 ? 3700 : i == 1 ? 100 : 0;
            legacy.textLen = 10000;
            legacy.pdfPage = 0;
            legacy.pdfTotal = src.pdfTotal;
            // B's progress is older than A's latest reading; the PDF
            // was merely opened at 0% later (polluted newer stamp).
            legacy.updatedAt = i == 2 ? 6000 : 4000 + i;
            legacy.hasLocalFile = true;
            // B really has the same file content on disk.
            Files.write(kb.dir.resolve(
                    SyncCore.sha256Hex(Files.readAllBytes(
                            ka.fileFor(src))) + "." + src.format),
                    Files.readAllBytes(ka.fileFor(src)));
            kb.records.add(legacy);
        }
        for (int i = 0; i < 2; i++) {
            byte[] content = ("b-only-" + i + "-").repeat(80)
                    .getBytes("UTF-8");
            kb.addBook("B獨有" + i, "epub", content, 2000 + i);
        }
        // B syncs: hashes backfilled by caller (SyncManager does this
        // at sync start); simulate by applying known hashes.
        for (int i = 0; i < 4; i++)
            SyncCore.applyHash(kb.records.get(i), aBooks.get(i).hash);
        SyncCore.Plan kbPlan = sync(kb, kangCloud);
        check(kbPlan.downloads.size() == 10,
                "Kang B downloads the 10 books it lacks");
        check(kb.records.size() == 16 && kangCloud.records.size() == 16,
                "Kang union: 14 + 2 B-only = 16 records, none dropped");
        check(kb.find(aBooks.get(0).hash).offset == 5700,
                "B progress catches up to A 57% (polluted 37% loses)");
        check(kb.find(aBooks.get(1).hash).offset == 3800,
                "B progress catches up to A 38% (polluted 1% loses)");
        check(kb.find(aBooks.get(2).hash).pdfPage == 72,
                "B PDF progress catches up to A 72% (opened-at-0% loses)");

        // A syncs again: sees B's 2 books, downloads them, counts
        // converge; repeated syncs are idempotent (no 18->15 shrink).
        SyncCore.Plan kaPlan2 = sync(ka, kangCloud);
        check(kaPlan2.downloads.size() == 2,
                "Kang A downloads B's 2 unique books on next sync");
        check(ka.records.size() == 16 && kangCloud.records.size() == 16,
                "Kang A converges to 16 records");
        for (int round = 0; round < 3; round++) {
            SyncCore.Plan pa = sync(ka, kangCloud);
            SyncCore.Plan pb = sync(kb, kangCloud);
            check(ka.records.size() == 16 && kb.records.size() == 16
                    && kangCloud.records.size() == 16
                    && pa.uploads.isEmpty() && pa.downloads.isEmpty()
                    && pb.uploads.isEmpty() && pb.downloads.isEmpty(),
                    "Kang sync round " + round + " idempotent, counts stable");
        }
        check(ka.find(aBooks.get(0).hash).offset == 5700
                && kb.find(aBooks.get(0).hash).offset == 5700,
                "Kang progress identical on both devices after convergence");

        // Duplicate identity variants in one list collapse to one.
        SyncCore.Record dupHash = aBooks.get(0).copy();
        SyncCore.Record dupLegacy = new SyncCore.Record();
        dupLegacy.title = dupHash.title;
        dupLegacy.format = dupHash.format;
        dupLegacy.size = dupHash.size;
        dupLegacy.id = SyncCore.legacyId(dupHash.title, dupHash.size);
        dupLegacy.offset = 100;
        dupLegacy.updatedAt = 100; // older legacy duplicate
        List<SyncCore.Record> deduped = SyncCore.dedupe(
                Arrays.asList(dupHash, dupLegacy));
        check(deduped.size() == 1 && deduped.get(0).offset == 5700,
                "hash+legacy duplicates converge, real progress wins");

        // --- v1.11: duplicate progress JSON copies (one stale with
        // polluted newer zero progress, one with real progress).
        // Feeding ALL records to dedupe (no matchKey prefilter) must
        // keep the real progress.
        SyncCore.Record realProg = new SyncCore.Record();
        realProg.title = "邪惡力量"; realProg.format = "pdf";
        realProg.size = 999; realProg.hash = SyncCore.sha256Hex(
                "evil".getBytes("UTF-8")); realProg.id = realProg.hash;
        realProg.pdfPage = 216; realProg.pdfTotal = 300; // 72%
        realProg.updatedAt = 10000;
        SyncCore.Record polluted = realProg.copy();
        polluted.pdfPage = 1; polluted.updatedAt = 20000; // opened, ~0%
        List<SyncCore.Record> dupJson = SyncCore.dedupe(
                Arrays.asList(polluted, realProg));
        check(dupJson.size() == 1 && dupJson.get(0).pdfPage == 216,
                "v1.11 duplicate JSON: near-zero newer copy does not"
                + " erase 72% progress");

        // --- v1.11: A advances, B applies, titles reported.
        Device a2 = new Device(Files.createDirectories(tmp.resolve("a2")));
        Device b2 = new Device(Files.createDirectories(tmp.resolve("b2")));
        Cloud cloud2 = new Cloud(tmp.resolve("cloud2"));
        byte[] cb = "卡住測試".repeat(100).getBytes("UTF-8");
        SyncCore.Record a2book = a2.addBook("卡住", "epub", cb, 1000);
        a2book.offset = 3700; a2book.textLen = 10000;
        sync(a2, cloud2);
        sync(b2, cloud2);
        check(b2.find(a2book.hash).offset == 3700,
                "v1.11 B initially at A 37%");
        a2book = a2.find(a2book.hash);
        a2book.offset = 7100; a2book.updatedAt = 5000;
        sync(a2, cloud2);
        SyncCore.Plan b2plan = sync(b2, cloud2);
        check(b2.find(a2book.hash).offset == 7100,
                "v1.11 B applies A advanced 71%");
        check(b2plan.progressUpdatedTitles.contains("卡住"),
                "v1.11 diagnostics name the progress-updated book");

        // --- v1.11: display-layer dedupe (scan + download + legacy
        // copies of one book collapse to the merged-progress record).
        SyncCore.Record scanCopy = realProg.copy();
        scanCopy.pdfPage = 0; scanCopy.updatedAt = 30000;
        SyncCore.Record legacyCopy = new SyncCore.Record();
        legacyCopy.title = "邪惡力量"; legacyCopy.format = "pdf";
        legacyCopy.size = 999;
        legacyCopy.id = SyncCore.legacyId("邪惡力量", 999);
        legacyCopy.pdfPage = 10; legacyCopy.pdfTotal = 300;
        legacyCopy.updatedAt = 5000;
        List<SyncCore.Record> display = SyncCore.dedupe(
                Arrays.asList(scanCopy, legacyCopy, realProg));
        check(display.size() == 1 && display.get(0).pdfPage == 216,
                "v1.11 display dedupe: one record, merged 72% progress");

        // --- v1.12: Kang's experiment. Both devices at 71%; A
        // deliberately adjusts DOWN to 36% and syncs; B syncs a
        // minute later and must apply A's newer 36% (not keep its
        // older 71%), with a decision log showing cloud vs local.
        Device a3 = new Device(Files.createDirectories(tmp.resolve("a3")));
        Device b3 = new Device(Files.createDirectories(tmp.resolve("b3")));
        Cloud cloud3 = new Cloud(tmp.resolve("cloud3"));
        byte[] cb3 = "調整測試".repeat(100).getBytes("UTF-8");
        SyncCore.Record a3book = a3.addBook("卡住", "epub", cb3, 1000);
        a3book.offset = 7100; a3book.textLen = 10000;
        a3book.updatedAt = 10000;
        sync(a3, cloud3);
        sync(b3, cloud3);
        check(b3.find(a3book.hash).offset == 7100,
                "v1.12 setup: B at 71% like A");
        a3book = a3.find(a3book.hash);
        a3book.offset = 3600; a3book.updatedAt = 20000; // A adjusts
        a3book.progressJumpAt = 20000; // via explicit jump (vc69)
        sync(a3, cloud3);
        SyncCore.Plan b3plan = sync(b3, cloud3);
        check(b3.find(a3book.hash).offset == 3600,
                "v1.12 B applies A adjusted-down 36%");
        check(b3plan.progressUpdated == 1
                && b3plan.progressDecisions.size() == 1
                && b3plan.progressDecisions.get(0).contains("雲端 36%")
                && b3plan.progressDecisions.get(0).contains("本機 71%")
                && b3plan.progressDecisions.get(0).contains("套用雲端"),
                "v1.12 decision log: cloud 36% vs local 71% -> applied: "
                + b3plan.progressDecisions);
        // Idempotent: syncing again changes nothing.
        SyncCore.Plan b3again = sync(b3, cloud3);
        check(b3.find(a3book.hash).offset == 3600
                && b3again.progressUpdated == 0,
                "v1.12 re-sync stable at 36%");

        // --- v2.2 vc69: stale device regression must not win.
        // Kang 2026-12-18: device C at 33% (older), device D
        // flipped pages at a stale position to 6% (newer). The
        // 6% must not overwrite 33%, and the sync result must
        // name the conflict. Explicit jump back still applies
        // (v1.12 case above); a small regression (<=10 points)
        // still follows newest-wins.
        Device cDev = new Device(Files.createDirectories(tmp.resolve("cDev")));
        Device dDev = new Device(Files.createDirectories(tmp.resolve("dDev")));
        Cloud cloud69 = new Cloud(tmp.resolve("cloud69"));
        byte[] cb69 = "倒退測試".repeat(100).getBytes("UTF-8");
        SyncCore.Record cBook = cDev.addBook("管理", "epub", cb69, 1000);
        cBook.offset = 3300; cBook.textLen = 10000;
        cBook.updatedAt = 10000; // C: 33% at 10:10
        sync(cDev, cloud69);
        sync(dDev, cloud69);
        check(dDev.find(cBook.hash).offset == 3300,
                "vc69 setup: D synced to 33%");
        // D's stale copy: simulate D never saw 33% by rewinding
        // its record, then flipping pages to 6% with a newer
        // timestamp and no jump stamp.
        SyncCore.Record dBook = dDev.find(cBook.hash);
        dBook.offset = 600; dBook.updatedAt = 20000;
        dBook.progressJumpAt = 0;
        SyncCore.Plan dPlan = sync(dDev, cloud69);
        check(dDev.find(cBook.hash).offset == 3300,
                "vc69 D stale 6% not applied, kept cloud 33%: "
                + dDev.find(cBook.hash).offset);
        check(dPlan.progressNotApplied.size() == 1
                && dPlan.progressNotApplied.get(0).contains("進度衝突")
                && dPlan.progressNotApplied.get(0).contains("6%")
                && dPlan.progressNotApplied.get(0).contains("33%"),
                "vc69 conflict named in sync result: "
                + dPlan.progressNotApplied);
        // C syncing after D must also stay at 33% (D's 6% in the
        // cloud file must not drag C down).
        sync(cDev, cloud69);
        check(cDev.find(cBook.hash).offset == 3300,
                "vc69 C stays 33% after D polluted cloud");
        // Small regression (33% -> 25%, 8 points) via ordinary
        // page turns still follows newest-wins.
        SyncCore.Record dBook2 = dDev.find(cBook.hash);
        dBook2.offset = 2500; dBook2.updatedAt = 30000;
        dBook2.progressJumpAt = 0;
        sync(dDev, cloud69);
        check(dDev.find(cBook.hash).offset == 2500,
                "vc69 small regression 25% applies (newest wins)");

        // --- v1.12: PDF original 72% must not look like reflow 38%
        // to the merge (mode-aware progressFraction + field sync).
        SyncCore.Record pdfOrig = new SyncCore.Record();
        pdfOrig.title = "邪惡力量"; pdfOrig.format = "pdf";
        pdfOrig.size = 999; pdfOrig.hash = SyncCore.sha256Hex(
                "evil2".getBytes("UTF-8")); pdfOrig.id = pdfOrig.hash;
        pdfOrig.pdfReflow = false;
        pdfOrig.pdfPage = 215; pdfOrig.pdfTotal = 300; // 72%
        pdfOrig.offset = 3800; pdfOrig.textLen = 10000; // stale 38%
        pdfOrig.updatedAt = 10000;
        List<SyncCore.Record> pdfMerged = SyncCore.dedupe(
                Arrays.asList(pdfOrig));
        check(pdfMerged.get(0).offset == 7200
                && pdfMerged.get(0).pdfPage == 215,
                "v1.12 PDF original/reflow fields consistent at 72%");


        // --- v1.13: per-device progress files + SAF docId parsing.
        check(SyncCore.deviceProgressFileName("ABCDEF12-3456")
                .equals("habao-progress-abcdef12.json"),
                "progress file renamed to habao-progress-<id>.json");
        check(SyncCore.isProgressFileName(
                "habao-progress-abcdef12.json")
                && SyncCore.isProgressFileName(
                "watermelon-reader-progress.json")
                && SyncCore.isProgressFileName(
                "watermelon-progress-abcdef12.json")
                && !SyncCore.isProgressFileName("books.json")
                && !SyncCore.isProgressFileName(
                "habao-progress-xyz.json")
                && !SyncCore.isProgressFileName(
                "watermelon-progress-xyz.json")
                && !SyncCore.isProgressFileName(
                "habao-progress-abcdef123.json"),
                "progress recognition: habao + watermelon + legacy");
        // Migration: a cached document recorded under the old name
        // (or not recorded at all, pre-rename installs) must not be
        // trusted for direct close-sync writes.
        check(SyncCore.progressCacheMatches(
                "habao-progress-abcdef12.json",
                "habao-progress-abcdef12.json")
                && !SyncCore.progressCacheMatches(
                "watermelon-progress-abcdef12.json",
                "habao-progress-abcdef12.json")
                && !SyncCore.progressCacheMatches("",
                "habao-progress-abcdef12.json")
                && !SyncCore.progressCacheMatches(null,
                "habao-progress-abcdef12.json"),
                "old-name progress cache not trusted after rename");
        // Migration read set: a cloud folder holding the legacy
        // single file, another device's old watermelon file and a
        // new habao file — all three are read and union-merged,
        // newest progress wins, nothing is dropped by the rename.
        java.util.List<String> cloudNames = Arrays.asList(
                "books", "watermelon-reader-progress.json",
                "watermelon-progress-11111111.json",
                "habao-progress-22222222.json", "notes.txt");
        int recognized = 0;
        for (String n : cloudNames)
            if (SyncCore.isProgressFileName(n)) recognized++;
        check(recognized == 3,
                "migration: legacy+watermelon+habao all read");
        check("1AbC_dEfGhIjKlMnOpQrStUv"
                .equals(SyncCore.driveDocIdPart(
                "acc=12345;doc=1AbC_dEfGhIjKlMnOpQrStUv")),
                "v1.13 Drive doc= parsed from SAF documentId");
        check(SyncCore.driveDocIdPart("primary:HabaoSync_3") == null,
                "v1.13 non-Drive docId has no doc= part");
        String masked = SyncCore.maskId("1AbC_dEfGhIjKlMnOpQrStUv");
        check(masked.startsWith("1AbC_d") && masked.contains("…")
                && masked.contains("StUv") && !masked.contains("GhIjKl"),
                "v1.13 maskId keeps head/tail only: " + masked);
        check(SyncCore.looksLikeStaleCache(1000, 2000, "fp", "fp")
                && !SyncCore.looksLikeStaleCache(3000, 2000, "fp", "fp")
                && !SyncCore.looksLikeStaleCache(1000, 2000, "fp", "other")
                && !SyncCore.looksLikeStaleCache(1000, 0, "fp", "fp"),
                "v1.13 stale-cache heuristic");
        // Two devices, separate progress files, merged read: B sees
        // A's file plus legacy and applies A's newer progress even
        // though B's own file still holds the old value.
        SyncCore.Record legacyRec = new SyncCore.Record();
        legacyRec.title = "卡住"; legacyRec.format = "epub";
        legacyRec.size = 999; legacyRec.hash = a3book.hash;
        legacyRec.id = a3book.hash; legacyRec.offset = 7100;
        legacyRec.textLen = 10000; legacyRec.updatedAt = 10000;
        SyncCore.Record aFileRec = legacyRec.copy();
        aFileRec.offset = 3600; aFileRec.updatedAt = 20000;
        aFileRec.progressJumpAt = 20000; // explicit jump (vc69)
        SyncCore.Record bLocal = legacyRec.copy();
        SyncCore.Plan merged13 = SyncCore.plan(
                Arrays.asList(bLocal),
                SyncCore.dedupe(Arrays.asList(legacyRec, aFileRec)),
                Arrays.asList());
        check(merged13.merged.size() == 1
                && merged13.merged.get(0).offset == 3600
                && merged13.progressUpdated == 1,
                "v1.13 merge across legacy + per-device files");


        // ---- deletion tombstones ----
        byte[] delContent = "deleted book".getBytes("UTF-8");
        SyncCore.Record delBook = new SyncCore.Record();
        delBook.title = "要刪的書"; delBook.format = "epub";
        delBook.size = delContent.length;
        delBook.hash = SyncCore.sha256Hex(delContent);
        delBook.id = delBook.hash;
        delBook.legacyId = SyncCore.legacyId(delBook.title, delBook.size);
        delBook.offset = 5000; delBook.textLen = 10000;
        delBook.updatedAt = 30000; delBook.hasLocalFile = true;
        delBook.cloudFile = SyncCore.cloudFileName(
                delBook.title, delBook.hash, "epub");
        SyncCore.Tombstone tomb = SyncCore.Tombstone.fromRecord(
                delBook, 40000);
        // A deletes; cloud still has record+file, B still has local
        // copy with NEWER progress (unaware, kept reading): the
        // tombstone still wins, no upload/download, file deleted.
        SyncCore.Record bCopy = delBook.copy();
        bCopy.offset = 9000; bCopy.updatedAt = 50000;
        SyncCore.Plan delPlan = SyncCore.plan(
                Arrays.asList(bCopy), Arrays.asList(delBook.copy()),
                Arrays.asList(delBook.cloudFile), Arrays.asList(tomb));
        check(delPlan.merged.isEmpty()
                && delPlan.uploads.isEmpty()
                && delPlan.downloads.isEmpty()
                && delPlan.deletedTitles.size() == 1
                && delPlan.deletedFromCloud == 1
                && delPlan.cloudFilesToDelete.contains(delBook.cloudFile),
                "tombstone suppresses newer unaware progress + deletes cloud file");
        // Orphan cloud file re-uploaded by old-version device, no
        // record anywhere: still scheduled for deletion, not revived.
        SyncCore.Record delOrphan = SyncCore.orphanRecords(
                Arrays.asList(delBook.cloudFile), Arrays.asList()).get(0);
        SyncCore.Plan orphanPlan = SyncCore.plan(
                Arrays.asList(), Arrays.asList(delOrphan),
                Arrays.asList(delBook.cloudFile), Arrays.asList(tomb));
        check(orphanPlan.merged.isEmpty()
                && orphanPlan.downloads.isEmpty()
                && orphanPlan.cloudFilesToDelete
                        .contains(delBook.cloudFile),
                "tombstone deletes re-uploaded orphan cloud file");
        // Manual re-import (restoredAt newer) revives and beats an
        // older tombstone merged from another device.
        SyncCore.Tombstone restored = SyncCore.Tombstone.fromRecord(
                delBook, 40000);
        restored.restoredAt = 60000;
        java.util.List<SyncCore.Tombstone> mergedTombs =
                SyncCore.mergeTombstones(Arrays.asList(tomb, restored));
        check(mergedTombs.size() == 1 && !mergedTombs.get(0).isDeleted(),
                "restoredAt newer than deletedAt revives");
        SyncCore.Plan revivePlan = SyncCore.plan(
                Arrays.asList(delBook.copy()), Arrays.asList(),
                Arrays.asList(), mergedTombs);
        check(revivePlan.merged.size() == 1
                && revivePlan.uploads.size() == 1
                && revivePlan.deletedTitles.isEmpty(),
                "revived book syncs normally again");
        // Delete again after restore: newest deletedAt wins.
        SyncCore.Tombstone tomb2 = SyncCore.Tombstone.fromRecord(
                delBook, 70000);
        java.util.List<SyncCore.Tombstone> merged2 =
                SyncCore.mergeTombstones(
                        Arrays.asList(restored, tomb2));
        check(merged2.size() == 1 && merged2.get(0).isDeleted()
                && merged2.get(0).deletedAt == 70000
                && merged2.get(0).restoredAt == 60000,
                "re-delete after restore wins by time");
        // Tombstone for one book does not affect another.
        SyncCore.Record otherBook = delBook.copy();
        otherBook.title = "別的書";
        otherBook.hash = SyncCore.sha256Hex("other".getBytes("UTF-8"));
        otherBook.id = otherBook.hash;
        otherBook.legacyId = SyncCore.legacyId(otherBook.title, otherBook.size);
        otherBook.cloudFile = SyncCore.cloudFileName(
                otherBook.title, otherBook.hash, "epub");
        SyncCore.Plan otherPlan = SyncCore.plan(
                Arrays.asList(otherBook), Arrays.asList(),
                Arrays.asList(otherBook.cloudFile), Arrays.asList(tomb));
        check(otherPlan.merged.size() == 1
                && otherPlan.cloudFilesToDelete.isEmpty(),
                "tombstone does not delete other books");

        // ---- manual bookshelf sync: newest shelfUpdatedAt wins,
        // independent of reading-progress winner; old records
        // without shelf fields never clear a manual move.
        SyncCore.Record shelfLocal = delBook.copy();
        shelfLocal.shelf = "comic"; shelfLocal.shelfUpdatedAt = 80000;
        shelfLocal.offset = 10; shelfLocal.textLen = 100;
        shelfLocal.updatedAt = 80000;
        SyncCore.Record shelfRemote = delBook.copy();
        shelfRemote.shelf = "book"; shelfRemote.shelfUpdatedAt = 90000;
        shelfRemote.offset = 5; shelfRemote.textLen = 100;
        shelfRemote.updatedAt = 70000;
        SyncCore.Plan shelfPlan = SyncCore.plan(
                Arrays.asList(shelfLocal), Arrays.asList(shelfRemote),
                Arrays.asList(shelfLocal.cloudFile));
        check(shelfPlan.merged.size() == 1
                && "book".equals(shelfPlan.merged.get(0).shelf)
                && shelfPlan.merged.get(0).shelfUpdatedAt == 90000,
                "newest manual shelf wins over progress winner");
        SyncCore.Record shelfOld = delBook.copy();
        shelfOld.shelf = ""; shelfOld.shelfUpdatedAt = 0;
        shelfOld.updatedAt = 95000;
        SyncCore.Plan shelfPlan2 = SyncCore.plan(
                Arrays.asList(shelfLocal), Arrays.asList(shelfOld),
                Arrays.asList(shelfLocal.cloudFile));
        check("comic".equals(shelfPlan2.merged.get(0).shelf),
                "old-version record does not clear manual shelf");

        // ---- source folder sync: episode-only comic titles
        // (第18卷) group under the parent folder name, so it
        // must reach downloaded copies; old records without it
        // never clear it.
        SyncCore.Record folderLocal = delBook.copy();
        folderLocal.sourceFolder = "";
        folderLocal.updatedAt = 80000;
        SyncCore.Record folderRemote = delBook.copy();
        folderRemote.sourceFolder = "魁男塾";
        folderRemote.updatedAt = 70000;
        SyncCore.Plan folderPlan = SyncCore.plan(
                Arrays.asList(folderLocal), Arrays.asList(folderRemote),
                Arrays.asList(folderLocal.cloudFile));
        check("魁男塾".equals(folderPlan.merged.get(0).sourceFolder),
                "source folder propagates to downloaded copy");
        SyncCore.Record folderOld = delBook.copy();
        folderOld.sourceFolder = "";
        folderOld.updatedAt = 95000;
        SyncCore.Plan folderPlan2 = SyncCore.plan(
                Arrays.asList(folderRemote), Arrays.asList(folderOld),
                Arrays.asList(folderRemote.cloudFile));
        check("魁男塾".equals(folderPlan2.merged.get(0).sourceFolder),
                "old-version record does not clear source folder");


        // ---- 漫畫完全不同步: switch off = comics sync normally;
        // on = comic-shelf books excluded from merged write-back,
        // uploads, downloads and tombstone propagation, while
        // book-shelf books keep syncing. Effective shelf (manual
        // move) decides, not just the file format.
        SyncCore.Record comicLocal = new SyncCore.Record();
        comicLocal.title = "魁男塾 第18卷"; comicLocal.format = "cbz";
        comicLocal.size = 50000000;
        comicLocal.hash = SyncCore.sha256Hex("comic18".getBytes("UTF-8"));
        comicLocal.id = comicLocal.hash;
        comicLocal.legacyId = SyncCore.legacyId(
                comicLocal.title, comicLocal.size);
        comicLocal.pdfPage = 40; comicLocal.pdfTotal = 200;
        comicLocal.updatedAt = 100000; comicLocal.hasLocalFile = true;
        SyncCore.Record comicRemote = new SyncCore.Record();
        comicRemote.title = "魁男塾 第19卷"; comicRemote.format = "cbz";
        comicRemote.size = 51000000;
        comicRemote.hash = SyncCore.sha256Hex("comic19".getBytes("UTF-8"));
        comicRemote.id = comicRemote.hash;
        comicRemote.legacyId = SyncCore.legacyId(
                comicRemote.title, comicRemote.size);
        comicRemote.updatedAt = 100000;
        comicRemote.cloudFile = SyncCore.cloudFileName(
                comicRemote.title, comicRemote.hash, "cbz");
        SyncCore.Record bookLocal = comicLocal.copy();
        bookLocal.title = "一般書"; bookLocal.format = "epub";
        bookLocal.size = 1000;
        bookLocal.hash = SyncCore.sha256Hex("book1".getBytes("UTF-8"));
        bookLocal.id = bookLocal.hash;
        bookLocal.legacyId = SyncCore.legacyId(
                bookLocal.title, bookLocal.size);
        bookLocal.offset = 10; bookLocal.textLen = 100;
        bookLocal.pdfPage = 0; bookLocal.pdfTotal = 0;
        bookLocal.cloudFile = "";
        // Off: comic uploads, cloud comic downloads, book uploads.
        SyncCore.Plan comicOff = SyncCore.plan(
                Arrays.asList(comicLocal.copy(), bookLocal.copy()),
                Arrays.asList(comicRemote.copy()),
                Arrays.asList(comicRemote.cloudFile),
                Arrays.asList(), false);
        check(comicOff.merged.size() == 3
                && comicOff.uploads.size() == 2
                && comicOff.downloads.size() == 1
                && comicOff.excludedComics == 0,
                "comicNoSync off: comics upload/download as before");
        // On: only the book-shelf book is in the plan at all.
        SyncCore.Plan comicOn = SyncCore.plan(
                Arrays.asList(comicLocal.copy(), bookLocal.copy()),
                Arrays.asList(comicRemote.copy()),
                Arrays.asList(comicRemote.cloudFile),
                Arrays.asList(), true);
        check(comicOn.merged.size() == 1
                && "一般書".equals(comicOn.merged.get(0).title)
                && comicOn.uploads.size() == 1
                && comicOn.downloads.isEmpty()
                && comicOn.excludedComics == 2
                && comicOn.excludedFromCloud == 1
                && comicOn.cloudFilesToDelete.isEmpty(),
                "comicNoSync on: comics excluded, book still syncs, "
                + "cloud comic file untouched");
        // Orphan cloud comic file (no JSON record) not downloaded.
        SyncCore.Record orphanComic = SyncCore.orphanRecords(
                Arrays.asList(comicRemote.cloudFile),
                Arrays.asList()).get(0);
        SyncCore.Plan orphanComicPlan = SyncCore.plan(
                Arrays.asList(), Arrays.asList(orphanComic),
                Arrays.asList(comicRemote.cloudFile),
                Arrays.asList(), true);
        check(orphanComicPlan.merged.isEmpty()
                && orphanComicPlan.downloads.isEmpty(),
                "comicNoSync on: orphan cloud comic not downloaded");
        // Comic tombstone: propagates when off, ignored when on
        // (book not suppressed by plan, cloud file not deleted).
        SyncCore.Record comicInCloud = comicLocal.copy();
        comicInCloud.cloudFile = SyncCore.cloudFileName(
                comicInCloud.title, comicInCloud.hash, "cbz");
        SyncCore.Tombstone comicTomb = SyncCore.Tombstone.fromRecord(
                comicInCloud, 110000);
        check(SyncCore.isComicShelf(comicTomb),
                "tombstone carries comic shelf");
        SyncCore.Plan tombOff = SyncCore.plan(
                Arrays.asList(comicInCloud.copy()),
                Arrays.asList(comicInCloud.copy()),
                Arrays.asList(comicInCloud.cloudFile),
                Arrays.asList(comicTomb), false);
        check(tombOff.merged.isEmpty()
                && tombOff.cloudFilesToDelete
                        .contains(comicInCloud.cloudFile),
                "comicNoSync off: comic tombstone deletes cloud file");
        SyncCore.Plan tombOn = SyncCore.plan(
                Arrays.asList(comicInCloud.copy()),
                Arrays.asList(comicInCloud.copy()),
                Arrays.asList(comicInCloud.cloudFile),
                Arrays.asList(comicTomb), true);
        check(tombOn.deletedTitles.isEmpty()
                && tombOn.cloudFilesToDelete.isEmpty()
                && tombOn.excludedComics == 1,
                "comicNoSync on: comic tombstone does not propagate, "
                + "cloud comic kept");
        // Manual shelf decides: PDF moved to comic shelf is
        // excluded; CBZ moved to book shelf still syncs.
        SyncCore.Record pdfComic = bookLocal.copy();
        pdfComic.title = "PDF漫畫"; pdfComic.format = "pdf";
        pdfComic.shelf = "comic"; pdfComic.shelfUpdatedAt = 100000;
        pdfComic.hash = SyncCore.sha256Hex("pdfcomic".getBytes("UTF-8"));
        pdfComic.id = pdfComic.hash;
        pdfComic.legacyId = SyncCore.legacyId(
                pdfComic.title, pdfComic.size);
        SyncCore.Record cbzBook = comicLocal.copy();
        cbzBook.shelf = "book"; cbzBook.shelfUpdatedAt = 100000;
        SyncCore.Plan manualShelfPlan = SyncCore.plan(
                Arrays.asList(pdfComic, cbzBook), Arrays.asList(),
                Arrays.asList(), Arrays.asList(), true);
        check(manualShelfPlan.merged.size() == 1
                && "cbz".equals(manualShelfPlan.merged.get(0).format)
                && manualShelfPlan.uploads.size() == 1,
                "comicNoSync follows manual shelf, not format");
        // Kang regression: a MOBI whose title contains 漫畫 but
        // sits in the book shelf must NOT be treated as a comic
        // by sync download (shelf = manual move, else format;
        // MOBI defaults to book). With comicNoSync on and the
        // cloud file present, the download is planned.
        SyncCore.Record mobiRemote = new SyncCore.Record();
        mobiRemote.title = "伊藤潤二恐怖漫畫精選 - 第16卷";
        mobiRemote.format = "mobi"; mobiRemote.size = 90000000;
        mobiRemote.hash = SyncCore.sha256Hex(
                "mobi16".getBytes("UTF-8"));
        mobiRemote.id = mobiRemote.hash;
        mobiRemote.legacyId = SyncCore.legacyId(
                mobiRemote.title, mobiRemote.size);
        mobiRemote.updatedAt = 100000;
        mobiRemote.cloudFile = SyncCore.cloudFileName(
                mobiRemote.title, mobiRemote.hash, "mobi");
        check(!SyncCore.isComicShelf(mobiRemote),
                "MOBI with 漫畫 in title is book shelf, not comic");
        SyncCore.Plan mobiPlan = SyncCore.plan(
                Arrays.asList(), Arrays.asList(mobiRemote.copy()),
                Arrays.asList(mobiRemote.cloudFile),
                Arrays.asList(), true);
        check(mobiPlan.downloads.size() == 1
                && mobiPlan.excludedComics == 0
                && mobiPlan.noCloudFile.isEmpty(),
                "book-shelf MOBI downloads under comicNoSync");
        // Same MOBI found under comic/: comic shelf, so
        // comicNoSync excludes it; manual move to book wins.
        SyncCore.Record mobiComicFolder = mobiRemote.copy();
        mobiComicFolder.comicFolder = true;
        check(SyncCore.isComicShelf(mobiComicFolder),
                "comic-folder MOBI is comic shelf");
        SyncCore.Plan mobiFolderPlan = SyncCore.plan(
                Arrays.asList(mobiComicFolder.copy()),
                Arrays.asList(), Arrays.asList(),
                Arrays.asList(), true);
        check(mobiFolderPlan.uploads.isEmpty()
                && mobiFolderPlan.excludedComics == 1,
                "comic-folder MOBI excluded under comicNoSync");
        mobiComicFolder.shelf = "book";
        mobiComicFolder.shelfUpdatedAt = 200000;
        check(!SyncCore.isComicShelf(mobiComicFolder),
                "manual book beats comic folder in sync");
        // comicNoSync default: fresh install on, existing
        // install off, stored choice never overwritten.
        check(SyncCore.resolveComicNoSync(null, false),
                "comicNoSync fresh install default on");
        check(!SyncCore.resolveComicNoSync(null, true),
                "comicNoSync existing install keeps off");
        check(!SyncCore.resolveComicNoSync(false, false)
                && SyncCore.resolveComicNoSync(true, true),
                "comicNoSync stored choice preserved");
        // Same record but the cloud book file is missing: no
        // download can happen, and the plan must say so
        // (noCloudFile) instead of silently succeeding.
        SyncCore.Plan mobiNoFile = SyncCore.plan(
                Arrays.asList(), Arrays.asList(mobiRemote.copy()),
                Arrays.asList(), Arrays.asList(), true);
        check(mobiNoFile.downloads.isEmpty()
                && mobiNoFile.noCloudFile.size() == 1
                && mobiNoFile.merged.size() == 1,
                "cloud record without book file recorded, not silent");
        // Excluded comics carry titles for the tap prompt.
        check(comicOn.excludedTitles.size() == 2,
                "excluded comic titles recorded for prompt");
        // Shelf conflict: newest manual move decides eligibility
        // for the whole same-book group.
        SyncCore.Record conflictLocal = comicLocal.copy();
        conflictLocal.shelf = "comic";
        conflictLocal.shelfUpdatedAt = 90000;
        SyncCore.Record conflictRemote = comicLocal.copy();
        conflictRemote.shelf = "book";
        conflictRemote.shelfUpdatedAt = 120000;
        conflictRemote.hasLocalFile = false;
        SyncCore.Plan conflictPlan = SyncCore.plan(
                Arrays.asList(conflictLocal),
                Arrays.asList(conflictRemote),
                Arrays.asList(), Arrays.asList(), true);
        check(conflictPlan.merged.size() == 1
                && conflictPlan.excludedComics == 0,
                "newest manual move to book shelf re-enables sync");
        // Annotation shelf: comic bookmark excluded, book kept;
        // legacy entry without shelf matches known comic book.
        Annotations.Entry comicMark = new Annotations.Entry();
        comicMark.id = "m1"; comicMark.format = "cbz";
        comicMark.shelf = "comic";
        Annotations.Entry bookMark = new Annotations.Entry();
        bookMark.id = "m2"; bookMark.format = "epub";
        Annotations.Entry legacyMark = new Annotations.Entry();
        legacyMark.id = "m3"; legacyMark.format = "pdf";
        legacyMark.hash = pdfComic.hash; legacyMark.title = pdfComic.title;
        legacyMark.size = pdfComic.size;
        check(SyncCore.isComicAnnotation(comicMark, Arrays.asList())
                && !SyncCore.isComicAnnotation(bookMark, Arrays.asList())
                && SyncCore.isComicAnnotation(legacyMark,
                        Arrays.asList(pdfComic)),
                "comic annotation detection (shelf + legacy match)");

        // Regression (Kang): with 漫畫完全不同步 on, a comic
        // path newly added to the local original library did
        // not show in the shelf. No-sync must gate only the
        // cloud: local scan import/display stays. A deleted
        // comic found via an explicitly added path (file or
        // folder) revives; ordinary background scans still
        // keep it deleted.
        SyncCore.Tombstone deletedComic =
                SyncCore.Tombstone.fromRecord(comicLocal, 200000);
        SyncCore.Record scanProbe = new SyncCore.Record();
        scanProbe.hash = comicLocal.hash;
        scanProbe.id = comicLocal.hash;
        scanProbe.title = comicLocal.title;
        scanProbe.size = comicLocal.size;
        check(SyncCore.scanTombstoneAction(
                Arrays.asList(deletedComic), scanProbe, false)
                == SyncCore.SCAN_SUPPRESS,
                "ordinary scan keeps deleted comic deleted");
        check(SyncCore.scanTombstoneAction(
                Arrays.asList(deletedComic), scanProbe, true)
                == SyncCore.SCAN_REVIVE,
                "explicitly added path revives deleted comic "
                + "for local display (no-sync gates cloud only)");
        check(SyncCore.scanTombstoneAction(
                Arrays.asList(), scanProbe, false)
                == SyncCore.SCAN_IMPORT,
                "new local comic imports regardless of no-sync");
        // And in the sync plan the revived local comic is
        // excluded from cloud write-back but that exclusion
        // is not a deletion: no tombstone, no cloud delete.
        SyncCore.Plan revivedPlan = SyncCore.plan(
                Arrays.asList(comicLocal.copy()),
                Arrays.asList(), Arrays.asList(),
                Arrays.asList(), true);
        check(revivedPlan.merged.isEmpty()
                && revivedPlan.deletedTitles.isEmpty()
                && revivedPlan.cloudFilesToDelete.isEmpty()
                && revivedPlan.excludedComics == 1,
                "revived local comic excluded from cloud only, "
                + "not deleted locally");

        // --- Incremental close-sync fingerprint/decision:
        // unchanged progress/bookmarks skip the cloud entirely;
        // any progress or bookmark change writes; order and
        // device-local fields do not count as changes.
        SyncCore.Record closeBook = new SyncCore.Record();
        closeBook.title = "關閉同步書"; closeBook.format = "epub";
        closeBook.size = 12345; closeBook.offset = 500;
        closeBook.textLen = 5000; closeBook.updatedAt = 100000;
        closeBook.hash = SyncCore.sha256Hex(
                "close".getBytes("UTF-8"));
        closeBook.id = closeBook.hash;
        closeBook.hasLocalFile = true;
        Annotations.Entry closeMark = new Annotations.Entry();
        closeMark.id = "close-mark"; closeMark.kind = "bookmark";
        closeMark.hash = closeBook.hash; closeMark.offset = 500;
        closeMark.createdAt = 100000; closeMark.updatedAt = 100000;
        String fp1 = SyncCore.progressStateFingerprint(
                Arrays.asList(closeBook), Arrays.asList(),
                Arrays.asList(closeMark));
        SyncCore.Record sameBook = closeBook.copy();
        sameBook.hasLocalFile = false; // device-local, ignored
        sameBook.localUnreadable = true;
        String fpSame = SyncCore.progressStateFingerprint(
                Arrays.asList(sameBook), Arrays.asList(),
                Arrays.asList(closeMark.copy()));
        check(fp1.equals(fpSame),
                "close-sync fingerprint ignores device-local fields");
        check(SyncCore.closeSyncDecision(fp1, fp1, false)
                == SyncCore.CLOSE_SYNC_SKIP,
                "close with no changes skips cloud");
        SyncCore.Record movedBook = closeBook.copy();
        movedBook.offset = 900; movedBook.updatedAt = 200000;
        String fpMoved = SyncCore.progressStateFingerprint(
                Arrays.asList(movedBook), Arrays.asList(),
                Arrays.asList(closeMark));
        check(!fpMoved.equals(fp1)
                && SyncCore.closeSyncDecision(fpMoved, fp1, false)
                == SyncCore.CLOSE_SYNC_WRITE,
                "progress change writes on close");
        Annotations.Entry newMark = closeMark.copy();
        newMark.id = "close-mark-2"; newMark.offset = 900;
        String fpMark = SyncCore.progressStateFingerprint(
                Arrays.asList(closeBook), Arrays.asList(),
                Arrays.asList(closeMark, newMark));
        check(SyncCore.closeSyncDecision(fpMark, fp1, false)
                == SyncCore.CLOSE_SYNC_WRITE,
                "bookmark change writes on close");
        SyncCore.Tombstone closeTomb =
                SyncCore.Tombstone.fromRecord(closeBook, 300000);
        String fpTomb = SyncCore.progressStateFingerprint(
                Arrays.asList(), Arrays.asList(closeTomb),
                Arrays.asList());
        check(SyncCore.closeSyncDecision(fpTomb, fp1, false)
                == SyncCore.CLOSE_SYNC_WRITE,
                "deletion tombstone writes on close");
        check(SyncCore.closeSyncDecision(fp1, "", false)
                == SyncCore.CLOSE_SYNC_WRITE,
                "no baseline (upgrade/folder change) writes once");
        String fpEmpty = SyncCore.progressStateFingerprint(
                Arrays.asList(), Arrays.asList(), Arrays.asList());
        check(SyncCore.closeSyncDecision(fpEmpty, fp1, true)
                == SyncCore.CLOSE_SYNC_SKIP,
                "empty write set never overwrites cloud progress");
        // Order independence with two books.
        SyncCore.Record closeBook2 = closeBook.copy();
        closeBook2.title = "第二本"; closeBook2.offset = 10;
        closeBook2.hash = SyncCore.sha256Hex(
                "close2".getBytes("UTF-8"));
        closeBook2.id = closeBook2.hash;
        check(SyncCore.progressStateFingerprint(
                Arrays.asList(closeBook, closeBook2),
                Arrays.asList(), Arrays.asList())
                .equals(SyncCore.progressStateFingerprint(
                Arrays.asList(closeBook2, closeBook),
                Arrays.asList(), Arrays.asList())),
                "close-sync fingerprint is order-independent");

        // --- Immediate close + background write queue/retry:
        check(SyncCore.shouldQueueCloseSync(true, true, false),
                "close with pending changes queues background write");
        check(SyncCore.shouldQueueCloseSync(true, false, true),
                "leftover pending marker queues background write");
        check(!SyncCore.shouldQueueCloseSync(true, false, false),
                "close with no changes queues nothing");
        check(!SyncCore.shouldQueueCloseSync(false, true, true),
                "no cloud folder queues nothing");
        check(SyncCore.closeSyncNeedsRetry(false, true),
                "failed write with pending change retries");
        check(SyncCore.closeSyncNeedsRetry(true, true),
                "newer change during write still retries");
        check(!SyncCore.closeSyncNeedsRetry(true, false),
                "successful write with nothing pending is settled");
        check(!SyncCore.closeSyncNeedsRetry(false, false),
                "nothing pending needs no retry");

        // System error log imported as a book: never uploaded,
        // never downloaded, dropped from merged, cloud file
        // deleted (cleanup propagates to every device).
        SyncCore.Record errLocal = new SyncCore.Record();
        errLocal.title = "errpro_1007000_09.15";
        errLocal.format = "txt"; errLocal.size = 12345;
        errLocal.hash = SyncCore.sha256Hex(
                "errpro".getBytes("UTF-8"));
        errLocal.id = errLocal.hash;
        errLocal.legacyId = SyncCore.legacyId(
                errLocal.title, errLocal.size);
        errLocal.updatedAt = 100000;
        errLocal.hasLocalFile = true;
        errLocal.cloudFile = SyncCore.cloudFileName(
                errLocal.title, errLocal.hash, "txt");
        SyncCore.Plan errPlan = SyncCore.plan(
                Arrays.asList(errLocal),
                Arrays.asList(errLocal.copy()),
                Arrays.asList(errLocal.cloudFile),
                Arrays.asList(), false);
        check(errPlan.merged.isEmpty()
                && errPlan.uploads.isEmpty()
                && errPlan.downloads.isEmpty()
                && errPlan.cloudFilesToDelete.contains(
                        errLocal.cloudFile)
                && errPlan.deletedFromCloud == 1,
                "errpro record cleaned, cloud file deleted");
        check(SyncCore.orphanRecords(
                Arrays.asList(errLocal.cloudFile),
                Arrays.asList()).isEmpty(),
                "errpro orphan cloud file not downloaded");

        // ---- clear library + rescan: snapshot reattach ----
        // Snapshot: real progress + manual shelf. Fresh rescan
        // record: zero progress, file mtime stamp, new folder.
        SyncCore.Record snap = new SyncCore.Record();
        snap.title = "伊藤潤二恐怖漫畫精選 - 第01卷";
        snap.format = "mobi"; snap.size = 50000000L;
        snap.hash = SyncCore.sha256Hex("ito".getBytes("UTF-8"));
        snap.id = snap.hash;
        snap.legacyId = SyncCore.legacyId(snap.title, snap.size);
        snap.offset = 0; snap.pdfPage = 120; snap.pdfTotal = 200;
        snap.updatedAt = 200000;
        snap.shelf = "comic"; snap.shelfUpdatedAt = 150000;
        snap.sourceFolder = "舊資料夾";
        snap.cloudFile = SyncCore.cloudFileName(
                snap.title, snap.hash, "mobi");
        SyncCore.Record fresh = snap.copy();
        fresh.pdfPage = 0; fresh.pdfTotal = 0;
        fresh.updatedAt = 100000; // file mtime
        fresh.shelf = ""; fresh.shelfUpdatedAt = 0;
        fresh.sourceFolder = "伊藤潤二";
        fresh.cloudFile = "";
        fresh.hasLocalFile = true;
        SyncCore.Record restoredSnap =
                SyncCore.restoreClearedSnapshot(fresh, snap);
        check(restoredSnap.pdfPage == 120 && restoredSnap.pdfTotal == 200
                && restoredSnap.updatedAt == 200000,
                "clear+rescan: snapshot progress reattached");
        check("comic".equals(restoredSnap.shelf)
                && restoredSnap.shelfUpdatedAt == 150000,
                "clear+rescan: manual shelf reattached");
        check("伊藤潤二".equals(restoredSnap.sourceFolder),
                "clear+rescan: fresh source folder wins");
        check(restoredSnap.cloudFile.equals(snap.cloudFile),
                "clear+rescan: cloud file name retained");
        // Fresh record with genuinely newer progress (cloud)
        // must win over the snapshot.
        SyncCore.Record newer = fresh.copy();
        newer.pdfPage = 150; newer.pdfTotal = 200;
        newer.updatedAt = 300000;
        SyncCore.Record restoredNewer =
                SyncCore.restoreClearedSnapshot(newer, snap);
        check(restoredNewer.pdfPage == 150
                && restoredNewer.updatedAt == 300000,
                "clear+rescan: newer fresh progress wins");
        // A fresh near-zero stamp must not erase snapshot
        // progress (opened once at page 1 after clearing).
        SyncCore.Record nearZero = fresh.copy();
        nearZero.pdfPage = 1; nearZero.pdfTotal = 200;
        nearZero.updatedAt = 400000;
        SyncCore.Record restoredNz =
                SyncCore.restoreClearedSnapshot(nearZero, snap);
        check(restoredNz.pdfPage == 120,
                "clear+rescan: near-zero fresh does not erase progress");

        // ---- duplicate cloud books/ folders (books + books (1)) ----
        // Two devices created books/ at once; Drive renamed one
        // copy. Both must be recognised and read merged, uploads
        // consolidate into the exact "books".
        check(SyncCore.isBooksDirName("books"), "books dir exact");
        check(SyncCore.isBooksDirName("books (1)"),
                "books dir duplicate (1)");
        check(SyncCore.isBooksDirName("books (12)"),
                "books dir duplicate (12)");
        check(SyncCore.isBooksDirName("Books (2)"),
                "books dir case-insensitive");
        check(SyncCore.isBooksDirName("books (copy)"),
                "books dir copy suffix");
        check(!SyncCore.isBooksDirName("books 2024"),
                "user folder books 2024 not adopted");
        check(!SyncCore.isBooksDirName("my books"),
                "user folder my books not adopted");
        check(!SyncCore.isBooksDirName("books (0)"),
                "books (0) not a duplicate suffix");
        check(!SyncCore.isBooksDirName("books ()"),
                "books () not a duplicate suffix");
        check(!SyncCore.isBooksDirName("books (1) old"),
                "books (1) old not adopted");
        check(!SyncCore.isBooksDirName("books__x.epub"),
                "fallback file not a books dir");
        check(!SyncCore.isBooksDirName(null), "null not a books dir");
        check(SyncCore.booksDirRank("books") == 0
                && SyncCore.booksDirRank("books (1)") == 1
                && SyncCore.booksDirRank("books (2)") == 2
                && SyncCore.booksDirRank("books") <
                        SyncCore.booksDirRank("books (1)")
                && SyncCore.booksDirRank("books (1)") <
                        SyncCore.booksDirRank("books (copy)"),
                "books dir rank: exact first, then suffix order");

        // ---- duplicate same-name files inside books/ ----
        // Kang 2026-12-15: every book twice under identical name.
        SyncCore.DuplicatePlan dup1 = SyncCore.planDuplicateCleanup(
                Arrays.asList("1骸骨之城__cf7a3b577c47.epub",
                        "1骸骨之城__cf7a3b577c47.epub",
                        "2灰燼之城__d6f51327d1fc.epub"),
                Arrays.asList(1000L, 1000L, 2000L));
        check(dup1.deleteIndices.equals(Arrays.asList(1))
                && dup1.keptDifferentSize.isEmpty(),
                "dup files: same name+size keeps first, deletes rest");
        SyncCore.DuplicatePlan dup3 = SyncCore.planDuplicateCleanup(
                Arrays.asList("a__0123456789ab.epub",
                        "a__0123456789ab.epub",
                        "a__0123456789ab.epub"),
                Arrays.asList(500L, 500L, 500L));
        check(dup3.deleteIndices.equals(Arrays.asList(1, 2)),
                "dup files: three copies delete two");
        SyncCore.DuplicatePlan dupDiff =
                SyncCore.planDuplicateCleanup(
                        Arrays.asList("a__0123456789ab.epub",
                                "a__0123456789ab.epub"),
                        Arrays.asList(500L, 600L));
        check(dupDiff.deleteIndices.isEmpty()
                && dupDiff.keptDifferentSize.size() == 1,
                "dup files: different size keeps both");
        SyncCore.DuplicatePlan dupUnknown =
                SyncCore.planDuplicateCleanup(
                        Arrays.asList("a__0123456789ab.epub",
                                "a__0123456789ab.epub"),
                        Arrays.asList(0L, 0L));
        check(dupUnknown.deleteIndices.isEmpty()
                && dupUnknown.keptDifferentSize.size() == 1,
                "dup files: unknown size keeps both");
        SyncCore.DuplicatePlan dupSingle =
                SyncCore.planDuplicateCleanup(
                        Arrays.asList("a__0123456789ab.epub",
                                "b__0123456789ac.epub"),
                        Arrays.asList(500L, 500L));
        check(dupSingle.deleteIndices.isEmpty()
                && dupSingle.keptDifferentSize.isEmpty(),
                "dup files: single copies untouched");
        SyncCore.DuplicatePlan dupProgress =
                SyncCore.planDuplicateCleanup(
                        Arrays.asList("habao-progress-abcd1234.json",
                                "habao-progress-abcd1234.json",
                                "watermelon-progress-abcd1234.json",
                                "watermelon-progress-abcd1234.json",
                                "x__0123456789ab.epub.habao-uploading-zz",
                                "x__0123456789ab.epub.habao-uploading-zz"),
                        Arrays.asList(100L, 100L, 100L, 100L,
                                100L, 100L));
        check(dupProgress.deleteIndices.isEmpty()
                && dupProgress.keptDifferentSize.isEmpty(),
                "dup files: progress and temp files untouched");

        // ---- grouped duplicate cleanup (merged snapshot) ----
        // Same name+size in DIFFERENT books/ folders is folder
        // consolidation's case, never deleted here; duplicates
        // inside one folder delete all but the oldest there,
        // even when another folder holds an older copy.
        SyncCore.DuplicatePlan dupGrouped =
                SyncCore.planDuplicateCleanupGrouped(
                        Arrays.asList(
                                "a__0123456789ab.epub",   // 0 books, newer
                                "a__0123456789ab.epub",   // 1 books (1), oldest overall
                                "a__0123456789ab.epub",   // 2 books, oldest in books
                                "b__0123456789ac.epub",   // 3 books
                                "b__0123456789ac.epub"),  // 4 books (1)
                        Arrays.asList(500L, 500L, 500L, 700L, 700L),
                        Arrays.asList(300L, 100L, 200L, 100L, 100L),
                        Arrays.asList("books", "books1", "books",
                                "books", "books1"));
        check(dupGrouped.deleteIndices.equals(Arrays.asList(0))
                && dupGrouped.keptDifferentSize.isEmpty(),
                "dup grouped: cross-folder copies kept, "
                + "in-folder dup deletes newer, keeps folder-oldest");
        // Different size inside one folder: keep + report once
        // per folder; unknown folder (root fallback / unscoped)
        // entries are never deleted.
        SyncCore.DuplicatePlan dupGroupedDiff =
                SyncCore.planDuplicateCleanupGrouped(
                        Arrays.asList(
                                "a__0123456789ab.epub",   // 0 books
                                "a__0123456789ab.epub",   // 1 books, diff size
                                "c__0123456789ad.epub",   // 2 unknown folder
                                "c__0123456789ad.epub",   // 3 unknown folder
                                "d__0123456789ae.epub",   // 4 books
                                "d__0123456789ae.epub"),  // 5 books, unknown size
                        Arrays.asList(500L, 600L, 500L, 500L, 0L, 0L),
                        Arrays.asList(100L, 200L, 100L, 200L,
                                100L, 200L),
                        Arrays.asList("books", "books", "", null,
                                "books", "books"));
        check(dupGroupedDiff.deleteIndices.isEmpty()
                && dupGroupedDiff.keptDifferentSize.equals(
                        Arrays.asList("a__0123456789ab.epub",
                                "d__0123456789ae.epub")),
                "dup grouped: diff/unknown size kept+reported, "
                + "unknown-folder copies untouched");
        check(SyncCore.planDuplicateCleanupGrouped(
                        null, null, null, null)
                        .deleteIndices.isEmpty()
                && SyncCore.planDuplicateCleanupGrouped(
                        Arrays.asList("a__0123456789ab.epub",
                                "a__0123456789ab.epub"),
                        Arrays.asList(500L, 500L), null,
                        Arrays.asList("books", "books"))
                        .deleteIndices.equals(Arrays.asList(1)),
                "dup grouped: null inputs safe, missing mtimes "
                + "keep listing order");

        // ---- batch upload confirmation (one listing) ----
        SyncCore.Record up1 = new SyncCore.Record();
        up1.title = "甲"; up1.format = "epub";
        up1.hash = "aaaa1111bbbb" + "0".repeat(52);
        up1.cloudFile = "甲__aaaa1111bbbb.epub";
        SyncCore.Record up2 = new SyncCore.Record();
        up2.title = "乙"; up2.format = "epub";
        up2.hash = "cccc2222dddd" + "0".repeat(52);
        up2.cloudFile = "乙__cccc2222dddd.epub";
        SyncCore.Record up3 = new SyncCore.Record();
        up3.title = "丙"; up3.format = "pdf";
        up3.hash = "eeee3333ffff" + "0".repeat(52);
        up3.cloudFile = "丙__eeee3333ffff.pdf";
        // 乙 not visible yet (propagation delay), 丙 visible
        // under a provider-renamed name (hash prefix matches).
        SyncCore.UploadConfirmPlan batch =
                SyncCore.confirmUploadedFiles(
                        Arrays.asList(up1, up2, up3),
                        Arrays.asList("甲__aaaa1111bbbb.epub",
                                "丙 (1)__eeee3333ffff.pdf",
                                "別人的書__999988887777.epub"));
        check(batch.confirmedCount == 2
                && "甲__aaaa1111bbbb.epub".equals(
                        batch.confirmedNames.get(0))
                && batch.confirmedNames.get(1) == null
                && "丙 (1)__eeee3333ffff.pdf".equals(
                        batch.confirmedNames.get(2))
                && batch.unconfirmedIndices.equals(
                        Arrays.asList(1)),
                "batch confirm: exact + hash-prefix confirm, "
                + "missing one unconfirmed only");
        // Empty/failed listing: everything unconfirmed, nothing
        // judged failed; empty batch confirms nothing.
        SyncCore.UploadConfirmPlan batchNone =
                SyncCore.confirmUploadedFiles(
                        Arrays.asList(up1, up2), null);
        check(batchNone.confirmedCount == 0
                && batchNone.unconfirmedIndices.equals(
                        Arrays.asList(0, 1)),
                "batch confirm: no listing leaves all unconfirmed");
        check(SyncCore.confirmUploadedFiles(
                        new ArrayList<>(),
                        Arrays.asList("甲__aaaa1111bbbb.epub"))
                        .confirmedNames.isEmpty()
                && SyncCore.confirmUploadedFiles(null, null)
                        .confirmedCount == 0,
                "batch confirm: empty/null batch safe");
        // A confirmed name is not consumed (old per-book
        // listings judged each record independently), and a
        // root-fallback bare name confirms the same way.
        SyncCore.Record up1Again = up1.copy();
        SyncCore.UploadConfirmPlan batchDup =
                SyncCore.confirmUploadedFiles(
                        Arrays.asList(up1, up1Again),
                        Arrays.asList("甲__aaaa1111bbbb.epub"));
        check(batchDup.confirmedCount == 2
                && batchDup.unconfirmedIndices.isEmpty(),
                "batch confirm: same cloud file confirms both, "
                + "not consumed");

        // ---- cloud comic cleanup under 漫畫完全不同步 ----
        // Kang 2026-12-15: remove mistakenly-synced comics from
        // cloud books/, narrowly: original-library comic only.
        SyncCore.Record comic = new SyncCore.Record();
        comic.title = "JOJO第18卷"; comic.format = "cbz";
        comic.size = 5000; comic.hasLocalFile = true;
        comic.hash = "aaaa1111bbbb" + "0".repeat(52);
        comic.id = comic.hash; comic.comicFolder = true;
        SyncCore.Record book = new SyncCore.Record();
        book.title = "小說"; book.format = "epub";
        book.size = 3000; book.hasLocalFile = true;
        book.hash = "cccc2222dddd" + "0".repeat(52);
        book.id = book.hash;
        List<String> cloudNames2 = Arrays.asList(
                "JOJO第18卷__aaaa1111bbbb.cbz",       // 0 comic: delete
                "小說__cccc2222dddd.epub",            // 1 book: keep
                "未知漫畫__eeee3333ffff.cbz",          // 2 unknown: keep
                "habao-progress-abcd1234.json",        // 3 progress: keep
                "JOJO第18卷__aaaa1111bbbb.cbz",       // 4 dup copy: delete
                "JOJO第18卷__aaaa1111bbbb.cbz");      // 5 wrong size: keep
        List<Long> cloudSizes2 = Arrays.asList(
                5000L, 3000L, 9000L, 100L, 5000L, 4999L);
        SyncCore.ComicCleanupPlan cc = SyncCore.planCloudComicCleanup(
                true, Arrays.asList(comic, book),
                Arrays.asList(comic, book), cloudNames2, cloudSizes2);
        check(cc.deleteIndices.equals(Arrays.asList(0, 4)),
                "cloud comic cleanup: original comic copies deleted, "
                + "book/unknown/progress/wrong-size kept");
        SyncCore.ComicCleanupPlan ccOff =
                SyncCore.planCloudComicCleanup(
                        false, Arrays.asList(comic),
                        Arrays.asList(comic), cloudNames2, cloudSizes2);
        check(ccOff.deleteIndices.isEmpty(),
                "cloud comic cleanup: comic sync on deletes nothing");
        // Downloaded-only comic (not in original library): the
        // caller passes no original record, so cloud copy stays.
        SyncCore.ComicCleanupPlan ccDl =
                SyncCore.planCloudComicCleanup(
                        true, new ArrayList<>(),
                        Arrays.asList(comic), cloudNames2, cloudSizes2);
        check(ccDl.deleteIndices.isEmpty(),
                "cloud comic cleanup: downloaded-only comic kept");
        // Manual move to book shelf wins over comic folder.
        SyncCore.Record movedToBook = comic.copy();
        movedToBook.shelf = "book"; movedToBook.shelfUpdatedAt = 99;
        SyncCore.ComicCleanupPlan ccMoved =
                SyncCore.planCloudComicCleanup(
                        true, Arrays.asList(movedToBook),
                        Arrays.asList(movedToBook),
                        cloudNames2, cloudSizes2);
        check(ccMoved.deleteIndices.isEmpty(),
                "cloud comic cleanup: manual book shelf kept");
        // Conflicting local classification vetoes deletion.
        SyncCore.ComicCleanupPlan ccVeto =
                SyncCore.planCloudComicCleanup(
                        true, Arrays.asList(comic),
                        Arrays.asList(comic, movedToBook),
                        cloudNames2, cloudSizes2);
        check(ccVeto.deleteIndices.isEmpty(),
                "cloud comic cleanup: conflicting shelf vetoes");
        // Manual move to comic shelf (epub under no comic folder)
        // counts as comic.
        SyncCore.Record movedToComic = book.copy();
        movedToComic.shelf = "comic"; movedToComic.shelfUpdatedAt = 99;
        SyncCore.ComicCleanupPlan ccManual =
                SyncCore.planCloudComicCleanup(
                        true, Arrays.asList(movedToComic),
                        Arrays.asList(movedToComic),
                        cloudNames2, cloudSizes2);
        check(ccManual.deleteIndices.equals(Arrays.asList(1)),
                "cloud comic cleanup: manual comic shelf deleted");
        // Unreadable / no-hash original comic: keep.
        SyncCore.Record unreadableComic = comic.copy();
        unreadableComic.localUnreadable = true;
        check(SyncCore.planCloudComicCleanup(true,
                Arrays.asList(unreadableComic), Arrays.asList(unreadableComic),
                cloudNames2, cloudSizes2).deleteIndices.isEmpty(),
                "cloud comic cleanup: unreadable local comic kept");


        // ---- v2.0: EPUB/MOBI/PDF comic orphan under
        // 漫畫完全不同步 (Kang: device C downloaded 38 comics).
        // Comic progress records never reach the cloud while the
        // switch is on, so the leftover cloud file is an orphan
        // classified by extension alone. Fix 1: reading stats
        // (which sync even for comics) restore the shelf by hash
        // prefix. Fix 2: a classification-only shelf stub from a
        // device holding the comic.
        String epubComicHash =
                SyncCore.sha256Hex("epub-comic".getBytes("UTF-8"));
        String epubComicName = SyncCore.cloudFileName(
                "龍狼傳 卷_01", epubComicHash, "epub");
        ReadingStats.Entry comicStat = new ReadingStats.Entry();
        comicStat.device = "devA"; comicStat.date = "2026-12-15";
        comicStat.hash = epubComicHash;
        comicStat.title = "龍狼傳 卷_01"; comicStat.format = "epub";
        comicStat.shelf = ""; comicStat.comicFolder = true;
        comicStat.sourceFolder = "龍狼傳"; comicStat.seconds = 600;
        // No evidence at all: old behaviour, orphan looks like a
        // book and downloads (true book orphans must keep working).
        SyncCore.Record bareOrphan = SyncCore.orphanRecords(
                Arrays.asList(epubComicName), Arrays.asList()).get(0);
        check(!SyncCore.isComicShelf(bareOrphan)
                && SyncCore.plan(Arrays.asList(),
                        Arrays.asList(bareOrphan),
                        Arrays.asList(epubComicName),
                        Arrays.asList(), true).downloads.size() == 1,
                "orphan epub with no stats/stub still downloads "
                + "(old-format behaviour preserved)");
        // Stats evidence: comic-folder classification restored.
        SyncCore.Record statOrphan = SyncCore.orphanRecords(
                Arrays.asList(epubComicName), Arrays.asList(),
                Arrays.asList(comicStat)).get(0);
        check(SyncCore.isComicShelf(statOrphan)
                && statOrphan.comicFolder
                && "龍狼傳".equals(statOrphan.sourceFolder),
                "orphan epub comic classified from reading stats");
        SyncCore.Plan statOrphanPlan = SyncCore.plan(
                Arrays.asList(), Arrays.asList(statOrphan),
                Arrays.asList(epubComicName), Arrays.asList(), true);
        check(statOrphanPlan.merged.isEmpty()
                && statOrphanPlan.downloads.isEmpty()
                && statOrphanPlan.excludedComics == 1,
                "comicNoSync on: stats-classified orphan comic "
                + "not downloaded");
        check(SyncCore.plan(Arrays.asList(),
                        Arrays.asList(statOrphan.copy()),
                        Arrays.asList(epubComicName),
                        Arrays.asList(), false).downloads.size() == 1,
                "comicNoSync off: stats-classified orphan comic "
                + "downloads normally");
        // Orphan book with book-shelf stats still downloads.
        String epubBookHash =
                SyncCore.sha256Hex("epub-book".getBytes("UTF-8"));
        String epubBookName = SyncCore.cloudFileName(
                "一般小說", epubBookHash, "epub");
        ReadingStats.Entry bookStat = comicStat.copy();
        bookStat.hash = epubBookHash; bookStat.title = "一般小說";
        bookStat.shelf = "book"; bookStat.comicFolder = false;
        bookStat.sourceFolder = "";
        SyncCore.Record bookOrphan = SyncCore.orphanRecords(
                Arrays.asList(epubBookName), Arrays.asList(),
                Arrays.asList(bookStat)).get(0);
        check(!SyncCore.isComicShelf(bookOrphan)
                && SyncCore.plan(Arrays.asList(),
                        Arrays.asList(bookOrphan),
                        Arrays.asList(epubBookName),
                        Arrays.asList(), true).downloads.size() == 1,
                "comicNoSync on: orphan book still downloads");
        // Manual shelf in stats wins both ways: MOBI moved to
        // comic shelf excluded; CBZ moved to book shelf downloads.
        String mobiComicHash =
                SyncCore.sha256Hex("mobi-comic".getBytes("UTF-8"));
        String mobiComicName = SyncCore.cloudFileName(
                "伊藤潤二 第01卷", mobiComicHash, "mobi");
        ReadingStats.Entry mobiStat = comicStat.copy();
        mobiStat.hash = mobiComicHash; mobiStat.format = "mobi";
        mobiStat.shelf = "comic"; mobiStat.comicFolder = false;
        SyncCore.Record mobiOrphan = SyncCore.orphanRecords(
                Arrays.asList(mobiComicName), Arrays.asList(),
                Arrays.asList(mobiStat)).get(0);
        check(SyncCore.plan(Arrays.asList(),
                        Arrays.asList(mobiOrphan),
                        Arrays.asList(mobiComicName),
                        Arrays.asList(), true).downloads.isEmpty(),
                "comicNoSync on: manual-comic orphan mobi "
                + "not downloaded");
        ReadingStats.Entry cbzBookStat = comicStat.copy();
        cbzBookStat.hash = comicRemote.hash;
        cbzBookStat.format = "cbz"; cbzBookStat.shelf = "book";
        cbzBookStat.comicFolder = true;
        SyncCore.Record cbzBookOrphan = SyncCore.orphanRecords(
                Arrays.asList(comicRemote.cloudFile), Arrays.asList(),
                Arrays.asList(cbzBookStat)).get(0);
        check(SyncCore.plan(Arrays.asList(),
                        Arrays.asList(cbzBookOrphan),
                        Arrays.asList(comicRemote.cloudFile),
                        Arrays.asList(), true).downloads.size() == 1,
                "comicNoSync on: manual-book orphan cbz downloads");
        // Conflicting stats: newest date wins; same-date tie
        // resolves to comic (keep it off the no-sync device).
        ReadingStats.Entry oldComicStat = comicStat.copy();
        oldComicStat.date = "2026-12-01"; oldComicStat.shelf = "comic";
        oldComicStat.comicFolder = false;
        ReadingStats.Entry newBookStat = comicStat.copy();
        newBookStat.date = "2026-12-10"; newBookStat.shelf = "book";
        newBookStat.comicFolder = false;
        SyncCore.Record movedOrphan = SyncCore.orphanRecords(
                Arrays.asList(epubComicName), Arrays.asList(),
                Arrays.asList(oldComicStat, newBookStat)).get(0);
        check(!SyncCore.isComicShelf(movedOrphan),
                "stats conflict: newest manual shelf wins");
        ReadingStats.Entry tieBookStat = newBookStat.copy();
        tieBookStat.date = "2026-12-01";
        SyncCore.Record tieOrphan = SyncCore.orphanRecords(
                Arrays.asList(epubComicName), Arrays.asList(),
                Arrays.asList(oldComicStat, tieBookStat)).get(0);
        check(SyncCore.isComicShelf(tieOrphan),
                "stats conflict: same-date tie resolves to comic");

        // ---- v2.0 shelf stubs: hash + classification only.
        SyncCore.Record heldComic = new SyncCore.Record();
        heldComic.title = "龍狼傳 卷_01"; heldComic.format = "epub";
        heldComic.size = 123456; heldComic.hash = epubComicHash;
        heldComic.id = epubComicHash;
        heldComic.legacyId = SyncCore.legacyId(
                heldComic.title, heldComic.size);
        heldComic.offset = 777; heldComic.textLen = 9999;
        heldComic.updatedAt = 123000; heldComic.hasLocalFile = true;
        heldComic.cloudFile = epubComicName;
        heldComic.comicFolder = true;
        heldComic.sourceFolder = "龍狼傳";
        SyncCore.Record stub = SyncCore.shelfStubOf(heldComic);
        check(stub != null && stub.stub
                && epubComicHash.equals(stub.hash)
                && stub.title.isEmpty() && stub.size == 0
                && stub.offset == 0 && stub.updatedAt == 0
                && stub.cloudFile.isEmpty()
                && stub.legacyId.isEmpty()
                && stub.comicFolder
                && "龍狼傳".equals(stub.sourceFolder)
                && SyncCore.isComicShelf(stub),
                "shelf stub carries hash+classification, "
                + "no title/size/progress");
        check(SyncCore.shelfStubOf(bookLocal) == null,
                "book-shelf record gets no shelf stub");
        SyncCore.Record unhashedComic = heldComic.copy();
        unhashedComic.hash = ""; unhashedComic.id = "legacyonly";
        check(SyncCore.shelfStubOf(unhashedComic) == null,
                "unhashed comic gets no stub until hashed");
        check(SyncCore.shelfStubsOf(Arrays.asList(
                        heldComic, heldComic.copy(), bookLocal))
                        .size() == 1,
                "shelfStubsOf dedupes by hash, skips books");
        // Stub alone: never shown/downloaded, switch on or off.
        for (boolean exclude : new boolean[]{true, false}) {
            SyncCore.Plan stubOnly = SyncCore.plan(
                    Arrays.asList(), Arrays.asList(stub.copy()),
                    Arrays.asList(), Arrays.asList(), exclude);
            check(stubOnly.merged.isEmpty()
                    && stubOnly.downloads.isEmpty()
                    && stubOnly.uploads.isEmpty()
                    && stubOnly.noCloudFile.isEmpty()
                    && stubOnly.excludedComics == 0,
                    "stub-only group not shown/downloaded "
                    + "(excludeComics=" + exclude + ")");
        }
        // A stub does not account for the cloud file: the orphan
        // is still synthesised and grouped with the stub.
        List<SyncCore.Record> stubOrphans = SyncCore.orphanRecords(
                Arrays.asList(epubComicName),
                Arrays.asList(stub.copy()), Arrays.asList());
        check(stubOrphans.size() == 1,
                "stub does not account for cloud file, "
                + "orphan still synthesised");
        SyncCore.Plan stubOrphanOn = SyncCore.plan(
                Arrays.asList(),
                Arrays.asList(stubOrphans.get(0), stub.copy()),
                Arrays.asList(epubComicName), Arrays.asList(), true);
        check(stubOrphanOn.merged.isEmpty()
                && stubOrphanOn.downloads.isEmpty()
                && stubOrphanOn.excludedComics == 1
                && stubOrphanOn.excludedFromCloud == 1,
                "comicNoSync on: stub-classified orphan comic "
                + "not downloaded");
        SyncCore.Plan stubOrphanOff = SyncCore.plan(
                Arrays.asList(),
                Arrays.asList(stubOrphans.get(0).copy(), stub.copy()),
                Arrays.asList(epubComicName), Arrays.asList(), false);
        check(stubOrphanOff.downloads.size() == 1
                && stubOrphanOff.merged.size() == 1
                && !stubOrphanOff.merged.get(0).stub
                && SyncCore.isComicShelf(stubOrphanOff.merged.get(0))
                && "龍狼傳".equals(
                        stubOrphanOff.merged.get(0).sourceFolder),
                "comicNoSync off: stub+orphan downloads as comic "
                + "with classification");
        // Local copy classified only by another device's stub:
        // excluded from sync, but handed back for recombination
        // into the local library (must not vanish from shelf).
        SyncCore.Record localEpub = heldComic.copy();
        localEpub.comicFolder = false; localEpub.sourceFolder = "";
        SyncCore.Plan stubLocal = SyncCore.plan(
                Arrays.asList(localEpub), Arrays.asList(stub.copy()),
                Arrays.asList(epubComicName), Arrays.asList(), true);
        check(stubLocal.merged.isEmpty()
                && stubLocal.downloads.isEmpty()
                && stubLocal.uploads.isEmpty()
                && stubLocal.excludedRecords.size() == 1
                && stubLocal.excludedRecords.get(0).hasLocalFile
                && SyncCore.isComicShelf(
                        stubLocal.excludedRecords.get(0)),
                "stub-classified local copy excluded but returned "
                + "for local recombination");
        // Manual-move conflicts resolve by shelfUpdatedAt.
        SyncCore.Record manualComic = heldComic.copy();
        manualComic.comicFolder = false;
        manualComic.shelf = "comic"; manualComic.shelfUpdatedAt = 100;
        SyncCore.Record comicStub100 =
                SyncCore.shelfStubOf(manualComic);
        SyncCore.Record remoteBookNewer = heldComic.copy();
        remoteBookNewer.hasLocalFile = false;
        remoteBookNewer.comicFolder = false;
        remoteBookNewer.shelf = "book";
        remoteBookNewer.shelfUpdatedAt = 200;
        check(SyncCore.plan(Arrays.asList(),
                        Arrays.asList(remoteBookNewer.copy(),
                                comicStub100.copy()),
                        Arrays.asList(epubComicName),
                        Arrays.asList(), true).downloads.size() == 1,
                "newer manual book move beats older comic stub");
        SyncCore.Record remoteBookOlder = remoteBookNewer.copy();
        remoteBookOlder.shelfUpdatedAt = 50;
        check(SyncCore.plan(Arrays.asList(),
                        Arrays.asList(remoteBookOlder,
                                comicStub100.copy()),
                        Arrays.asList(epubComicName),
                        Arrays.asList(), true).downloads.isEmpty(),
                "newer comic stub beats older manual book move");
        // Stub-proven comic tombstone does not delete the cloud
        // file or propagate while the switch is on.
        SyncCore.Tombstone epubTomb = new SyncCore.Tombstone();
        epubTomb.hash = epubComicHash; epubTomb.format = "epub";
        epubTomb.title = "龍狼傳 卷_01"; epubTomb.deletedAt = 200000;
        check(SyncCore.isComicShelf(epubTomb,
                        Arrays.asList(stub.copy()))
                && !SyncCore.isComicShelf(epubTomb),
                "stub classifies otherwise-unclassified "
                + "epub tombstone as comic");
        SyncCore.Plan stubTombPlan = SyncCore.plan(
                Arrays.asList(),
                Arrays.asList(stubOrphans.get(0).copy(), stub.copy()),
                Arrays.asList(epubComicName),
                Arrays.asList(epubTomb), true);
        check(stubTombPlan.downloads.isEmpty()
                && stubTombPlan.cloudFilesToDelete.isEmpty()
                && stubTombPlan.deletedTitles.isEmpty(),
                "comicNoSync on: stub-proven comic tombstone "
                + "keeps cloud file");
        // Fingerprint tracks stubs (close-sync writes when a
        // comic appears / is reclassified, skips when unchanged).
        String fpNoStub = SyncCore.progressStateFingerprint(
                Arrays.asList(), Arrays.asList(), Arrays.asList(),
                Arrays.asList(), Arrays.asList());
        String fpStub = SyncCore.progressStateFingerprint(
                Arrays.asList(), Arrays.asList(), Arrays.asList(),
                Arrays.asList(), Arrays.asList(stub.copy()));
        String fpStubAgain = SyncCore.progressStateFingerprint(
                Arrays.asList(), Arrays.asList(), Arrays.asList(),
                Arrays.asList(), Arrays.asList(stub.copy()));
        check(!fpNoStub.equals(fpStub) && fpStub.equals(fpStubAgain),
                "progress fingerprint includes shelf stubs");
        // Old-format cloud record (legacy id, no hash/stub/stats)
        // still merges and downloads as before.
        SyncCore.Record legacyRemoteV2 = new SyncCore.Record();
        legacyRemoteV2.title = "舊版的書"; legacyRemoteV2.format = "epub";
        legacyRemoteV2.size = 4321;
        legacyRemoteV2.id = SyncCore.legacyId("舊版的書", 4321);
        legacyRemoteV2.offset = 10; legacyRemoteV2.textLen = 100;
        legacyRemoteV2.updatedAt = 5000;
        String legacyName = SyncCore.cloudFileName(
                "舊版的書",
                SyncCore.sha256Hex("legacy-book".getBytes("UTF-8")),
                "epub");
        legacyRemoteV2.cloudFile = legacyName;
        check(SyncCore.plan(Arrays.asList(),
                        Arrays.asList(legacyRemoteV2),
                        Arrays.asList(legacyName),
                        Arrays.asList(), true).downloads.size() == 1,
                "old-format record without stub/stats "
                + "still downloads");

        // ---------- 串流模式 (streaming reading, vc65) ----------
        // Cloud shelf shows without downloading: downloads empty,
        // deferred holds the cloud books, merged (shelf +
        // write-back set) contains them with progress intact.
        SyncCore.Record sEpub = streamRecord(
                "串流小說", "epub", "stream-epub", 5000);
        sEpub.offset = 400; sEpub.textLen = 1000;
        SyncCore.Record sPdf = streamRecord(
                "串流論文", "pdf", "stream-pdf", 6000);
        sPdf.pdfPage = 30; sPdf.pdfTotal = 100;
        List<String> sCloudFiles = Arrays.asList(
                sEpub.cloudFile, sPdf.cloudFile);
        SyncCore.Plan sPlan = SyncCore.plan(new ArrayList<>(),
                Arrays.asList(sEpub.copy(), sPdf.copy()),
                sCloudFiles, new ArrayList<>(), false, true);
        check(sPlan.downloads.isEmpty()
                && sPlan.streamingDeferred.size() == 2
                && sPlan.merged.size() == 2
                && sPlan.noCloudFile.isEmpty(),
                "streaming: downloads empty, cloud books deferred"
                + " but on the shelf");
        check(sPlan.merged.stream().anyMatch(r ->
                        r.title.equals("串流小說")
                        && r.offset == 400 && !r.hasLocalFile),
                "streaming: deferred book keeps cloud progress");
        SyncCore.Plan sOff = SyncCore.plan(new ArrayList<>(),
                Arrays.asList(sEpub.copy(), sPdf.copy()),
                sCloudFiles, new ArrayList<>(), false, false);
        check(sOff.downloads.size() == 2
                && sOff.streamingDeferred.isEmpty(),
                "streaming off: same cloud books download as before");
        // Progress write-back set is identical either way:
        // streaming changes transfers, never progress sync.
        List<SyncCore.Record> sMergedCopies = new ArrayList<>();
        for (SyncCore.Record r : sPlan.merged)
            sMergedCopies.add(r.copy());
        List<SyncCore.Record> sOffCopies = new ArrayList<>();
        for (SyncCore.Record r : sOff.merged)
            sOffCopies.add(r.copy());
        check(SyncCore.progressStateFingerprint(sMergedCopies,
                        new ArrayList<>(), new ArrayList<>(),
                        new ArrayList<>(), new ArrayList<>())
                .equals(SyncCore.progressStateFingerprint(
                        sOffCopies, new ArrayList<>(),
                        new ArrayList<>(), new ArrayList<>(),
                        new ArrayList<>())),
                "streaming: progress write-back fingerprint"
                + " unchanged");
        // Uploads keep the old behaviour (only downloads stop):
        // a local-only book still uploads from a streaming device.
        SyncCore.Record sLocal = streamRecord(
                "本機新書", "txt", "stream-local", 7000);
        sLocal.hasLocalFile = true;
        sLocal.cloudFile = "";
        SyncCore.Plan sUp = SyncCore.plan(
                Arrays.asList(sLocal),
                Arrays.asList(sEpub.copy()),
                Arrays.asList(sEpub.cloudFile),
                new ArrayList<>(), false, true);
        check(sUp.uploads.size() == 1
                && sUp.uploads.get(0).title.equals("本機新書")
                && sUp.downloads.isEmpty()
                && sUp.streamingDeferred.size() == 1
                && sUp.merged.size() == 2,
                "streaming: local new book still uploads,"
                + " cloud book defers");
        // Already-downloaded book: neither download nor defer.
        SyncCore.Record sHeld = sEpub.copy();
        sHeld.hasLocalFile = true;
        SyncCore.Plan sHeldPlan = SyncCore.plan(
                Arrays.asList(sHeld),
                Arrays.asList(sEpub.copy()),
                sCloudFiles, new ArrayList<>(), false, true);
        check(sHeldPlan.downloads.isEmpty()
                && sHeldPlan.streamingDeferred.stream()
                        .noneMatch(r -> r.title.equals("串流小說")),
                "streaming: already-local book opens locally,"
                + " not deferred");
        // Orphan cloud file (no progress record) shows + defers.
        List<SyncCore.Record> sOrphans = SyncCore.orphanRecords(
                Arrays.asList(sPdf.cloudFile), new ArrayList<>());
        SyncCore.Plan sOrphanPlan = SyncCore.plan(
                new ArrayList<>(), sOrphans,
                Arrays.asList(sPdf.cloudFile),
                new ArrayList<>(), false, true);
        check(sOrphanPlan.downloads.isEmpty()
                && sOrphanPlan.streamingDeferred.size() == 1
                && sOrphanPlan.merged.size() == 1,
                "streaming: orphan cloud file on shelf, deferred");
        // Record without a cloud file stays noCloudFile (the
        // 未下載原因 path), never silently deferred.
        SyncCore.Plan sNoFile = SyncCore.plan(new ArrayList<>(),
                Arrays.asList(sEpub.copy()), new ArrayList<>(),
                new ArrayList<>(), false, true);
        check(sNoFile.noCloudFile.size() == 1
                && sNoFile.streamingDeferred.isEmpty()
                && sNoFile.merged.size() == 1,
                "streaming: cloud record without file still"
                + " reported as noCloudFile");
        // Tombstone still wins under streaming.
        SyncCore.Tombstone sTomb = SyncCore.Tombstone.fromRecord(
                sEpub, 9000);
        SyncCore.Plan sDel = SyncCore.plan(new ArrayList<>(),
                Arrays.asList(sEpub.copy()),
                Arrays.asList(sEpub.cloudFile),
                Arrays.asList(sTomb), false, true);
        check(sDel.merged.isEmpty()
                && sDel.streamingDeferred.isEmpty()
                && sDel.cloudFilesToDelete
                        .contains(sEpub.cloudFile),
                "streaming: tombstoned book neither shows nor"
                + " defers, cloud file deleted");
        // 漫畫完全不同步 + streaming coexist: comic excluded
        // first, book defers; with comic sync allowed the CBZ
        // defers like any cloud book.
        SyncCore.Record sComic = streamRecord(
                "串流漫畫", "cbz", "stream-comic", 5000);
        SyncCore.Plan sBoth = SyncCore.plan(new ArrayList<>(),
                Arrays.asList(sComic.copy(), sEpub.copy()),
                Arrays.asList(sComic.cloudFile, sEpub.cloudFile),
                new ArrayList<>(), true, true);
        check(sBoth.excludedComics == 1
                && sBoth.downloads.isEmpty()
                && sBoth.streamingDeferred.size() == 1
                && sBoth.streamingDeferred.get(0).title
                        .equals("串流小說")
                && sBoth.merged.size() == 1,
                "comicNoSync+streaming: comic excluded, book"
                + " deferred, no conflict");
        SyncCore.Plan sComicStream = SyncCore.plan(
                new ArrayList<>(),
                Arrays.asList(sComic.copy()),
                Arrays.asList(sComic.cloudFile),
                new ArrayList<>(), false, true);
        check(sComicStream.streamingDeferred.size() == 1
                && sComicStream.downloads.isEmpty(),
                "streaming without comicNoSync: CBZ defers");
        // Stub-proven EPUB comic orphan (v2.0 regression) must
        // not sneak in through streaming either.
        SyncCore.Record sStubComic = streamRecord(
                "龍狼傳 卷_09", "epub", "stream-stub-comic", 5000);
        sStubComic.shelf = "comic";
        sStubComic.shelfUpdatedAt = 4000;
        SyncCore.Record sStub = SyncCore.shelfStubOf(sStubComic);
        List<SyncCore.Record> sStubOrphans =
                SyncCore.orphanRecords(
                        Arrays.asList(sStubComic.cloudFile),
                        Arrays.asList(sStub));
        List<SyncCore.Record> sStubRemote =
                new ArrayList<>(sStubOrphans);
        sStubRemote.add(sStub.copy());
        SyncCore.Plan sStubPlan = SyncCore.plan(
                new ArrayList<>(), sStubRemote,
                Arrays.asList(sStubComic.cloudFile),
                new ArrayList<>(), true, true);
        check(sStubPlan.downloads.isEmpty()
                && sStubPlan.streamingDeferred.isEmpty()
                && sStubPlan.merged.isEmpty()
                && sStubPlan.excludedComics == 1,
                "comicNoSync+streaming: stub-proven comic orphan"
                + " excluded, not deferred");
        // Progress merge unaffected: newer cloud progress wins
        // on a deferred book; newer local progress (read via
        // streaming) is what writes back.
        SyncCore.Record sLocalOld = sEpub.copy();
        sLocalOld.offset = 100; sLocalOld.updatedAt = 1000;
        SyncCore.Record sRemoteNew = sEpub.copy();
        sRemoteNew.offset = 500; sRemoteNew.updatedAt = 2000;
        SyncCore.Plan sProg = SyncCore.plan(
                Arrays.asList(sLocalOld),
                Arrays.asList(sRemoteNew),
                Arrays.asList(sEpub.cloudFile),
                new ArrayList<>(), false, true);
        check(sProg.merged.size() == 1
                && sProg.merged.get(0).offset == 500
                && sProg.progressUpdated == 1
                && sProg.streamingDeferred.size() == 1,
                "streaming: newer cloud progress applies to"
                + " deferred book");
        SyncCore.Record sLocalNew = sEpub.copy();
        sLocalNew.offset = 800; sLocalNew.updatedAt = 3000;
        SyncCore.Plan sProg2 = SyncCore.plan(
                Arrays.asList(sLocalNew),
                Arrays.asList(sRemoteNew.copy()),
                Arrays.asList(sEpub.cloudFile),
                new ArrayList<>(), false, true);
        check(sProg2.merged.get(0).offset == 800
                && sProg2.progressUpdated == 0,
                "streaming: progress read locally wins write-back");
        // A/B end-to-end: A uploads, B streams (no file lands),
        // B reads and advances, A picks the progress up.
        Cloud sCloud = new Cloud(tmp.resolve("stream-cloud"));
        Device sA = new Device(Files.createDirectories(
                tmp.resolve("stream-a")));
        Device sB = new Device(Files.createDirectories(
                tmp.resolve("stream-b")));
        byte[] sBytes = "串流測試內容".repeat(100).getBytes("UTF-8");
        SyncCore.Record sBookA = sA.addBook(
                "串流端到端", "epub", sBytes, 1000);
        sBookA.offset = 100; sBookA.textLen = 1000;
        sync(sA, sCloud);
        SyncCore.Plan sBPlan = syncStreaming(sB, sCloud);
        check(sBPlan.streamingDeferred.size() == 1
                && sB.records.size() == 1
                && sB.records.get(0).offset == 100
                && !Files.exists(sB.fileFor(sB.records.get(0))),
                "streaming A/B: B shelf has the book + progress,"
                + " no file downloaded");
        sB.records.get(0).offset = 900;
        sB.records.get(0).updatedAt = 5000;
        syncStreaming(sB, sCloud);
        check(!Files.exists(sB.fileFor(sB.records.get(0))),
                "streaming A/B: reading progress syncs without"
                + " the file ever landing on B");
        sync(sA, sCloud);
        check(sA.records.get(0).offset == 900,
                "streaming A/B: A receives B's streamed progress");
        // Format support + plain-language reasons.
        for (String f : new String[]{"txt", "epub", "mobi",
                "azw", "azw3", "pdf", "cbz", "zip", "fb2",
                "docx", "html", "htm", "md", "markdown", "rtf"})
            check(SyncCore.isStreamingSupported(f)
                    && SyncCore.streamingUnsupportedReason(f)
                            == null,
                    "streaming supported: " + f);
        for (String f : new String[]{"cbr", "rar", "cb7", "7z",
                "doc", "", "xyz"})
            check(!SyncCore.isStreamingSupported(f)
                    && SyncCore.streamingUnsupportedReason(f)
                            != null,
                    "streaming unsupported with reason: '" + f + "'");
        check(!SyncCore.isStreamingSupported(null)
                && SyncCore.streamingUnsupportedReason("cbr")
                        .contains("單本下載")
                && SyncCore.streamingUnsupportedReason("cb7")
                        .contains("CB7"),
                "streaming unsupported reason names the format"
                + " and the single-download way out");
        // Tap decision precedence.
        check(SyncCore.streamingOpenAction(true, true, "cbr",
                        true, true) == SyncCore.OPEN_LOCAL,
                "open action: local file always opens locally");
        check(SyncCore.streamingOpenAction(false, true, "cbz",
                        true, true)
                        == SyncCore.OPEN_SINGLE_DOWNLOAD_PROMPT,
                "open action: comicNoSync wins over streaming");
        check(SyncCore.streamingOpenAction(false, true, "epub",
                        true, false)
                        == SyncCore.OPEN_FETCH_STREAM,
                "open action: streaming book fetches to cache");
        check(SyncCore.streamingOpenAction(false, true, "cbr",
                        false, true)
                        == SyncCore.OPEN_STREAM_UNSUPPORTED,
                "open action: CBR explains + offers download");
        check(SyncCore.streamingOpenAction(false, false, "epub",
                        false, false)
                        == SyncCore.OPEN_SYNC_DOWNLOAD,
                "open action: streaming off keeps sync download");
        // Shelf suffix.
        check(SyncCore.cloudShelfSuffix(false, true)
                        .equals("・雲端")
                && SyncCore.cloudShelfSuffix(false, false)
                        .equals("・未下載")
                && SyncCore.cloudShelfSuffix(true, true).isEmpty(),
                "shelf suffix: 雲端 in streaming, 未下載 otherwise");
        // Cache naming + cleanup plan.
        check(SyncCore.streamingCacheFileName(sEpub)
                        .equals(sEpub.hash + ".epub"),
                "streaming cache name is hash + extension");
        SyncCore.Record sOrphanRec = new SyncCore.Record();
        sOrphanRec.format = "cbz";
        sOrphanRec.cloudFile = sComic.cloudFile;
        check(SyncCore.streamingCacheFileName(sOrphanRec)
                        .equals("cloud-"
                                + sComic.hash.substring(0, 12)
                                + ".cbz"),
                "streaming cache name falls back to cloud prefix");
        String keepName = SyncCore.streamingCacheFileName(sEpub);
        List<String> cacheNames = Arrays.asList(keepName,
                sPdf.hash + ".pdf",
                "cloud-" + sComic.hash.substring(0, 12) + ".cbz",
                "legacy-abc123.txt",
                keepName + ".habao-downloading-xyz",
                "foreign.txt", "notes");
        List<String> cleanup = SyncCore.streamingCacheCleanup(
                cacheNames, keepName);
        check(cleanup.size() == 4
                && !cleanup.contains(keepName)
                && !cleanup.contains("foreign.txt")
                && !cleanup.contains("notes"),
                "streaming cleanup: previous books + temps go,"
                + " current book and foreign files stay");
        check(SyncCore.streamingCacheCleanup(cacheNames, null)
                        .size() == 5
                && SyncCore.streamingCacheCleanup(null, null)
                        .isEmpty()
                && SyncCore.streamingCacheCleanup(
                        new ArrayList<>(), keepName).isEmpty(),
                "streaming cleanup: clear-all and empty cases");
        // Cache uri recognition (BookStore strip rule).
        check(SyncCore.isStreamingCacheUri(
                        "file:///data/user/0/com.kang/cache/"
                        + "streaming/" + keepName)
                && !SyncCore.isStreamingCacheUri(
                        "file:///storage/Books/streaming/novel.epub")
                && !SyncCore.isStreamingCacheUri(
                        "content://com.google.android.apps.docs/"
                        + "document/abc")
                && !SyncCore.isStreamingCacheUri(null)
                && !SyncCore.isStreamingCacheUri(""),
                "streaming cache uri: only cache/streaming counts");
        // BookStore save copy strips the cache uri without
        // touching the in-memory reading copy or its progress.
        com.kang.watermelonreader.BookStore.Book reading =
                com.kang.watermelonreader.BookStore.Book
                        .fromRecord(sEpub.copy(),
                                "file:///data/cache/streaming/"
                                        + keepName);
        reading.offset = 777;
        com.kang.watermelonreader.BookStore.Book forSave =
                com.kang.watermelonreader.BookStore
                        .copyForSave(reading);
        check(forSave.uri.isEmpty() && forSave.offset == 777
                && !reading.uri.isEmpty()
                && reading.offset == 777,
                "copyForSave strips cache uri, keeps progress"
                + " and the reading copy");
        com.kang.watermelonreader.BookStore.Book localBook =
                com.kang.watermelonreader.BookStore.Book
                        .fromRecord(sEpub.copy(),
                                "file:///storage/Books/novel.epub");
        check(com.kang.watermelonreader.BookStore
                        .copyForSave(localBook) == localBook,
                "copyForSave leaves real local books untouched");

        System.out.println("ALL TESTS PASSED");
    }
}
