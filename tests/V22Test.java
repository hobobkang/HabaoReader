package com.kang.watermelonreader;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Pure-JVM tests for v2.2: dictionary parsing / offline pack
 * lookup and finished/favorite mark merging. No network: all
 * fixtures are synthetic strings shaped like the real
 * moedict / Wiktionary / ECDICT payloads verified 2026-12-18.
 * Run: javac -encoding UTF-8 -cp <android.jar>:<xz.jar> -d /tmp/t \
 *   src/com/kang/watermelonreader/Dictionary.java \
 *   src/com/kang/watermelonreader/BookFormats.java \
 *   src/com/kang/watermelonreader/ProgressCore.java \
 *   src/com/kang/watermelonreader/Annotations.java \
 *   src/com/kang/watermelonreader/ComicSeries.java \
 *   src/com/kang/watermelonreader/BookStore.java \
 *   src/com/kang/watermelonreader/ReadingStats.java \
 *   src/com/kang/watermelonreader/SyncCore.java tests/V22Test.java
 *      java -cp /tmp/t:<android.jar>:<xz.jar> com.kang.watermelonreader.V22Test
 */
public class V22Test {
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        System.out.println("ok - " + msg);
    }

    public static void main(String[] args) throws Exception {
        // ---- selection cleaning / language / candidates ----
        check(Dictionary.cleanSelection(" 「hello」 ")
                .equals("hello"), "cleanSelection trims quotes");
        check(Dictionary.cleanSelection("電，").equals("電"),
                "cleanSelection trims CJK punctuation");
        check(Dictionary.isEnglishTerm("hello world"),
                "english term detected");
        check(!Dictionary.isEnglishTerm("電腦"),
                "chinese term detected");
        check(!Dictionary.isEnglishTerm("電a"),
                "mixed term treated as chinese");
        List<String> cand = Dictionary.englishCandidates(
                "Studies");
        check(cand.contains("studies") && cand.contains("study"),
                "candidates: Studies -> studies, study");
        check(Dictionary.englishCandidates("running")
                .contains("run"), "candidates: running -> run");
        check(Dictionary.englishCandidates("walked")
                .contains("walk"), "candidates: walked -> walk");
        check(Dictionary.englishCandidates("books")
                .contains("book"), "candidates: books -> book");

        // ---- HTML / moedict markup stripping ----
        check(Dictionary.stripHtml(
                "A <a href=\"/wiki/x\">greeting</a> &amp; more")
                .equals("A greeting & more"),
                "stripHtml keeps text only");
        check(Dictionary.cleanMoedictMarkup("`電~子~")
                .equals("電子"), "moedict markup stripped");

        // ---- moedict uni JSON (online chinese) ----
        String uni = "{\"title\":\"電\",\"heteronyms\":[{"
                + "\"bopomofo\":\"ㄉㄧㄢˋ\",\"pinyin\":\"diàn\","
                + "\"definitions\":[{\"type\":\"名\",\"def\":"
                + "\"一種物理現象。\",\"example\":[\"如：「`電~流~」。"
                + "\"]}]}]}";
        Dictionary.JsonPull pull = new Dictionary.JsonPull(
                new StringReader(uni), 1 << 20);
        check(pull.next() == '{', "moedict json opens");
        String[] zh = Dictionary.parseMoedictEntry(pull, true);
        check(zh[0].equals("電") && zh[1].contains("ㄉㄧㄢˋ")
                && zh[1].contains("一種物理現象")
                && zh[1].contains("電流"),
                "moedict entry parsed with bopomofo/def/example");

        // ---- Wiktionary definition JSON (online english) ----
        String wik = "{\"en\":[{\"partOfSpeech\":\"Interjection\","
                + "\"definitions\":[{\"definition\":\"A <a href="
                + "\\\"/wiki/greeting\\\">greeting</a>.\","
                + "\"examples\":[\"<b>Hello</b>, world!\"]}]}]}";
        String en = Dictionary.parseWiktionary(
                new StringReader(wik));
        check(en.contains("Interjection")
                && en.contains("A greeting.")
                && en.contains("Hello, world!")
                && !en.contains("<"),
                "wiktionary entry parsed as plain text");

        // ---- ECDICT CSV row (quoted commas/newlines) ----
        String csv = "word,phonetic,definition,translation,pos,"
                + "collins,oxford,tag,bnc,frq,exchange,detail,"
                + "audio\n"
                + "hello,həˈləʊ,\"greeting, salutation\","
                + "\"int. 喂；你好\nn. 问候\",,,,,,,,,\n"
                + "world,wɜːld,earth,世界,,,,,,,,,\n";
        List<List<String>> rows = new ArrayList<>();
        Dictionary.CsvReader reader = new Dictionary.CsvReader(
                new StringReader(csv));
        List<String> row;
        while ((row = reader.nextRecord()) != null) rows.add(row);
        check(rows.size() == 3, "csv rows parsed");
        check(rows.get(1).get(2).equals("greeting, salutation"),
                "csv quoted comma kept");
        check(rows.get(1).get(3).contains("问候"),
                "csv quoted newline kept");

        // ---- offline pack lookup on a synthetic pack ----
        Path pack = Files.createTempDirectory("dictpack");
        writeShard(pack, "en", "hello", "hello\t"
                + Dictionary.escapeField(
                        "音標：həˈləʊ\nint. 喂；你好"));
        writeShard(pack, "zh", "電腦", "電腦\t"
                + Dictionary.escapeField(
                        "注音：ㄉㄧㄢˋ ㄋㄠˇ\n名詞\n電子計算機。"));
        Dictionary.Result offEn = Dictionary.offlineLookup(
                pack.toFile(), "hellos");
        check(offEn != null && offEn.foundTerm.equals("hello")
                && offEn.body.contains("你好"),
                "offline english falls back to base form");
        Dictionary.Result offZh = Dictionary.offlineLookup(
                pack.toFile(), "電腦桌");
        check(offZh != null && offZh.foundTerm.equals("電腦")
                && offZh.body.contains("電子計算機"),
                "offline chinese falls back to shorter prefix");
        check(Dictionary.offlineLookup(pack.toFile(), "不存在的詞")
                == null, "offline miss returns null");
        check(!Dictionary.isPackReady(pack.toFile()),
                "incomplete pack is not ready");

        // ---- finished/favorite mark merging ----
        SyncCore.Record local = book("h1", 100);
        local.finished = true;
        local.marksUpdatedAt = 500;
        SyncCore.Record cloudOld = book("h1", 100);
        // cloud record from an old version: no marks at all.
        SyncCore.Plan p1 = SyncCore.plan(
                list(local), list(cloudOld),
                new ArrayList<>());
        SyncCore.Record m1 = find(p1.merged, "h1");
        check(m1.finished && m1.marksUpdatedAt == 500,
                "old cloud record never clears marks");

        SyncCore.Record local2 = book("h1", 100);
        local2.finished = true;
        local2.marksUpdatedAt = 500;
        SyncCore.Record cloudNewer = book("h1", 100);
        cloudNewer.finished = false;
        cloudNewer.favorite = true;
        cloudNewer.marksUpdatedAt = 900;
        SyncCore.Plan p2 = SyncCore.plan(
                list(local2), list(cloudNewer),
                new ArrayList<>());
        SyncCore.Record m2 = find(p2.merged, "h1");
        check(!m2.finished && m2.favorite
                && m2.marksUpdatedAt == 900,
                "newest marking wins both flags");

        SyncCore.Record local3 = book("h1", 100);
        local3.finished = true;
        local3.marksUpdatedAt = 700;
        SyncCore.Record cloud3 = book("h1", 100);
        cloud3.favorite = true;
        cloud3.marksUpdatedAt = 700;
        SyncCore.Plan p3 = SyncCore.plan(
                list(local3), list(cloud3),
                new ArrayList<>());
        SyncCore.Record m3 = find(p3.merged, "h1");
        check(m3.finished && m3.favorite,
                "same-millisecond marks union");

        // Fingerprint must change when only marks change, or
        // close-time incremental sync would skip the upload.
        SyncCore.Record a = book("h1", 100);
        SyncCore.Record b = book("h1", 100);
        b.favorite = true;
        b.marksUpdatedAt = 123;
        check(!SyncCore.progressStateFingerprint(list(a),
                        new ArrayList<>(), new ArrayList<>())
                .equals(SyncCore.progressStateFingerprint(
                        list(b), new ArrayList<>(),
                        new ArrayList<>())),
                "fingerprint covers marks");

        System.out.println("ALL V22 TESTS PASSED");
    }

    static void writeShard(Path pack, String lang, String key,
            String line) throws Exception {
        int shard = Dictionary.shardOf(key);
        Path f = pack.resolve(String.format(
                "%s-%02d.tsv", lang, shard));
        Files.write(f, (line + "\n").getBytes(
                StandardCharsets.UTF_8));
    }

    static SyncCore.Record book(String hash, long updatedAt) {
        SyncCore.Record r = new SyncCore.Record();
        r.title = "Book " + hash;
        r.format = "epub";
        r.size = 10;
        r.hash = hash;
        r.id = hash;
        r.legacyId = SyncCore.legacyId(r.title, 10);
        r.updatedAt = updatedAt;
        r.hasLocalFile = true;
        return r;
    }

    static List<SyncCore.Record> list(SyncCore.Record r) {
        List<SyncCore.Record> out = new ArrayList<>();
        out.add(r);
        return out;
    }

    static SyncCore.Record find(List<SyncCore.Record> rs,
            String hash) {
        for (SyncCore.Record r : rs)
            if (hash.equals(r.hash)) return r;
        throw new AssertionError("record not found: " + hash);
    }
}
