import com.kang.watermelonreader.ShelfGridBatch;

/** Bookshelf cover-grid batching tests: device profile by
 *  make/model only (never refresh rate — ordinary 60 Hz
 *  phones/tablets are not e-ink, Kang), initial build cap,
 *  visible/build range maths, adaptive batch sizing, and a
 *  scroll simulation proving every row is built exactly
 *  once (no missing or duplicated books) whether scrolling
 *  slowly, flinging to the bottom, or jumping deep for a
 *  restored scroll position.
 *  Run: javac -encoding UTF-8 -d /tmp/t \
 *  src/com/kang/watermelonreader/ShelfGridBatch.java \
 *  tests/ShelfGridBatchTest.java
 *  java -cp /tmp/t ShelfGridBatchTest */
public class ShelfGridBatchTest {
static void check(boolean c, String m) {
if (!c) throw new AssertionError(m);
System.out.println("ok - " + m);
}
static int kind(String mfr, String brand, String model,
        String device, String product, int swDp) {
return ShelfGridBatch.profileFor(mfr, brand, model, device,
        product, swDp).kind;
}

public static void main(String[] a) {
// --- device profile: make/model, never refresh rate ---
check(kind("ONYX", "ONYX", "Palma", "Palma", "Palma", 360)
        == ShelfGridBatch.PROFILE_EINK,
        "Boox Palma (phone-sized) is e-ink small batch");
check(kind("Onyx", "Boox", "Note Air", "NoteAir", "", 600)
        == ShelfGridBatch.PROFILE_EINK,
        "large Boox is e-ink, not tablet");
check(kind("Pubu", "Pubook", "Pubook 2 Pro", "", "", 700)
        == ShelfGridBatch.PROFILE_EINK,
        "Pubook 2 Pro is e-ink despite large screen");
check(kind("", "pubook", "Mobile", "", "", 360)
        == ShelfGridBatch.PROFILE_EINK,
        "Pubook Mobile is e-ink");
check(kind("Xiaomi", "Xiaomi", "Pad 6", "pipa", "pipa", 800)
        == ShelfGridBatch.PROFILE_TABLET,
        "Xiaomi tablet is big batch");
check(kind("samsung", "samsung", "SM-X710", "", "", 800)
        == ShelfGridBatch.PROFILE_TABLET,
        "unknown-make tablet is big batch by size");
check(kind("vivo", "vivo", "V2408A", "", "", 393)
        == ShelfGridBatch.PROFILE_MIDDLE,
        "ordinary phone is middle batch");
check(kind(null, null, null, null, null, 0)
        == ShelfGridBatch.PROFILE_MIDDLE,
        "unrecognised device is middle batch");
check(kind("Google", "google", "Pixel 8", "", "", 412)
        == ShelfGridBatch.PROFILE_MIDDLE,
        "60 Hz-class phone is not judged e-ink");
// Profile ordering: e-ink smallest, tablet biggest.
ShelfGridBatch.Profile eink = ShelfGridBatch.profileByKind(
        ShelfGridBatch.PROFILE_EINK);
ShelfGridBatch.Profile mid = ShelfGridBatch.profileByKind(
        ShelfGridBatch.PROFILE_MIDDLE);
ShelfGridBatch.Profile tab = ShelfGridBatch.profileByKind(
        ShelfGridBatch.PROFILE_TABLET);
check(eink.batchCells < mid.batchCells
        && mid.batchCells < tab.batchCells
        && eink.initialCellCap < tab.initialCellCap,
        "batch sizes ordered e-ink < middle < tablet");
check(tab.preloadScreens >= 1 && eink.preloadScreens >= 1,
        "every profile preloads at least one screen");

// --- row maths ---
check(ShelfGridBatch.totalRows(0, 3) == 0, "no books no rows");
check(ShelfGridBatch.totalRows(600, 3) == 200, "600/3 rows");
check(ShelfGridBatch.totalRows(601, 3) == 201, "601/3 rows");
check(ShelfGridBatch.cellsInRow(200, 601, 3) == 1,
        "last row short");
check(ShelfGridBatch.cellsInRow(201, 601, 3) == 0,
        "past end no cells");
check(ShelfGridBatch.estRowHeightDp(false, 1f) > 180
        && ShelfGridBatch.estRowHeightDp(true, 1f)
        > ShelfGridBatch.estRowHeightDp(false, 1f),
        "select mode row estimate taller (tick line)");
check(ShelfGridBatch.estRowHeightDp(false, 1.3f)
        > ShelfGridBatch.estRowHeightDp(false, 1f),
        "font scale grows row estimate");
check(ShelfGridBatch.visibleRows(1000, 280) == 4,
        "visible rows ceil");
check(ShelfGridBatch.visibleRows(0, 280) == 1,
        "visible rows at least 1");

// --- initial build: visible + preload, capped ---
check(ShelfGridBatch.initialRows(3, 3, 2,
        ShelfGridBatch.PROFILE_EINK, 600) == 6,
        "e-ink phone builds visible+preload rows");
check(ShelfGridBatch.initialRows(5, 5, 6,
        ShelfGridBatch.PROFILE_EINK, 600) == 5,
        "e-ink large screen capped at initial cell cap");
check(ShelfGridBatch.initialRows(4, 4, 6,
        ShelfGridBatch.PROFILE_TABLET, 600) == 8,
        "tablet builds visible+preload rows");
check(ShelfGridBatch.initialRows(4, 4, 6,
        ShelfGridBatch.PROFILE_TABLET, 10) == 2,
        "small shelf builds only its rows");
check(ShelfGridBatch.initialRows(4, 4, 6,
        ShelfGridBatch.PROFILE_TABLET, 0) == 0,
        "empty shelf builds nothing");

// --- visible / build range ---
int[] v = ShelfGridBatch.visibleRowRange(0, 840, 0, 280, 200);
check(v[0] == 0 && v[1] == 2, "top visible rows");
v = ShelfGridBatch.visibleRowRange(0, 840, 1000, 280, 200);
check(v[1] < v[0], "grid below fold: nothing visible");
v = ShelfGridBatch.visibleRowRange(56000 - 840, 840, 0, 280, 200);
check(v[1] == 199, "bottom clamps to last row");
v = ShelfGridBatch.visibleRowRange(999999, 840, 0, 280, 200);
check(v[1] < v[0], "past end: nothing visible");
int[] r = ShelfGridBatch.buildRange(0, 2, 3, 200);
check(r[0] == 0 && r[1] == 5, "build range preload below");
r = ShelfGridBatch.buildRange(197, 199, 3, 200);
check(r[0] == 194 && r[1] == 199,
        "build range preload above at bottom");
r = ShelfGridBatch.buildRange(0, -1, 3, 200);
check(r[1] < r[0], "empty visible builds nothing");

// --- adaptive batch from measured build time ---
check(ShelfGridBatch.adjustBatchCells(48, 100, tab) < 48,
        "slow slice shrinks batch");
check(ShelfGridBatch.adjustBatchCells(48, 10000, tab)
        == tab.minBatchCells, "very slow hits floor");
check(ShelfGridBatch.adjustBatchCells(24, 1, tab) > 24,
        "fast slice grows batch");
check(ShelfGridBatch.adjustBatchCells(96, 0, tab)
        == tab.maxBatchCells, "growth capped at profile max");
check(ShelfGridBatch.adjustBatchCells(24, 16, mid) == 24,
        "on-target slice keeps batch");
int b = mid.batchCells;
for (int i = 0; i < 20; i++)
    b = ShelfGridBatch.adjustBatchCells(b, 200, mid);
check(b == mid.minBatchCells,
        "unrecognised slow device converges to floor");
b = mid.batchCells;
for (int i = 0; i < 20; i++)
    b = ShelfGridBatch.adjustBatchCells(b, 1, mid);
check(b == mid.maxBatchCells,
        "unrecognised fast device converges to cap");

// --- scroll simulation: build-on-demand exactly once ---
// Mirrors MainActivity.ensureCoverRows: visible range from
// scrollY, build range = visible + preload, missing rows
// built in slices of batchCells (visible first).
simulate(600, 3, 280, 840, eink, "e-ink 600 books");
simulate(600, 6, 280, 1120, tab, "tablet 600 books");
simulate(601, 2, 311, 700, eink, "e-ink select-mode rows");
simulate(7, 3, 280, 840, mid, "small shelf");
System.out.println("ALL PASS");
}

static void simulate(int items, int cols, int rowH,
        int viewportH, ShelfGridBatch.Profile p, String name) {
int totalRows = ShelfGridBatch.totalRows(items, cols);
boolean[] built = new boolean[totalRows];
int[] buildCount = new int[totalRows];
int gridTop = 900; // header etc above the grid
int preloadRows = ShelfGridBatch.visibleRows(viewportH, rowH)
        * p.preloadScreens;
// Initial synchronous build.
int init = ShelfGridBatch.initialRows(
        ShelfGridBatch.visibleRows(viewportH, rowH),
        preloadRows, cols, p.kind, items);
for (int row = 0; row < init; row++) {
    built[row] = true;
    buildCount[row]++;
}
check(init < totalRows || items <= p.initialCellCap,
        name + ": first build is only part of the shelf");
// Scroll path: slow steps down, fling to bottom, back to
// top, jump deep (restored position), then step to bottom.
java.util.List<Integer> path = new java.util.ArrayList<>();
int maxY = gridTop + totalRows * rowH - viewportH;
for (int y = 0; y < maxY / 3; y += viewportH / 2) path.add(y);
path.add(maxY);                 // fling straight to bottom
path.add(0);                    // back to top
path.add(maxY * 2 / 3);         // restored deep position
for (int y = maxY * 2 / 3; y <= maxY; y += viewportH / 2)
    path.add(y);
path.add(maxY);
// Finally step through the whole shelf (the part a fling
// skipped stays unbuilt until actually visited).
for (int y = 0; y <= maxY; y += viewportH / 2) path.add(y);
path.add(maxY);
for (int scrollY : path) {
    // Slices until the build range is complete, as the
    // posted continuation does.
    for (int guard = 0; guard < 10000; guard++) {
        int[] vis = ShelfGridBatch.visibleRowRange(scrollY,
                viewportH, gridTop, rowH, totalRows);
        if (vis[1] < vis[0]) break;
        int[] range = ShelfGridBatch.buildRange(vis[0],
                vis[1], preloadRows, totalRows);
        java.util.List<Integer> missing =
                new java.util.ArrayList<>();
        for (int row = vis[0]; row <= range[1]; row++)
            if (!built[row]) missing.add(row);
        for (int row = range[0]; row < vis[0]; row++)
            if (!built[row]) missing.add(row);
        if (missing.isEmpty()) break;
        int builtCells = 0;
        for (int row : missing) {
            int cells = ShelfGridBatch.cellsInRow(
                    row, items, cols);
            if (builtCells > 0
                    && builtCells + cells > p.batchCells)
                break;
            built[row] = true;
            buildCount[row]++;
            builtCells += cells;
        }
        check(builtCells > 0,
                name + ": every slice makes progress");
    }
    // Whatever is on screen must be built by now.
    int[] vis = ShelfGridBatch.visibleRowRange(scrollY,
            viewportH, gridTop, rowH, totalRows);
    for (int row = Math.max(0, vis[0]); row <= vis[1]; row++)
        check(built[row], name + ": visible row " + row
                + " built at scrollY " + scrollY);
}
// After visiting top, middle and bottom and stepping
// through the rest, the whole shelf is built exactly once:
// no missing book, no duplicated row.
for (int row = 0; row < totalRows; row++)
    check(buildCount[row] == 1, name + ": row " + row
            + " built exactly once (was " + buildCount[row]
            + ")");
System.out.println("ok - " + name
        + ": all rows built exactly once");
}
}
