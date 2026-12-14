import com.kang.watermelonreader.ComicSpread;

/** JVM tests for comic spread detection + logical page mapping.
 *  javac -encoding UTF-8 -d /tmp/t src/com/kang/watermelonreader/ComicSpread.java tests/ComicSpreadTest.java
 *  java -cp /tmp/t ComicSpreadTest */
public class ComicSpreadTest {
    static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("ok - " + m);
    }

    public static void main(String[] args) {
        // --- detection ---
        // Typical single page 700x1000 (0.7); spread 1400x1000 (1.4).
        check(ComicSpread.isSpread(1400, 1000, 0.7), "1.4 spread detected");
        check(ComicSpread.isSpread(1400, 1000, 0), "1.4 spread, no reference");
        check(!ComicSpread.isSpread(700, 1000, 0.7), "portrait single not split");
        check(!ComicSpread.isSpread(1000, 1000, 0.7), "square not split");
        check(!ComicSpread.isSpread(1200, 1000, 0.7), "ratio exactly 1.2 not split");
        check(ComicSpread.isSpread(1260, 1000, 0.7),
                "1.26 with half 0.63 near ref 0.7 split");
        check(!ComicSpread.isSpread(3000, 1000, 0.7),
                "3:1 banner not split (half 1.5 implausible)");
        check(!ComicSpread.isSpread(1920, 1080, 0.7),
                "16:9 illustration not split when book pages are 0.7");
        check(ComicSpread.isSpread(1920, 1080, 0),
                "16:9 with no reference pages splits (user can turn off)");
        check(!ComicSpread.isSpread(0, 1000, 0.7), "unknown size not split");
        check(!ComicSpread.isSpread(1400, 0, 0.7), "unknown height not split");

        // Reference ratio = median portrait ratio; spreads excluded.
        int[] w = {700, 710, 690, 1400, 1400, 705};
        int[] h = {1000, 1000, 1000, 1000, 1000, 1000};
        double ref = ComicSpread.referenceRatio(w, h);
        check(Math.abs(ref - 0.7025) < 0.01, "reference ratio median ~0.70");
        boolean[] spreads = ComicSpread.detect(w, h);
        check(!spreads[0] && spreads[3] && spreads[4] && !spreads[5],
                "detect flags only the two spreads");
        check(ComicSpread.referenceRatio(new int[]{1400, 1400},
                new int[]{1000, 1000}) == 0,
                "all-spread book has no reference");

        // --- logical mapping, right half first (manga default) ---
        // Pages: [single, spread, single, spread] -> 6 logical.
        ComicSpread map = ComicSpread.build(
                new boolean[]{false, true, false, true}, true);
        check(map.physicalCount() == 4 && map.total() == 6
                && map.spreadCount() == 2, "totals: 4 physical, 6 logical");
        check(map.total(false) == 4 && map.total(true) == 6,
                "total by setting");
        check(map.physicalOf(0) == 0 && map.halfOf(0) == ComicSpread.WHOLE,
                "logical 0 = physical 0 whole");
        check(map.physicalOf(1) == 1 && map.halfOf(1) == ComicSpread.RIGHT,
                "logical 1 = spread right half first");
        check(map.physicalOf(2) == 1 && map.halfOf(2) == ComicSpread.LEFT,
                "logical 2 = spread left half second");
        check(map.physicalOf(3) == 2 && map.halfOf(3) == ComicSpread.WHOLE,
                "logical 3 = physical 2 whole");
        check(map.physicalOf(4) == 3 && map.halfOf(4) == ComicSpread.RIGHT,
                "logical 4 = second spread right half");
        check(map.logicalOf(1, ComicSpread.LEFT) == 2, "logicalOf left half");
        check(map.logicalOf(1, ComicSpread.WHOLE) == 1,
                "logicalOf whole -> first half in reading order");
        check(map.logicalOf(2, ComicSpread.RIGHT) == 3,
                "logicalOf half of single -> the page itself");

        // Left half first.
        ComicSpread leftFirst = ComicSpread.build(
                new boolean[]{false, true, false, true}, false);
        check(leftFirst.halfOf(1) == ComicSpread.LEFT
                && leftFirst.halfOf(2) == ComicSpread.RIGHT,
                "left-first order");
        check(map.convertOrder(leftFirst, 1) == 2
                && map.convertOrder(leftFirst, 2) == 1
                && map.convertOrder(leftFirst, 3) == 3,
                "order change keeps same physical half");

        // --- toggling keeps the page being read ---
        check(map.convertToggle(2, false, true) == 3,
                "off->on: physical 2 -> logical 3");
        check(map.convertToggle(1, false, true) == 1,
                "off->on: spread physical -> its first half");
        check(map.convertToggle(2, true, false) == 1,
                "on->off: left half -> its physical spread");
        check(map.convertToggle(5, true, false) == 3,
                "on->off: last half -> last physical");
        check(map.convertToggle(4, true, true) == 4, "same setting no-op");

        // --- stored progress compatibility ---
        // Old version / splitting off: page 2 of 4 physical.
        check(map.convertStored(2, 4, true) == 3,
                "old physical progress -> logical");
        check(map.convertStored(1, 4, true) == 1,
                "old progress on a spread -> first half");
        // Splitting on already: page 4 of 6 logical stays.
        check(map.convertStored(4, 6, true) == 4,
                "logical progress unchanged when on");
        // Synced from a split-on device, this device off:
        // logical 4 (spread right half) -> physical 3.
        check(map.convertStored(4, 6, false) == 3,
                "logical progress -> physical when off");
        check(map.convertStored(2, 4, false) == 2,
                "physical progress unchanged when off");
        // Unknown total (sync-merge rescale): preserve percentage.
        // 50% of 100 -> page 2 of 6 (3/6 = 50%).
        check(map.convertStored(49, 100, true) == 2,
                "unknown total preserves percentage");
        check(map.convertStored(0, 0, true) == 0, "new book page 0");
        check(map.convertStored(99, 6, true) == 5, "out of range clamped");
        // No spreads: bases coincide, nothing moves.
        ComicSpread plain = ComicSpread.build(
                new boolean[]{false, false, false}, true);
        check(plain.total() == 3 && plain.convertStored(1, 3, true) == 1
                && plain.convertStored(1, 3, false) == 1,
                "no-spread book unaffected");

        System.out.println("ALL PASS");
    }
}
