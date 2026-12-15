package com.kang.watermelonreader;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Book-shelf series grouping (Kang: books in the same folder
 * are a series, like comics). Deliberately narrower than
 * ComicSeries: books group ONLY by the folder they were
 * found in (Book.sourceFolder, recorded at scan time and
 * synced, so a cloud-downloaded copy groups the same way).
 * Titles are never used to guess a series — two loose books
 * called 「作品 第1集/第2集」 with no folder information stay
 * separate, and generic container folders (Books/書籍/…)
 * never become a series. A folder holding one book stays a
 * single book on the shelf.
 * Pure Java, JVM-testable (tests/BookSeriesTest). Series
 * objects are ComicSeries.Series so the shelf sort and the
 * two-level library UI are shared with the comic shelf;
 * keys are prefixed "book:" so a book series and a comic
 * series with the same folder name never collide on the
 * 全部 shelf.
 */
public final class BookSeries {
    private BookSeries() {}

    /**
     * Group book-shelf books into folder series. Every book
     * comes back exactly once: in its folder series when the
     * folder holds 2+ of the given books, otherwise as a
     * one-book series named after the book itself. Inside a
     * series, books sort by episode marker first (第1集 <
     * 第2集 < 第10集, 上/中/下), then natural title order
     * (01, 02, …, 10 — never lexicographic).
     */
    public static List<ComicSeries.Series> group(
            List<BookStore.Book> books) {
        Map<String, ComicSeries.Series> byFolder =
                new LinkedHashMap<>();
        List<ComicSeries.Series> out = new ArrayList<>();
        int anonymous = 0;
        for (BookStore.Book b : books) {
            String folder =
                    ComicSeries.usableFolderName(b.sourceFolder);
            if (folder.isEmpty()) {
                out.add(single(b, anonymous++));
                continue;
            }
            String key = "book:" + folder
                    .toLowerCase(Locale.ROOT)
                    .replaceAll("\\s+", " ").trim();
            ComicSeries.Series s = byFolder.get(key);
            if (s == null) {
                s = new ComicSeries.Series();
                s.key = key;
                s.name = folder;
                s.fromFolder = true;
                byFolder.put(key, s);
                out.add(s);
            }
            s.books.add(b);
        }
        for (int i = 0; i < out.size(); i++) {
            ComicSeries.Series s = out.get(i);
            if (s.books.size() == 1) {
                // One book in the folder: not a series, show
                // the book itself under its own title.
                if (s.fromFolder)
                    out.set(i, single(s.books.get(0), anonymous++));
                continue;
            }
            s.books.sort((a, b) -> {
                long ea = ComicSeries.episodeOrderOf(a.title);
                long eb = ComicSeries.episodeOrderOf(b.title);
                if (ea >= 0 && eb >= 0 && ea != eb)
                    return Long.compare(ea, eb);
                if ((ea >= 0) != (eb >= 0))
                    return ea >= 0 ? -1 : 1;
                return BookFormats.NATURAL_ORDER
                        .compare(a.title, b.title);
            });
        }
        return out;
    }

    private static ComicSeries.Series single(
            BookStore.Book b, int anonymous) {
        ComicSeries.Series s = new ComicSeries.Series();
        s.key = "single:" + (!b.id.isEmpty() ? b.id
                : b.title + "|" + b.size + "|" + anonymous);
        s.name = b.title;
        s.books.add(b);
        return s;
    }

    /** Most recently read book of the series (progress > 0),
     *  or null when nothing in it has been started. */
    public static BookStore.Book recentBook(
            ComicSeries.Series s) {
        BookStore.Book best = null;
        for (BookStore.Book b : s.books) {
            if (b.percent() <= 0) continue;
            if (best == null || b.updatedAt > best.updatedAt)
                best = b;
        }
        return best;
    }

    /** Series cover: the book being read most recently, so
     *  the shelf shows where the reader left off; the first
     *  book of the series before anything is started. */
    public static BookStore.Book coverBook(
            ComicSeries.Series s) {
        BookStore.Book recent = recentBook(s);
        if (recent != null) return recent;
        return s.books.isEmpty() ? null : s.books.get(0);
    }
}
