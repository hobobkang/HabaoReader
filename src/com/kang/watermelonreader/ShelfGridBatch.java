package com.kang.watermelonreader;

import java.util.Locale;

/**
 * Bookshelf cover-grid batching policy (Kang, 2026-12-29):
 * build only the visible rows plus one preloaded screen,
 * build more as the user scrolls; covers are queued only
 * for built cells, so an unvisited part of a several-
 * hundred-book shelf costs no cell views and no cover
 * extraction. Pure Java, JVM-tested
 * (tests/ShelfGridBatchTest); MainActivity owns the views.
 *
 * Device profile comes from make/model only (the same
 * Build.MANUFACTURER/BRAND/MODEL string FrontLightController
 * .isBoox() matches): known e-ink readers get small batches,
 * large-screen devices get big batches with preload, and
 * anything unrecognised gets the middle values. Screen
 * refresh rate is deliberately NOT a signal (Kang): plenty
 * of ordinary phones/tablets are 60 Hz, so 60 Hz must never
 * classify a device as e-ink. The batch size is then
 * fine-tuned at runtime from the measured time a batch
 * actually took to build (adjustBatchCells), within the
 * profile bounds, so an unrecognised slow device shrinks
 * its batches and a fast one grows them. No user setting.
 */
public final class ShelfGridBatch {
    private ShelfGridBatch() {}

    public static final int PROFILE_EINK = 0;
    public static final int PROFILE_MIDDLE = 1;
    public static final int PROFILE_TABLET = 2;

    /** Batch policy for one profile. Cells, not rows: the
     *  column count varies with screen width. */
    public static final class Profile {
        public final int kind;
        /** Cells built in one scroll/post slice, initially. */
        public final int batchCells;
        /** Adaptive bounds for batchCells. */
        public final int minBatchCells;
        public final int maxBatchCells;
        /** Cap on the synchronous first build (visible rows
         *  first; the rest of the preload follows in posted
         *  slices so the shelf appears immediately). */
        public final int initialCellCap;
        /** Target milliseconds per slice; measured build
         *  time steers the batch toward this. */
        public final int targetSliceMs;
        /** Screens of rows built beyond the visible range
         *  (above and below). */
        public final int preloadScreens;

        Profile(int kind, int batchCells, int minBatchCells,
                int maxBatchCells, int initialCellCap,
                int targetSliceMs, int preloadScreens) {
            this.kind = kind;
            this.batchCells = batchCells;
            this.minBatchCells = minBatchCells;
            this.maxBatchCells = maxBatchCells;
            this.initialCellCap = initialCellCap;
            this.targetSliceMs = targetSliceMs;
            this.preloadScreens = preloadScreens;
        }
    }

    // E-ink (Pubook / Boox): slow CPU and slow panel refresh,
    // so small slices and a modest synchronous first build;
    // a longer slice budget means fewer layout passes.
    private static final Profile EINK = new Profile(
            PROFILE_EINK, 12, 6, 30, 30, 48, 1);
    // Unrecognised device (most phones): middle values, the
    // adaptive sizing does the rest.
    private static final Profile MIDDLE = new Profile(
            PROFILE_MIDDLE, 24, 12, 60, 36, 16, 1);
    // Tablet: fast scrolling must not run into blank rows,
    // so big batches and a big first build (visible + the
    // preloaded screen) while slices stay frame-sized.
    private static final Profile TABLET = new Profile(
            PROFILE_TABLET, 48, 24, 96, 72, 16, 1);

    /** Known e-ink reader makes (Kang's Pubook/Boox first).
     *  Matched against manufacturer + brand + model + device
     *  + product, lower-cased, like FrontLightController. */
    private static final String[] EINK_MAKES = {
            "onyx", "boox", "pubook", "pubu",
            "meebook", "bigme", "supernote", "remarkable",
            "hyread", "kobo", "kindle", "inkbook", "pocketbook",
    };

    public static boolean isEinkMake(String manufacturer,
            String brand, String model, String device,
            String product) {
        String m = (safe(manufacturer) + " " + safe(brand)
                + " " + safe(model) + " " + safe(device)
                + " " + safe(product)).toLowerCase(Locale.US);
        for (String make : EINK_MAKES)
            if (m.contains(make)) return true;
        return false;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    /**
     * Profile for a device. E-ink make wins over screen size
     * (a large Pubook/Boox is still e-ink; a phone-sized
     * Boox Palma is still e-ink). Otherwise smallest width
     * >= 600dp (the standard Android tablet threshold) is a
     * tablet; everything else, recognised or not, is middle.
     * Refresh rate is never consulted.
     */
    public static Profile profileFor(String manufacturer,
            String brand, String model, String device,
            String product, int smallestWidthDp) {
        if (isEinkMake(manufacturer, brand, model, device,
                product))
            return EINK;
        if (smallestWidthDp >= 600) return TABLET;
        return MIDDLE;
    }

    /** Rows needed for itemCount cells at cols per row. */
    public static int totalRows(int itemCount, int cols) {
        if (itemCount <= 0 || cols <= 0) return 0;
        return (itemCount + cols - 1) / cols;
    }

    /** Cells in one row (the last row may be short). */
    public static int cellsInRow(int row, int itemCount,
            int cols) {
        if (row < 0 || cols <= 0) return 0;
        int start = row * cols;
        if (start >= itemCount) return 0;
        return Math.min(cols, itemCount - start);
    }

    /**
     * Estimated height (dp) of one cover-grid row, used only
     * for the placeholder height of unbuilt rows and for
     * visible-range maths — never to size a built row, whose
     * real height is whatever its cells measure. Mirrors the
     * cell built in MainActivity: 180dp cover, 8dp cell
     * padding, 4dp cell margins, title up to 2 lines at
     * 14sp, meta up to 2 lines at 13sp (label() adds 9dp
     * vertical padding each), plus the 18sp tick line in
     * multi-select mode. Text parts scale with the system
     * font scale. Slight over-estimates are harmless: the
     * preload screen absorbs the drift as rows are built
     * and the total height settles to the real one.
     */
    public static int estRowHeightDp(boolean selectMode,
            float fontScale) {
        float fs = fontScale > 0 ? fontScale : 1f;
        float h = 180 + 8 + 4
                + (36 * fs + 9)    // title, 2 lines
                + (34 * fs + 9);   // meta, 2 lines
        if (selectMode) h += 22 * fs + 9;
        return Math.round(h);
    }

    /** Rows that fit in viewportHeightPx (at least 1). */
    public static int visibleRows(int viewportHeightPx,
            int rowHeightPx) {
        if (rowHeightPx <= 0) return 1;
        return Math.max(1,
                (viewportHeightPx + rowHeightPx - 1)
                        / rowHeightPx);
    }

    /**
     * Rows to build synchronously for the first frame:
     * visible rows plus the preloaded screen below, capped
     * by the profile's initial cell cap and the shelf size.
     * Anything beyond this is built by posted slices.
     */
    public static int initialRows(int visibleRowCount,
            int preloadRowCount, int cols, int profileKind,
            int itemCount) {
        Profile p = profileByKind(profileKind);
        int want = Math.max(1, visibleRowCount)
                + Math.max(0, preloadRowCount);
        int capRows = Math.max(1,
                (p.initialCellCap + cols - 1) / cols);
        return Math.min(Math.min(want, capRows),
                totalRows(itemCount, cols));
    }

    public static Profile profileByKind(int kind) {
        switch (kind) {
            case PROFILE_EINK: return EINK;
            case PROFILE_TABLET: return TABLET;
            default: return MIDDLE;
        }
    }

    /**
     * First/last row intersecting the viewport, in grid-row
     * coordinates. gridTopPx is the grid's top within the
     * scrolled content; rowHeightPx is the estimated row
     * height (built rows may differ slightly — the preload
     * margin absorbs that, and MainActivity re-checks after
     * building). Returns {first, last} inclusive, clamped
     * to the shelf; first > last when the grid is entirely
     * off-screen or the shelf is empty.
     */
    public static int[] visibleRowRange(int scrollY,
            int viewportHeightPx, int gridTopPx,
            int rowHeightPx, int totalRowCount) {
        if (totalRowCount <= 0 || rowHeightPx <= 0
                || viewportHeightPx <= 0)
            return new int[]{0, -1};
        int relTop = scrollY - gridTopPx;
        int relBottom = relTop + viewportHeightPx;
        if (relBottom <= 0) return new int[]{0, -1};
        int first = Math.max(0,
                Math.floorDiv(relTop, rowHeightPx));
        int last = Math.min(totalRowCount - 1,
                Math.floorDiv(relBottom - 1, rowHeightPx));
        if (first > totalRowCount - 1 || last < first)
            return new int[]{0, -1};
        return new int[]{first, last};
    }

    /**
     * Rows that should be built for a visible range: the
     * visible rows plus preloadRowCount rows on each side,
     * clamped to the shelf. An empty visible range (grid
     * off-screen) builds nothing.
     */
    public static int[] buildRange(int firstVisible,
            int lastVisible, int preloadRowCount,
            int totalRowCount) {
        if (totalRowCount <= 0 || lastVisible < firstVisible)
            return new int[]{0, -1};
        int first = Math.max(0,
                firstVisible - Math.max(0, preloadRowCount));
        int last = Math.min(totalRowCount - 1,
                lastVisible + Math.max(0, preloadRowCount));
        return new int[]{first, last};
    }

    /**
     * Fine-tune the slice size from the measured build time
     * of the last slice: much slower than target shrinks it
     * (proportionally, at least by a quarter), much faster
     * grows it by half, near target keeps it. Always within
     * the profile bounds, so a misjudged profile still
     * converges to what the device actually does.
     */
    public static int adjustBatchCells(int current,
            long elapsedMs, Profile p) {
        int cur = Math.max(p.minBatchCells,
                Math.min(p.maxBatchCells, current));
        if (elapsedMs > p.targetSliceMs * 3L / 2) {
            int scaled = (int) (cur * (long) p.targetSliceMs
                    / Math.max(1, elapsedMs));
            int next = Math.min(scaled, cur * 3 / 4);
            return Math.max(p.minBatchCells, next);
        }
        if (elapsedMs * 2 < p.targetSliceMs) {
            int next = cur + Math.max(1, cur / 2);
            return Math.min(p.maxBatchCells, next);
        }
        return cur;
    }
}
