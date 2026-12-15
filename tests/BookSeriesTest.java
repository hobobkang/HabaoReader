import com.kang.watermelonreader.BookSeries;
import com.kang.watermelonreader.BookStore;
import com.kang.watermelonreader.ComicSeries;
import java.util.*;

/** Book-shelf folder-series grouping tests.
 * Run: javac -encoding UTF-8 -cp <android.jar> -d /tmp/t \
 * src/.../BookFormats.java src/.../ComicSeries.java \
 * src/.../BookSeries.java src/.../BookStore.java \
 * src/.../SyncCore.java src/.../ProgressCore.java \
 * src/.../Annotations.java src/.../ReadingStats.java \
 * tests/BookSeriesTest.java
 * java -cp /tmp/t:<android.jar> BookSeriesTest */
public class BookSeriesTest {
    static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("ok - " + m);
    }
    static BookStore.Book book(String title, String folder) {
        BookStore.Book b = new BookStore.Book();
        b.title = title; b.format = "epub";
        b.sourceFolder = folder;
        b.id = title;
        return b;
    }
    static ComicSeries.Series find(
            List<ComicSeries.Series> series, String name) {
        for (ComicSeries.Series s : series)
            if (s.name.equals(name)) return s;
        return null;
    }
    public static void main(String[] a) {
        // Same folder, 2+ books -> one series named by folder,
        // natural/episode order inside.
        List<ComicSeries.Series> s = BookSeries.group(Arrays.asList(
                book("地獄系列3 地獄戰役", "地獄系列"),
                book("地獄系列1 地獄列車", "地獄系列"),
                book("地獄系列10 最終章", "地獄系列"),
                book("地獄系列2 地獄遊戲", "地獄系列")));
        check(s.size() == 1 && s.get(0).books.size() == 4,
                "same folder = one series of 4");
        check(s.get(0).name.equals("地獄系列")
                && s.get(0).key.startsWith("book:"),
                "series name = folder, book: key");
        check(s.get(0).books.get(0).title.startsWith("地獄系列1 ")
                && s.get(0).books.get(1).title.startsWith("地獄系列2")
                && s.get(0).books.get(2).title.startsWith("地獄系列3")
                && s.get(0).books.get(3).title.startsWith("地獄系列10"),
                "natural order 1,2,3,10");

        // Episode markers order the series (第1集/第2集/第10集,
        // 上/中/下), whatever the folder name says.
        List<ComicSeries.Series> ep = BookSeries.group(Arrays.asList(
                book("某小說 第10集", "某小說"),
                book("某小說 第2集", "某小說"),
                book("某小說 第1集", "某小說")));
        check(ep.size() == 1
                && ep.get(0).books.get(0).title.endsWith("第1集")
                && ep.get(0).books.get(1).title.endsWith("第2集")
                && ep.get(0).books.get(2).title.endsWith("第10集"),
                "episode order 1,2,10");
        List<ComicSeries.Series> parts = BookSeries.group(Arrays.asList(
                book("長篇（下）", "長篇"),
                book("長篇（上）", "長篇"),
                book("長篇（中）", "長篇")));
        check(parts.size() == 1
                && parts.get(0).books.get(0).title.contains("上")
                && parts.get(0).books.get(1).title.contains("中")
                && parts.get(0).books.get(2).title.contains("下"),
                "上/中/下 order");

        // Single book in a folder: not a series, own title.
        List<ComicSeries.Series> lone = BookSeries.group(Arrays.asList(
                book("孤本", "某資料夾")));
        check(lone.size() == 1 && lone.get(0).books.size() == 1
                && lone.get(0).name.equals("孤本"),
                "lone folder book stays single");

        // No folder info: never merged, even same title base
        // (cloud copies without sourceFolder stay separate).
        check(BookSeries.group(Arrays.asList(
                book("作品 第1集", ""), book("作品 第2集", "")))
                .size() == 2,
                "no folder: title lookalikes stay separate");
        // Generic container folders never become a series.
        check(BookSeries.group(Arrays.asList(
                book("甲書", "Books"), book("乙書", "Books"),
                book("丙書", "書籍"), book("丁書", "書籍")))
                .size() == 4,
                "generic folders do not merge");
        // Different folders never merge, even same titles.
        check(BookSeries.group(Arrays.asList(
                book("作品 第1集", "甲系列"),
                book("作品 第2集", "乙系列"))).size() == 2,
                "different folders stay separate");
        // Folder name case/space variants are one series.
        check(BookSeries.group(Arrays.asList(
                book("A 1", "My Series"), book("A 2", "my series")))
                .size() == 1,
                "folder case variants merge");

        // Mixed shelf: series + singles, every book exactly once.
        List<BookStore.Book> mixed = Arrays.asList(
                book("系列一 第1集", "系列一"),
                book("系列一 第2集", "系列一"),
                book("散書甲", ""),
                book("散書乙", "Books"),
                book("系列二 第1集", "系列二"),
                book("系列二 第2集", "系列二"),
                book("系列二 第3集", "系列二"));
        List<ComicSeries.Series> m = BookSeries.group(mixed);
        int total = 0;
        for (ComicSeries.Series x : m) total += x.books.size();
        check(m.size() == 4 && total == mixed.size(),
                "mixed: 2 series + 2 singles, all books once");
        check(find(m, "系列一") != null
                && find(m, "系列一").books.size() == 2
                && find(m, "系列二") != null
                && find(m, "系列二").books.size() == 3,
                "mixed series sizes");

        // Cover/recent: most recently read book wins; before
        // anything is read, the first book of the series.
        BookStore.Book b1 = book("系列 第1集", "系列");
        BookStore.Book b2 = book("系列 第2集", "系列");
        BookStore.Book b3 = book("系列 第3集", "系列");
        ComicSeries.Series ser = BookSeries.group(
                Arrays.asList(b1, b2, b3)).get(0);
        check(BookSeries.recentBook(ser) == null
                && BookSeries.coverBook(ser) == b1,
                "unread series cover = first book");
        b2.format = "epub"; b2.textLen = 1000; b2.offset = 500;
        b2.updatedAt = 2000;
        b3.textLen = 1000; b3.offset = 100; b3.updatedAt = 1000;
        check(BookSeries.recentBook(ser) == b2
                && BookSeries.coverBook(ser) == b2,
                "cover = most recently read book");

        // Comic grouping is untouched by book grouping: the
        // same folder name on both shelves yields distinct
        // keys, and ComicSeries still groups by title.
        List<ComicSeries.Series> comic = ComicSeries.group(Arrays.asList(
                book("同名 第1集", "同名"), book("同名 第2集", "同名")));
        List<ComicSeries.Series> bookS = BookSeries.group(Arrays.asList(
                book("同名 第1集", "同名"), book("同名 第2集", "同名")));
        check(!comic.get(0).key.equals(bookS.get(0).key),
                "book/comic same-name series keys differ");
        System.out.println("ALL PASS");
    }
}
