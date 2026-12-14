import com.kang.watermelonreader.ReadingStats;
import java.util.*;

/** Reading-stats tests: per-device daily merge (max, no double
 *  count), shelf filter, week/streak/last7, month/quarter/year
 *  periods with distinct-book counts.
 *  Run: javac -encoding UTF-8 -d /tmp/t \
 *  src/com/kang/watermelonreader/BookFormats.java \
 *  src/com/kang/watermelonreader/ReadingStats.java \
 *  tests/ReadingStatsTest.java && java -cp /tmp/t ReadingStatsTest */
public class ReadingStatsTest {
    static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("ok - " + m);
    }
    public static void main(String[] a) {
        List<ReadingStats.Entry> list = new ArrayList<>();
        // Device A reads book X 600s, device B same book 300s,
        // same day: total 900, re-merge must not double.
        list = ReadingStats.addSeconds(list, "devA", "2026-12-14",
                "hashX", "", "書X", "epub", "", 100, 600);
        list = ReadingStats.addSeconds(list, "devB", "2026-12-14",
                "hashX", "", "書X", "epub", "", 100, 300);
        list = ReadingStats.merge(list);
        list = ReadingStats.merge(list);
        check(ReadingStats.totalSeconds(list) == 900,
                "two devices sum, re-merge no double count");
        // Stale copy of A's entry (smaller) loses to max.
        List<ReadingStats.Entry> stale = new ArrayList<>(list);
        ReadingStats.Entry old = list.get(0).copy();
        old.seconds = 100;
        stale.add(old);
        check(ReadingStats.totalSeconds(
                ReadingStats.merge(stale)) == 900,
                "same key keeps max seconds");
        // Comic + manual shelf override.
        list = ReadingStats.addSeconds(list, "devA", "2026-12-14",
                "hashC", "", "漫畫C", "cbz", "", 100, 120);
        list = ReadingStats.addSeconds(list, "devA", "2026-12-13",
                "hashP", "", "PDF漫畫", "pdf", "comic", 100, 60);
        check(ReadingStats.totalSeconds(ReadingStats
                .filterShelf(list, "book")) == 900,
                "book shelf excludes comics");
        check(ReadingStats.totalSeconds(ReadingStats
                .filterShelf(list, "comic")) == 180,
                "comic shelf incl. manual override");
        check(ReadingStats.isComic(list.get(list.size() - 1)),
                "isComic shelf classification");
        // Week / streak / last7 (2026-12-14 is a Monday).
        check(ReadingStats.weekStart("2026-12-14")
                .equals("2026-12-14"), "week starts Monday");
        check(ReadingStats.weekSeconds(list, "2026-12-14") == 1020,
                "week seconds Mon..Sun");
        check(ReadingStats.streakDays(list, "2026-12-14") == 2,
                "streak 2 days");
        check(ReadingStats.streakDays(list, "2026-12-15") == 2,
                "streak survives empty today");
        long[] l7 = ReadingStats.last7Days(list, "2026-12-14");
        check(l7[6] == 1020 && l7[5] == 60, "last7 buckets");
        // Periods: add last month + last year entries.
        list = ReadingStats.addSeconds(list, "devA", "2026-11-20",
                "hashX", "", "書X", "epub", "", 100, 1800);
        list = ReadingStats.addSeconds(list, "devA", "2025-12-01",
                "hashY", "", "書Y", "epub", "", 100, 3600);
        List<ReadingStats.Period> months = ReadingStats.periods(
                list, ReadingStats.PERIOD_MONTH, "2026-12-14");
        check(months.size() == 3
                && months.get(0).label.equals("2026 年 12 月")
                && months.get(0).seconds == 1080
                && months.get(0).books == 3
                && months.get(0).days == 2, "month periods");
        List<ReadingStats.Period> quarters = ReadingStats.periods(
                list, ReadingStats.PERIOD_QUARTER, "2026-12-14");
        check(quarters.get(0).label.equals("2026 年第 4 季")
                && quarters.get(0).seconds == 2880
                && quarters.get(0).books == 3, "quarter periods");
        List<ReadingStats.Period> years = ReadingStats.periods(
                list, ReadingStats.PERIOD_YEAR, "2026-12-14");
        check(years.size() == 2 && years.get(0).seconds == 2880
                && years.get(1).seconds == 3600, "year periods");
        // Per-book totals across devices/days.
        List<ReadingStats.Entry> perBook =
                ReadingStats.perBook(list);
        check(perBook.get(0).title.equals("書Y")
                && perBook.get(0).seconds == 3600
                && perBook.get(1).seconds == 2700,
                "per-book totals sorted");
        check(ReadingStats.formatDuration(45).equals("45 秒")
                && ReadingStats.formatDuration(2700).equals("45 分")
                && ReadingStats.formatDuration(8100)
                        .equals("2 小時 15 分"), "duration format");
        System.out.println("ALL PASS");
    }
}
