package com.kang.watermelonreader;

import java.util.Comparator;
import java.util.List;

/**
 * Bookshelf sort order (Kang): 最近閱讀 / 書名 / 加入時間 / 進度,
 * one persisted choice shared by all three shelves. The comic
 * series level follows the same order; the episode level always
 * stays in episode order (ComicSeries.group). Series aggregate:
 * 最近閱讀 = newest updatedAt in the series, 加入時間 = newest
 * addedAt, 進度 = highest percent. Pure Java, JVM-testable
 * (tests/LibrarySortTest).
 */
public final class LibrarySort {
    private LibrarySort() {}

    public static final int RECENT = 0;
    public static final int TITLE = 1;
    public static final int ADDED = 2;
    public static final int PROGRESS = 3;
    public static final String[] NAMES =
            {"最近閱讀", "書名", "加入時間", "進度"};

    public static int clamp(int mode) {
        return Math.max(RECENT, Math.min(PROGRESS, mode));
    }

    /** When the book joined this device's library. Books added
     *  before addedAt existed carry 0; their last progress
     *  update is the closest available proxy. */
    static long addedKey(BookStore.Book b) {
        return b.addedAt > 0 ? b.addedAt : b.updatedAt;
    }

    public static void sortBooks(List<BookStore.Book> books,
                                 int mode) {
        books.sort(bookComparator(mode));
    }

    static Comparator<BookStore.Book> bookComparator(int mode) {
        return (a, b) -> {
            int c;
            switch (clamp(mode)) {
                case TITLE:
                    c = BookFormats.NATURAL_ORDER.compare(
                            a.title, b.title);
                    break;
                case ADDED:
                    c = Long.compare(addedKey(b), addedKey(a));
                    break;
                case PROGRESS:
                    c = Double.compare(b.percent(), a.percent());
                    break;
                case RECENT:
                default:
                    c = Long.compare(b.updatedAt, a.updatedAt);
                    break;
            }
            if (c != 0) return c;
            // Stable, predictable tie-break for every mode.
            c = BookFormats.NATURAL_ORDER.compare(a.title, b.title);
            if (c != 0) return c;
            return Long.compare(b.updatedAt, a.updatedAt);
        };
    }

    public static void sortSeries(
            List<ComicSeries.Series> series, int mode) {
        series.sort((a, b) -> {
            int c;
            switch (clamp(mode)) {
                case TITLE:
                    c = BookFormats.NATURAL_ORDER.compare(
                            a.name, b.name);
                    break;
                case ADDED:
                    c = Long.compare(maxAdded(b), maxAdded(a));
                    break;
                case PROGRESS:
                    c = Double.compare(maxPercent(b),
                            maxPercent(a));
                    break;
                case RECENT:
                default:
                    c = Long.compare(maxUpdated(b), maxUpdated(a));
                    break;
            }
            if (c != 0) return c;
            return BookFormats.NATURAL_ORDER.compare(a.name, b.name);
        });
    }

    private static long maxUpdated(ComicSeries.Series s) {
        long m = 0;
        for (BookStore.Book b : s.books)
            m = Math.max(m, b.updatedAt);
        return m;
    }

    private static long maxAdded(ComicSeries.Series s) {
        long m = 0;
        for (BookStore.Book b : s.books)
            m = Math.max(m, addedKey(b));
        return m;
    }

    private static double maxPercent(ComicSeries.Series s) {
        double m = 0;
        for (BookStore.Book b : s.books)
            m = Math.max(m, b.percent());
        return m;
    }
}
