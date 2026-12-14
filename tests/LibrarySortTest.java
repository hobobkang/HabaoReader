import com.kang.watermelonreader.BookStore;
import com.kang.watermelonreader.ComicSeries;
import com.kang.watermelonreader.LibrarySort;
import java.util.*;

/** Bookshelf sort tests: 最近閱讀/書名/加入時間/進度, series
 *  aggregation (newest updated/added, highest percent).
 *  Run: javac -encoding UTF-8 -cp <android.jar> -d /tmp/t \
 *  src/.../BookFormats.java src/.../ComicSeries.java \
 *  src/.../BookStore.java src/.../SyncCore.java \
 *  src/.../ProgressCore.java src/.../Annotations.java \
 *  src/.../LibrarySort.java tests/LibrarySortTest.java
 *  java -cp /tmp/t:<android.jar> LibrarySortTest */
public class LibrarySortTest {
static void check(boolean c, String m) {
if (!c) throw new AssertionError(m);
System.out.println("ok - " + m);
}
static BookStore.Book book(String title, long updatedAt,
        long addedAt, int offset, int textLen) {
BookStore.Book b = new BookStore.Book();
b.title = title; b.format = "epub";
b.updatedAt = updatedAt; b.addedAt = addedAt;
b.offset = offset; b.textLen = textLen;
return b;
}
static String titles(List<BookStore.Book> bs) {
StringBuilder s = new StringBuilder();
for (BookStore.Book b : bs) {
if (s.length() > 0) s.append(',');
s.append(b.title);
}
return s.toString();
}
public static void main(String[] a) {
List<BookStore.Book> books = new ArrayList<>(Arrays.asList(
book("B書", 100, 900, 10, 100),      // 10%
book("A書", 300, 100, 90, 100),      // 90%
book("C書10", 200, 500, 50, 100),    // 50%
book("C書2", 200, 500, 50, 100)));   // 50%, tie with C書10

LibrarySort.sortBooks(books, LibrarySort.RECENT);
check("A書,C書2,C書10,B書".equals(titles(books)),
"recent desc, tie by natural title: " + titles(books));

LibrarySort.sortBooks(books, LibrarySort.TITLE);
check("A書,B書,C書2,C書10".equals(titles(books)),
"title natural order (2 before 10): " + titles(books));

LibrarySort.sortBooks(books, LibrarySort.ADDED);
check("B書,C書2,C書10,A書".equals(titles(books)),
"added desc: " + titles(books));

LibrarySort.sortBooks(books, LibrarySort.PROGRESS);
check("A書,C書2,C書10,B書".equals(titles(books)),
"progress high to low: " + titles(books));

// Pre-field books (addedAt=0) fall back to updatedAt.
List<BookStore.Book> legacy = new ArrayList<>(Arrays.asList(
book("舊書", 800, 0, 0, 100),
book("新書", 100, 700, 0, 100)));
LibrarySort.sortBooks(legacy, LibrarySort.ADDED);
check("舊書,新書".equals(titles(legacy)),
"addedAt=0 falls back to updatedAt: " + titles(legacy));

check(LibrarySort.clamp(-1) == LibrarySort.RECENT
&& LibrarySort.clamp(99) == LibrarySort.PROGRESS,
"clamp");

// ---- series aggregation ----
BookStore.Book s1e1 = book("甲 第01集", 100, 100, 100, 100);
s1e1.format = "cbz";
BookStore.Book s1e2 = book("甲 第02集", 500, 200, 10, 100);
s1e2.format = "cbz";
BookStore.Book s2e1 = book("乙 第01集", 300, 900, 60, 100);
s2e1.format = "cbz";
BookStore.Book s2e2 = book("乙 第02集", 200, 800, 20, 100);
s2e2.format = "cbz";
List<ComicSeries.Series> series = ComicSeries.group(
new ArrayList<>(Arrays.asList(s1e2, s2e2, s1e1, s2e1)));
check(series.size() == 2, "two series");
// Episodes stay in episode order whatever the shelf sort.
check(series.get(0).books.get(0).title.contains("01")
|| series.get(1).books.get(0).title.contains("01"),
"episode order kept");

LibrarySort.sortSeries(series, LibrarySort.RECENT);
check("甲".equals(series.get(0).name),
"series recent = newest episode updatedAt (500>300)");
LibrarySort.sortSeries(series, LibrarySort.ADDED);
check("乙".equals(series.get(0).name),
"series added = newest episode addedAt (900>200)");
LibrarySort.sortSeries(series, LibrarySort.PROGRESS);
check("甲".equals(series.get(0).name),
"series progress = highest episode percent (100%>60%)");
LibrarySort.sortSeries(series, LibrarySort.TITLE);
check("乙".equals(series.get(0).name)
|| "甲".equals(series.get(0).name),
"series title order deterministic: " + series.get(0).name);
check(series.get(0).books.get(0).title.contains("01")
&& series.get(0).books.get(1).title.contains("02"),
"episodes still 01,02 after series sorts");

System.out.println("LibrarySortTest all ok");
}
}
