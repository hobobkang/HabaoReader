import com.kang.watermelonreader.*;
import java.util.*;

/** Reader-extras tests: in-book search, library matching,
* comic next episode, TTS chunking, notes export.
* Run: javac -encoding UTF-8 -d /tmp/t \
* src/com/kang/watermelonreader/BookFormats.java \
* src/com/kang/watermelonreader/Annotations.java \
* src/com/kang/watermelonreader/ComicSeries.java \
* src/com/kang/watermelonreader/ProgressCore.java \
* src/com/kang/watermelonreader/SyncCore.java \
* src/com/kang/watermelonreader/BookStore.java \
* src/com/kang/watermelonreader/ReaderExtras.java \
* tests/ReaderExtrasTest.java && java -cp /tmp/t ReaderExtrasTest
* (BookStore needs org.json; if unavailable, compile with the
* android.jar on the classpath instead.) */
public class ReaderExtrasTest {
static void check(boolean c, String m) {
if (!c) throw new AssertionError(m);
System.out.println("ok - " + m);
}
static BookStore.Book book(String title, String folder,
String hash) {
BookStore.Book b = new BookStore.Book();
b.title = title; b.sourceFolder = folder;
b.hash = hash; b.id = hash; b.format = "cbz";
b.size = 1000;
return b;
}
public static void main(String[] a) {
// In-book search: CJK + Latin case-insensitive + limit.
String text = "第一章 哈寶寶出場。\nHello World, hello reader。\n"
+ "[[IMG:pic1.png]]哈寶寶又來了，Hello again。";
List<ReaderExtras.Hit> hits =
ReaderExtras.searchInText(text, "哈寶寶", 100);
check(hits.size() == 2, "CJK hits 2");
check(text.startsWith("哈寶寶", hits.get(0).offset),
"hit offset points at keyword");
check(hits.get(0).snippet.contains("哈寶寶"),
"snippet contains keyword");
check(ReaderExtras.searchInText(text, "HELLO", 100)
.size() == 3, "Latin case-insensitive hits 3");
check(ReaderExtras.searchInText(text, "hello", 2)
.size() == 2, "limit caps hits");
check(ReaderExtras.searchInText(text, "不存在", 100)
.isEmpty(), "no hit empty");
check(ReaderExtras.searchInText(text, " ", 100)
.isEmpty(), "blank query empty");
check(ReaderExtras.searchInText(text, "IMG", 100)
.isEmpty(), "image marker not a hit");

// Library matching.
check(ReaderExtras.libraryMatches("One Piece 第01集",
"One piece", "onepiece"), "library latin no-space");
check(ReaderExtras.libraryMatches("第01集", "JOJO冒險野郎",
"jojo"), "library series folder matches episode");
check(ReaderExtras.libraryMatches("書名", "", ""),
"empty query matches all");
check(!ReaderExtras.libraryMatches("書名", "資料夾", "漫畫"),
"library non-match");

// Next episode: folder series, part/volume order.
List<BookStore.Book> all = Arrays.asList(
book("第3部01卷", "JOJO", "h3"),
book("第1部02卷", "JOJO", "h2"),
book("第1部01卷", "JOJO", "h1"),
book("其他 第1集", "其他", "hx"));
BookStore.Book cur = book("第1部01卷", "JOJO", "h1");
check("h2".equals(ReaderExtras.nextEpisode(all, cur).hash),
"next after 1部01 is 1部02");
check("h3".equals(ReaderExtras.nextEpisode(all,
book("第1部02卷", "JOJO", "h2")).hash),
"next after 1部02 is 3部01");
check(ReaderExtras.nextEpisode(all,
book("第3部01卷", "JOJO", "h3")) == null,
"last episode null");
check(ReaderExtras.nextEpisode(all,
book("不在庫", "JOJO", "hz")) == null,
"unknown book null");

// TTS chunking.
StringBuilder sb = new StringBuilder();
for (int i = 0; i < 40; i++)
sb.append("這是第").append(i).append("句話，用來測試朗讀切分。");
String longText = sb.toString();
List<ReaderExtras.Chunk> chunks =
ReaderExtras.ttsChunks(longText, 0, 200);
check(chunks.size() > 1, "tts splits long text");
boolean bounded = true, ordered = true;
for (int i = 0; i < chunks.size(); i++) {
if (chunks.get(i).end - chunks.get(i).start > 200)
bounded = false;
if (i > 0 && chunks.get(i).start
!= chunks.get(i - 1).end) ordered = false;
}
check(bounded, "tts chunks within max");
check(ordered, "tts chunks contiguous offsets");
check(ReaderExtras.ttsChunks("[[IMG:x.png]]\n\n", 0, 200)
.isEmpty(), "tts drops marker-only text");
check(ReaderExtras.cleanForTts("# 標題 *粗體*")
.equals("標題 粗體"), "tts cleans markdown");
check(ReaderExtras.TTS_RATES.length == 4
&& ReaderExtras.ttsRate(0) == 1.0f
&& ReaderExtras.ttsRate(1) == 1.25f
&& ReaderExtras.ttsRate(2) == 1.5f
&& ReaderExtras.ttsRate(3) == 2.0f, "tts rates 1/1.25/1.5/2");
check(ReaderExtras.clampTtsRateIndex(-3) == 0
&& ReaderExtras.clampTtsRateIndex(99) == 3,
"tts rate index clamped");
check(ReaderExtras.migrateOldTtsRateIndex(0) == 0
&& ReaderExtras.migrateOldTtsRateIndex(1) == 1
&& ReaderExtras.migrateOldTtsRateIndex(2) == 1
&& ReaderExtras.migrateOldTtsRateIndex(3) == 2
&& ReaderExtras.migrateOldTtsRateIndex(4) == 3
&& ReaderExtras.migrateOldTtsRateIndex(99) == 3,
"old 1.15x setting migrates to 1.25x");

// Notes export.
Annotations.Entry bm = new Annotations.Entry();
bm.kind = Annotations.KIND_BOOKMARK;
bm.offset = 500; bm.textLen = 1000;
bm.quote = "書籤片段"; bm.createdAt = 1765684800000L;
Annotations.Entry hl = new Annotations.Entry();
hl.kind = Annotations.KIND_HIGHLIGHT;
hl.offset = 100; hl.textLen = 1000;
hl.quote = "畫線內容"; hl.color = "blue";
hl.createdAt = 1765684800000L;
Annotations.Entry del = hl.copy();
del.id = "d"; del.deletedAt = del.createdAt + 1;
del.updatedAt = del.createdAt;
String out = ReaderExtras.notesExport("測試書",
Arrays.asList(bm), Arrays.asList(hl, del),
"2026-12-14 15:00");
check(out.contains("書名：測試書"), "export title");
check(out.contains("書籤 1 條、畫線 1 條"),
"export counts exclude deleted");
check(out.contains("[50%] 書籤片段"), "export bookmark line");
check(out.contains("[10%] \u3010\u6dfa\u85cd\u3011\u756b\u7dda\u5167\u5bb9"),
"export highlight line");
check(ReaderExtras.notesFileName("a/b c:d")
.equals("a_b_c_d-筆記.txt"), "export file name safe");
System.out.println("ALL PASS");
}
}
