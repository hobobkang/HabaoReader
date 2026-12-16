import com.kang.watermelonreader.ProgressCore;

/**
 * Pure-JVM tests for v1.12 progress rules: opening a book must not
 * change its stored position/timestamp; percentages are identical
 * across devices, font sizes and PDF modes.
 * Run: javac -d /tmp/t src/com/kang/watermelonreader/BookFormats.java \
 *        src/com/kang/watermelonreader/ProgressCore.java \
 *        tests/ProgressCoreTest.java && java -cp /tmp/t ProgressCoreTest
 */
public class ProgressCoreTest {
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        System.out.println("ok - " + msg);
    }

    public static void main(String[] args) {
        // EPUB: phone saved 71% (offset 7100/10000). E-ink opens,
        // restores, does not turn a page, closes: no stamp, and the
        // stored offset/updatedAt stay exactly as they were.
        check(!ProgressCore.shouldStamp(false, 7100, 0, 7100, 0),
                "open+close without page turn: no timestamp stamp");
        check(!ProgressCore.shouldStamp(false, 7100, 0, 3600, 0),
                "restored stale copy differing from stored: still no stamp");
        check(ProgressCore.shouldStamp(true, 7100, 0, 7200, 0),
                "actual page turn: stamps");
        check(!ProgressCore.shouldStamp(true, 7100, 0, 7100, 0),
                "jump to same position: no stamp");
        check(!ProgressCore.isRealJump(42, 42)
                && ProgressCore.isRealJump(42, 43),
                "same-page jump is not a progress change");

        // Percentage definition: same offset, any device/font.
        double epub = ProgressCore.percent("epub", false, 7100, 10000, 0, 0);
        check(Math.abs(epub - 0.71) < 1e-9, "EPUB percent = offset/textLen");

        // textLen doubling on another device must not halve percent.
        int rescaled = ProgressCore.rescaleOffset(7100, 10000, 20000);
        check(rescaled == 14200
                && Math.abs(ProgressCore.percent("epub", false,
                        rescaled, 20000, 0, 0) - 0.71) < 1e-9,
                "textLen change rescales offset, percent stays 71%");
        check(ProgressCore.rescaleOffset(7100, 10000, 10050) == 7100,
                "near-equal textLen keeps exact anchor offset");

        // PDF original 72% (page 216/300) <-> reflow offset 72%.
        double pdf = ProgressCore.percent("pdf", false, 3800, 10000, 215, 300);
        check(Math.abs(pdf - 0.72) < 1e-9,
                "PDF original percent ignores stale reflow offset");
        int off = ProgressCore.offsetForFraction(0.72, 10000);
        check(off == 7200, "72% -> reflow offset 7200/10000");
        check(ProgressCore.pageForFraction(0.72, 300) == 215,
                "72% -> original page 215 (216/300)");
        double reflow = ProgressCore.percent("pdf", true, off, 10000, 0, 300);
        check(Math.abs(reflow - 0.72) < 1e-9,
                "PDF reflow percent matches original percent");

        // PDF open without page turn: no stamp either.
        check(!ProgressCore.shouldStamp(false, 7200, 215, 7200, 215),
                "PDF open+close: no stamp");
        check(ProgressCore.shouldStamp(true, 7200, 215, 7200, 216),
                "PDF page turn: stamps");

        // Cover as first page (v2.1): no progress shows cover,
        // any progress jumps straight to the saved position.
        check(ProgressCore.shouldShowCoverPage("epub", false, 0, 0),
                "new EPUB opens on cover");
        check(ProgressCore.shouldShowCoverPage("txt", false, 0, 0),
                "new TXT opens on cover");
        check(ProgressCore.shouldShowCoverPage("pdf", true, 0, 0),
                "new PDF reflow opens on cover");
        check(!ProgressCore.shouldShowCoverPage("epub", false, 7100, 0),
                "EPUB with progress skips cover");
        check(!ProgressCore.shouldShowCoverPage("pdf", true, 0, 215),
                "PDF reflow with original-mode progress skips cover");
        check(!ProgressCore.shouldShowCoverPage("pdf", false, 0, 0),
                "PDF original first page is already the cover");
        check(!ProgressCore.shouldShowCoverPage("cbz", false, 0, 0),
                "comic first page is already the cover");

        System.out.println("ALL TESTS PASSED");
    }
}
