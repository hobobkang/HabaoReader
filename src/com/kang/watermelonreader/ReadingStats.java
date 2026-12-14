package com.kang.watermelonreader;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Reading statistics (Kang): pure-Java daily aggregates.
 *
 * One entry = one device + one local date + one book, holding
 * that device's accumulated seconds for the day. Only the owning
 * device ever increments its entries, so cross-device merge is
 * "same key -> max seconds" and re-exporting the union in every
 * device's progress file can never double-count. Entries ride in
 * the progress JSON as "stats"; older versions ignore the field.
 * Comic-shelf entries sync even under 漫畫完全不同步
 * (Kang): only the seconds travel across devices, while comic
 * files/progress/bookmarks stay local.
 */
public class ReadingStats {

    /** Idle cap: a page left open longer than this without a
     *  page turn stops counting (Kang: 掛著不看要排除). */
    public static final long IDLE_CAP_MS = 5 * 60 * 1000L;

    public static class Entry {
        public String device = "";
        public String date = "";      // yyyy-MM-dd, device-local
        public String hash = "";
        public String legacyId = "";
        public String title = "";
        public String format = "";
        public String shelf = "";
        public String sourceFolder = "";
        public boolean comicFolder = false;
        public long size = 0;
        public long seconds = 0;

        public String key() {
            return device + "|" + date + "|"
                    + (!hash.isEmpty() ? "h:" + hash
                            : "l:" + legacyId);
        }
        public String bookKey() {
            return !hash.isEmpty() ? "h:" + hash : "l:" + legacyId;
        }
        public Entry copy() {
            Entry e = new Entry();
            e.device = device; e.date = date; e.hash = hash;
            e.legacyId = legacyId; e.title = title;
            e.format = format; e.shelf = shelf;
            e.sourceFolder = sourceFolder;
            e.comicFolder = comicFolder; e.size = size;
            e.seconds = seconds;
            return e;
        }
    }

    public static String dateOf(long millis) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN)
                .format(new java.util.Date(millis));
    }

    /** Merge any number of entry lists: same key keeps the
     *  largest seconds (the owning device's newest total). */
    public static List<Entry> merge(List<Entry> in) {
        Map<String, Entry> byKey = new LinkedHashMap<>();
        if (in != null) for (Entry e : in) {
            if (e == null || e.device.isEmpty()
                    || e.date.isEmpty() || e.seconds <= 0)
                continue;
            Entry cur = byKey.get(e.key());
            if (cur == null || e.seconds > cur.seconds) {
                Entry kept = e.copy();
                if (cur != null) {
                    kept.comicFolder |= cur.comicFolder;
                    if (kept.sourceFolder.isEmpty())
                        kept.sourceFolder = cur.sourceFolder;
                    if (kept.title.isEmpty()) kept.title = cur.title;
                }
                byKey.put(e.key(), kept);
            } else {
                cur.comicFolder |= e.comicFolder;
                if (cur.sourceFolder.isEmpty())
                    cur.sourceFolder = e.sourceFolder;
                if (cur.title.isEmpty()) cur.title = e.title;
            }
        }
        List<Entry> out = new ArrayList<>(byKey.values());
        out.sort((a, b) -> {
            int c = a.date.compareTo(b.date);
            return c != 0 ? c : a.title.compareTo(b.title);
        });
        return out;
    }

    /** Add seconds to this device's entry for today+book. */
    public static List<Entry> addSeconds(List<Entry> in,
            String device, String date, String hash,
            String legacyId, String title, String format,
            String shelf, boolean comicFolder, long size,
            long add) {
        return addSeconds(in, device, date, hash, legacyId,
                title, format, shelf, "", comicFolder, size, add);
    }

    /** As above, also recording the book's source folder so
     *  an episode-only title (Vol.04 / 第04卷) can later be
     *  shown with its series name on every device. */
    public static List<Entry> addSeconds(List<Entry> in,
            String device, String date, String hash,
            String legacyId, String title, String format,
            String shelf, String sourceFolder,
            boolean comicFolder, long size, long add) {
        List<Entry> list = merge(in);
        if (add <= 0) return list;
        Entry probe = new Entry();
        probe.device = device; probe.date = date;
        probe.hash = hash == null ? "" : hash;
        probe.legacyId = legacyId == null ? "" : legacyId;
        for (Entry e : list) {
            if (e.key().equals(probe.key())) {
                e.seconds += add;
                e.comicFolder |= comicFolder;
                if (e.title.isEmpty() && title != null)
                    e.title = title;
                if (sourceFolder != null
                        && !sourceFolder.trim().isEmpty())
                    e.sourceFolder = sourceFolder.trim();
                return merge(list);
            }
        }
        probe.title = title == null ? "" : title;
        probe.format = format == null ? "" : format;
        probe.shelf = shelf == null ? "" : shelf;
        probe.sourceFolder = sourceFolder == null ? ""
                : sourceFolder.trim();
        probe.comicFolder = comicFolder;
        probe.size = size;
        probe.seconds = add;
        list.add(probe);
        return merge(list);
    }

    public static boolean isComic(Entry e) {
        return e != null && BookFormats.SHELF_COMIC.equals(
                BookFormats.shelfOf(e.format, e.shelf,
                        e.comicFolder));
    }

    /** Shelf filter: "" all, "book", "comic" (effective shelf,
     *  manual classification wins via BookFormats.shelfOf). */
    public static List<Entry> filterShelf(List<Entry> list,
                                          String shelf) {
        if (shelf == null || shelf.isEmpty()) return list;
        List<Entry> out = new ArrayList<>();
        for (Entry e : list)
            if (shelf.equals(BookFormats.shelfOf(
                    e.format, e.shelf, e.comicFolder)))
                out.add(e);
        return out;
    }

    // ---------- summaries ----------

    public static long secondsOn(List<Entry> list, String date) {
        long s = 0;
        for (Entry e : list) if (e.date.equals(date)) s += e.seconds;
        return s;
    }

    public static long totalSeconds(List<Entry> list) {
        long s = 0;
        for (Entry e : list) s += e.seconds;
        return s;
    }

    /** Monday of the week containing date (yyyy-MM-dd). */
    public static String weekStart(String date) {
        Calendar c = parse(date);
        int dow = c.get(Calendar.DAY_OF_WEEK); // Sun=1..Sat=7
        int back = (dow + 5) % 7;              // days since Monday
        c.add(Calendar.DAY_OF_MONTH, -back);
        return dateOf(c.getTimeInMillis());
    }

    public static String shiftDays(String date, int days) {
        Calendar c = parse(date);
        c.add(Calendar.DAY_OF_MONTH, days);
        return dateOf(c.getTimeInMillis());
    }

    private static Calendar parse(String date) {
        Calendar c = Calendar.getInstance();
        c.clear();
        String[] p = date.split("-");
        c.set(Integer.parseInt(p[0]), Integer.parseInt(p[1]) - 1,
                Integer.parseInt(p[2]));
        return c;
    }

    public static long weekSeconds(List<Entry> list, String today) {
        String start = weekStart(today);
        String end = shiftDays(start, 6);
        long s = 0;
        for (Entry e : list)
            if (e.date.compareTo(start) >= 0
                    && e.date.compareTo(end) <= 0)
                s += e.seconds;
        return s;
    }

    /** Consecutive days with any reading, ending today (or
     *  yesterday if today has none yet, so the streak does not
     *  look broken every morning). */
    public static int streakDays(List<Entry> list, String today) {
        Set<String> days = new HashSet<>();
        for (Entry e : list) if (e.seconds > 0) days.add(e.date);
        String d = days.contains(today) ? today
                : shiftDays(today, -1);
        int streak = 0;
        while (days.contains(d)) {
            streak++;
            d = shiftDays(d, -1);
        }
        return streak;
    }

    /** Seconds for each of the last 7 days ending today. */
    public static long[] last7Days(List<Entry> list, String today) {
        long[] out = new long[7];
        for (int i = 0; i < 7; i++)
            out[i] = secondsOn(list, shiftDays(today, i - 6));
        return out;
    }

    /** Per-book totals, longest first. */
    public static List<Entry> perBook(List<Entry> list) {
        Map<String, Entry> byBook = new HashMap<>();
        for (Entry e : list) {
            Entry cur = byBook.get(e.bookKey());
            if (cur == null) {
                cur = e.copy();
                cur.device = ""; cur.date = "";
                byBook.put(e.bookKey(), cur);
            } else {
                cur.seconds += e.seconds;
                cur.comicFolder |= e.comicFolder;
                if (cur.title.isEmpty()) cur.title = e.title;
                if (cur.sourceFolder.isEmpty())
                    cur.sourceFolder = e.sourceFolder;
            }
        }
        List<Entry> out = new ArrayList<>(byBook.values());
        out.sort((a, b) -> Long.compare(b.seconds, a.seconds));
        return out;
    }

    /**
     * Complete, identifiable name for the per-book list
     * (Kang: 「Vol.04」 alone means nothing). Comic-shelf
     * entries take their series folder as a prefix whenever
     * the title does not already carry it; book-shelf
     * entries get the prefix when the title is only an
     * episode/volume marker or otherwise needs its series
     * folder to be recognisable. Standalone book titles are
     * shown as-is, so a category folder never pollutes them.
     */
    public static String displayTitle(Entry e) {
        if (e == null) return "未命名書籍";
        String title = e.title == null ? "" : e.title.trim();
        String folder = ComicSeries.usableFolderName(
                e.sourceFolder);
        if (title.isEmpty())
            return folder.isEmpty() ? "未命名書籍" : folder;
        if (folder.isEmpty() || title.contains(folder))
            return title;
        String base = ComicSeries.baseName(title);
        // Folder is just an edition of the named series
        // (進擊的巨人完全版 vs 進擊的巨人 第01集): no prefix.
        if (!base.isEmpty() && (folder.startsWith(base)
                || base.startsWith(folder)))
            return title;
        if (isComic(e) || needsSeriesContext(title))
            return folder + " " + title;
        return title;
    }

    /** Titles that cannot stand alone: episode-only markers,
     *  episode-led titles, and generic volume words. */
    static boolean needsSeriesContext(String title) {
        String t = title.trim();
        if (ComicSeries.baseName(t).isEmpty()) return true;
        if (ComicSeries.episodeOf(t) >= 0) return true;
        String lower = t.toLowerCase(Locale.ROOT);
        if (lower.matches("^(vol(ume)?\\.?|ep(isode)?\\.?|"
                + "chapter|ch\\.?|part|book)\\s*\\d+.*"))
            return true;
        if (t.matches("^第\\s*[0-9一二三四五六七八九十百]+"
                + "\\s*[集卷話回冊册期章部].*"))
            return true;
        return t.matches("^(上|中|下|全|完結|最終)?"
                + "(冊|卷|集|話|回|期|章)(上|中|下)?$");
    }

    // ---------- month / quarter / year periods ----------

    public static final int PERIOD_MONTH = 0;
    public static final int PERIOD_QUARTER = 1;
    public static final int PERIOD_YEAR = 2;

    public static class Period {
        public String label = "";
        public long seconds = 0;
        public int books = 0;   // distinct books read
        public int days = 0;    // days with reading
    }

    static String periodKey(String date, int kind) {
        // date = yyyy-MM-dd
        if (kind == PERIOD_YEAR) return date.substring(0, 4);
        if (kind == PERIOD_MONTH) return date.substring(0, 7);
        int month = Integer.parseInt(date.substring(5, 7));
        return date.substring(0, 4) + "-Q" + ((month - 1) / 3 + 1);
    }

    static String periodLabel(String key, int kind) {
        if (kind == PERIOD_YEAR) return key + " 年";
        if (kind == PERIOD_MONTH)
            return key.substring(0, 4) + " 年 "
                    + Integer.parseInt(key.substring(5, 7)) + " 月";
        return key.substring(0, 4) + " 年第 "
                + key.substring(6) + " 季";
    }

    /** Periods newest first; only periods with reading appear,
     *  but the current period is always present (even at 0) so
     *  switching 月/季/年 never shows an empty page. */
    public static List<Period> periods(List<Entry> list, int kind,
                                       String today) {
        Map<String, Period> byKey = new TreeMap<>();
        Map<String, Set<String>> booksOf = new HashMap<>();
        Map<String, Set<String>> daysOf = new HashMap<>();
        for (Entry e : list) {
            String k = periodKey(e.date, kind);
            Period p = byKey.get(k);
            if (p == null) {
                p = new Period();
                p.label = periodLabel(k, kind);
                byKey.put(k, p);
                booksOf.put(k, new HashSet<>());
                daysOf.put(k, new HashSet<>());
            }
            p.seconds += e.seconds;
            booksOf.get(k).add(e.bookKey());
            daysOf.get(k).add(e.date);
        }
        String cur = periodKey(today, kind);
        if (!byKey.containsKey(cur)) {
            Period p = new Period();
            p.label = periodLabel(cur, kind);
            byKey.put(cur, p);
            booksOf.put(cur, new HashSet<>());
            daysOf.put(cur, new HashSet<>());
        }
        List<String> keys = new ArrayList<>(byKey.keySet());
        Collections.sort(keys, Collections.reverseOrder());
        List<Period> out = new ArrayList<>();
        for (String k : keys) {
            Period p = byKey.get(k);
            p.books = booksOf.get(k).size();
            p.days = daysOf.get(k).size();
            out.add(p);
        }
        return out;
    }

    /** "2 小時 15 分" / "45 分" / "30 秒" / "0 分". */
    public static String formatDuration(long seconds) {
        if (seconds < 60) return seconds + " 秒";
        long min = seconds / 60;
        if (min < 60) return min + " 分";
        long h = min / 60, m = min % 60;
        return m == 0 ? h + " 小時" : h + " 小時 " + m + " 分";
    }
}
