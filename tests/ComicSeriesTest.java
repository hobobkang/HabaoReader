import com.kang.watermelonreader.BookFormats;
import com.kang.watermelonreader.BookStore;
import com.kang.watermelonreader.ComicSeries;
import java.util.*;

/** Series grouping + shelf classification tests.
* Run: javac -encoding UTF-8 -cp <android.jar> -d /tmp/t \
* src/.../BookFormats.java src/.../ComicSeries.java \
* src/.../BookStore.java src/.../SyncCore.java \
* src/.../ProgressCore.java src/.../Annotations.java \
* tests/ComicSeriesTest.java
* java -cp /tmp/t:<android.jar> ComicSeriesTest */
public class ComicSeriesTest {
static void check(boolean c, String m) {
if (!c) throw new AssertionError(m);
System.out.println("ok - " + m);
}
static BookStore.Book book(String title, String format) {
BookStore.Book b = new BookStore.Book();
b.title = title; b.format = format;
return b;
}
static BookStore.Book bookIn(String title, String folder) {
BookStore.Book b = book(title, "cbz");
b.sourceFolder = folder;
return b;
}
public static void main(String[] a) {
// ---- base name / episode extraction ----
check("進擊的巨人".equals(ComicSeries.baseName("進擊的巨人 第01集")), "第01集");
check(ComicSeries.episodeOf("進擊的巨人 第01集") == 1, "ep1");
check("海賊王".equals(ComicSeries.baseName("海賊王 第2卷")), "第2卷");
check("火影忍者".equals(ComicSeries.baseName("火影忍者 第3話")), "第3話");
check("My Comic".equals(ComicSeries.baseName("My Comic vol.2")), "vol.2");
check("My Comic".equals(ComicSeries.baseName("My Comic Vol 10")), "Vol 10");
check(ComicSeries.episodeOf("My Comic Vol 10") == 10, "ep10");
check("作品".equals(ComicSeries.baseName("作品 ep5")), "ep5");
check("作品".equals(ComicSeries.baseName("作品 #3")), "#3");
check("作品".equals(ComicSeries.baseName("作品 (4)")), "(4)");
check("作品".equals(ComicSeries.baseName("作品 [5]")), "[5]");
check("作品".equals(ComicSeries.baseName("作品\u30106\u3011")), "bracket6");
check("作品".equals(ComicSeries.baseName("作品（7）")), "（7）");
check("作品".equals(ComicSeries.baseName("作品 - 07")), "- 07");
check("作品".equals(ComicSeries.baseName("作品_08")), "_08");
check("作品".equals(ComicSeries.baseName("作品07")), "glued 07");
check("作品".equals(ComicSeries.baseName("作品（上）")), "（上）");
check(ComicSeries.episodeOf("作品（下）") == 3, "下=3");
// not episodes: years / plain titles stay whole
check("東京 2024".equals(ComicSeries.baseName("東京 2024")), "year kept");
check("無集數的漫畫".equals(ComicSeries.baseName("無集數的漫畫")), "plain kept");
check(ComicSeries.episodeOf("無集數的漫畫") == -1, "no ep");
// episode-only titles have no series name of their own
check(ComicSeries.baseName("第18卷").isEmpty(), "第18卷 base empty");
check(ComicSeries.episodeOf("第18卷") == 18, "第18卷 ep18");
check(ComicSeries.baseName("18卷").isEmpty()
&& ComicSeries.episodeOf("18卷") == 18, "18卷 bare");
check(ComicSeries.baseName("01").isEmpty()
&& ComicSeries.episodeOf("01") == 1, "01 bare number");
check(ComicSeries.baseName("vol.2").isEmpty()
&& ComicSeries.episodeOf("vol.2") == 2, "vol.2 bare");
check("2024".equals(ComicSeries.baseName("2024")), "year not episode");
check("魁男塾".equals(ComicSeries.usableFolderName(" 魁男塾 ")),
"folder name usable");
check(ComicSeries.usableFolderName("Books").isEmpty()
&& ComicSeries.usableFolderName("漫畫").isEmpty()
&& ComicSeries.usableFolderName("").isEmpty()
&& ComicSeries.usableFolderName(null).isEmpty(),
"generic folders not series names");

// ---- grouping + ordering ----
List<BookStore.Book> books = Arrays.asList(
book("進擊的巨人 第10集", "cbz"),
book("進擊的巨人 第2集", "cbz"),
book("進擊的巨人 第1集", "cbz"),
book("海賊王 第1卷", "rar"),
book("海賊王 第2卷", "cbr"),
book("單本漫畫", "cbz"),
book("東京 2024", "cbz"));
List<ComicSeries.Series> series = ComicSeries.group(books);
check(series.size() == 4, "4 series, got " + series.size());
ComicSeries.Series titan = null;
for (ComicSeries.Series s: series)
if (s.name.equals("進擊的巨人")) titan = s;
check(titan!= null && titan.books.size() == 3, "titan 3 eps");
check(titan.books.get(0).title.endsWith("第1集")
&& titan.books.get(1).title.endsWith("第2集")
&& titan.books.get(2).title.endsWith("第10集"),
"episode order 1,2,10 not lexicographic");
check(titan.coverBook() == titan.books.get(0), "cover = first ep");
// single-book series keeps full title
boolean singleOk = false;
for (ComicSeries.Series s: series)
if (s.name.equals("單本漫畫") && s.books.size() == 1)
singleOk = true;
check(singleOk, "single keeps title");
// different bases never merge
check(series.stream().noneMatch(s -> s.books.size() > 3),
"no over-merge");

// ---- episode-only titles group by parent folder (魁男塾) ----
List<BookStore.Book> folderBooks = Arrays.asList(
bookIn("第18卷", "魁男塾"),
bookIn("第02卷", "魁男塾"),
bookIn("第10卷", "魁男塾"),
bookIn("第01卷", "魁男塾"),
bookIn("第1卷", "另一部"),
bookIn("第1卷", ""),          // no folder: stays alone
bookIn("第2卷", "Books"));    // generic folder: stays alone
List<ComicSeries.Series> byFolder = ComicSeries.group(folderBooks);
ComicSeries.Series otoko = null;
for (ComicSeries.Series s: byFolder)
if (s.name.equals("魁男塾")) otoko = s;
check(otoko != null && otoko.books.size() == 4,
"魁男塾 folder series has 4 vols");
check(otoko.books.get(0).title.equals("第01卷")
&& otoko.books.get(1).title.equals("第02卷")
&& otoko.books.get(2).title.equals("第10卷")
&& otoko.books.get(3).title.equals("第18卷"),
"folder series order 1,2,10,18");
check(otoko.coverBook() == otoko.books.get(0),
"folder series cover = first vol");
check(byFolder.size() == 4,
"other folder + no-folder + generic stay separate, got "
+ byFolder.size());
check(byFolder.stream().noneMatch(s -> s.name.equals("Books")),
"no series literally named Books");
// folder-derived merges with title-derived same series
List<ComicSeries.Series> mixed = ComicSeries.group(Arrays.asList(
bookIn("第03卷", "魁男塾"),
book("魁男塾 第04卷", "cbz")));
check(mixed.size() == 1 && mixed.get(0).books.size() == 2
&& mixed.get(0).name.equals("魁男塾"),
"folder + title series merge");

// ---- part+episode titles (Kang's JOJO folder) ----
// Comics/JOJO/第1部01卷.zip etc. showed as separate books:
// the 第X部Y卷 form was not a recognised episode marker.
check(ComicSeries.baseName("第1部01卷").isEmpty()
&& ComicSeries.episodeOf("第1部01卷") == 1, "第1部01卷 bare");
check(ComicSeries.baseName("第3部01卷").isEmpty()
&& ComicSeries.episodeOf("第3部01卷") == 1, "第3部01卷 bare");
check(ComicSeries.baseName("第2部 第03話").isEmpty()
&& ComicSeries.episodeOf("第2部 第03話") == 3, "第2部 第03話");
check(ComicSeries.baseName("第1部-02集").isEmpty(), "第1部-02集");
check("JOJO".equals(ComicSeries.baseName("JOJO 第1部01卷")),
"JOJO 第1部01卷 base");
check(ComicSeries.baseName("第1部").isEmpty()
&& "作品".equals(ComicSeries.baseName("作品 第2部")),
"part-only marker");
// ordering weighs part before episode: 1部02 before 3部01
check(ComicSeries.episodeOrderOf("第1部01卷")
< ComicSeries.episodeOrderOf("第1部02卷")
&& ComicSeries.episodeOrderOf("第1部02卷")
< ComicSeries.episodeOrderOf("第3部01卷"),
"order 第1部01 < 第1部02 < 第3部01");
check(ComicSeries.episodeOrderOf("第2部")
< ComicSeries.episodeOrderOf("第2部01卷"),
"part-only heads its part");
List<ComicSeries.Series> jojo = ComicSeries.group(Arrays.asList(
bookIn("第3部01卷", "JOJO"),
bookIn("第1部02卷", "JOJO"),
bookIn("第1部01卷", "JOJO")));
check(jojo.size() == 1 && jojo.get(0).name.equals("JOJO")
&& jojo.get(0).books.size() == 3,
"JOJO folder series 共3集, got " + jojo.size());
check(jojo.get(0).books.get(0).title.equals("第1部01卷")
&& jojo.get(0).books.get(1).title.equals("第1部02卷")
&& jojo.get(0).books.get(2).title.equals("第3部01卷"),
"JOJO episode order by part then volume");
check(jojo.get(0).coverBook().title.equals("第1部01卷"),
"JOJO cover = 第1部01卷");
// Kang's actual JOJO folder: 3 zip + 2 全彩 cbz. The cbz
// titles carry an edition tail （全彩（94P）) after the
// episode marker; they must still parse and interleave by
// part/volume, and the series must count all 5.
check(ComicSeries.baseName("第1部04卷全彩（90P）").isEmpty()
&& ComicSeries.episodeOf("第1部04卷全彩（90P）") == 4,
"第1部04卷全彩（90P） descriptor tail");
check(ComicSeries.episodeOrderOf("第1部04卷全彩（90P）")
< ComicSeries.episodeOrderOf("第3部01卷")
&& ComicSeries.episodeOrderOf("第3部01卷")
< ComicSeries.episodeOrderOf("第3部02卷全彩（94P）"),
"全彩 cbz order interleaves by part/volume");
List<ComicSeries.Series> jojo5 = ComicSeries.group(Arrays.asList(
bookIn("第3部02卷全彩（94P）", "JOJO"),
bookIn("第1部04卷全彩（90P）", "JOJO"),
bookIn("第3部01卷", "JOJO"),
bookIn("第1部02卷", "JOJO"),
bookIn("第1部01卷", "JOJO")));
check(jojo5.size() == 1 && jojo5.get(0).books.size() == 5,
"JOJO folder 3 zip + 2 cbz = 共5集");
check(jojo5.get(0).books.get(0).title.equals("第1部01卷")
&& jojo5.get(0).books.get(1).title.equals("第1部02卷")
&& jojo5.get(0).books.get(2).title.equals("第1部04卷全彩（90P）")
&& jojo5.get(0).books.get(3).title.equals("第3部01卷")
&& jojo5.get(0).books.get(4).title.equals("第3部02卷全彩（94P）"),
"JOJO 5-volume order 1部01/02/04, 3部01/02");
// no folder / generic folder: never merge on a guess
check(ComicSeries.group(Arrays.asList(
bookIn("第1部01卷", ""), bookIn("第1部02卷", ""))).size() == 2,
"part titles without folder stay separate");
check(ComicSeries.group(Arrays.asList(
bookIn("第1部01卷", "Comics"),
bookIn("第1部02卷", "Comics"))).size() == 2,
"part titles in generic Comics folder stay separate");
// folder-derived merges with title-derived same series
List<ComicSeries.Series> jojoMixed = ComicSeries.group(Arrays.asList(
bookIn("第1部02卷", "JOJO"),
book("JOJO 第1部01卷", "zip")));
check(jojoMixed.size() == 1
&& jojoMixed.get(0).books.size() == 2
&& jojoMixed.get(0).books.get(0).title.equals("JOJO 第1部01卷"),
"JOJO folder + title series merge, order kept");

// ---- folder-first grouping (Kang: same folder = same series) ----
// Subfolder name wins over whatever the file names say.
List<ComicSeries.Series> folderFirst = ComicSeries.group(Arrays.asList(
bookIn("進擊的巨人 第01集", "巨人"),
bookIn("完全不同的檔名 第02集", "巨人"),
bookIn("第03集", "巨人")));
check(folderFirst.size() == 1
&& folderFirst.get(0).name.equals("巨人")
&& folderFirst.get(0).books.size() == 3,
"same subfolder = one series regardless of file names");
// Different subfolders never merge, even with same title base.
check(ComicSeries.group(Arrays.asList(
bookIn("作品 第01集", "甲"),
bookIn("作品 第02集", "乙"))).size() == 2,
"different subfolders stay separate series");
// Loose root files (no recorded folder) group by file name,
// and never into a series named after the root (Comics).
List<ComicSeries.Series> loose = ComicSeries.group(Arrays.asList(
bookIn("海賊王 第01卷", ""),
bookIn("海賊王 第02卷", ""),
bookIn("火影忍者 第01卷", "")));
check(loose.size() == 2
&& loose.stream().noneMatch(s -> s.name.equals("Comics")),
"loose root files group by title, no Comics series");
// A lone book in a subfolder shows the folder (series) name.
List<ComicSeries.Series> lone = ComicSeries.group(Arrays.asList(
bookIn("第1部01卷", "JOJO")));
check(lone.size() == 1 && lone.get(0).name.equals("JOJO"),
"lone folder book shows series folder name");

// ---- shelf classification ----
check(BookFormats.SHELF_COMIC.equals(BookFormats.autoShelf("rar")), "rar comic shelf");
check(BookFormats.SHELF_COMIC.equals(BookFormats.autoShelf("cbr")), "cbr comic shelf");
check(BookFormats.SHELF_COMIC.equals(BookFormats.autoShelf("7z")), "7z comic shelf");
check(BookFormats.SHELF_BOOK.equals(BookFormats.autoShelf("pdf")), "pdf book shelf");
check(BookFormats.SHELF_BOOK.equals(BookFormats.autoShelf("epub")), "epub book shelf");
check(BookFormats.SHELF_COMIC.equals(
BookFormats.shelfOf("pdf", "comic")), "manual comic wins");
check(BookFormats.SHELF_BOOK.equals(
BookFormats.shelfOf("cbz", "book")), "manual book wins");
check(BookFormats.SHELF_COMIC.equals(
BookFormats.shelfOf("cbz", "")), "auto when no manual");
check(BookFormats.SHELF_COMIC.equals(
BookFormats.shelfOf("cbz", "junk")), "junk manual ignored");
// Comic-folder path hint (Kang: MOBI under comic/).
check(BookFormats.SHELF_COMIC.equals(
BookFormats.shelfOf("mobi", "", true)), "comic-folder MOBI comic shelf");
check(BookFormats.SHELF_BOOK.equals(
BookFormats.shelfOf("mobi", "book", true)), "manual book beats comic folder");
check(BookFormats.SHELF_BOOK.equals(
BookFormats.shelfOf("mobi", "", false)), "plain MOBI book shelf");
check(BookFormats.hasComicFolder("primary:comic/伊藤潤二"), "comic ancestor");
check(BookFormats.hasComicFolder("primary:Books/漫畫收藏/系列"), "漫畫 ancestor");
check(BookFormats.hasComicFolder("Comics"), "Comics root");
check(!BookFormats.hasComicFolder("primary:Books/小說"), "no comic ancestor");
check(BookFormats.comicFolderOfFilePath(
"primary:comic/伊藤潤二恐怖漫畫精選 - 第16卷.mobi"), "file under comic/");
check(!BookFormats.comicFolderOfFilePath(
"primary:Books/comic漫畫小說.epub"), "comic in file name only");
System.out.println("ALL PASS");
}
}
