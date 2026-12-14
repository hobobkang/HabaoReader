package com.kang.watermelonreader;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Pure-Java comic spread (two-pages-in-one-image) detection and
 * logical-page mapping. No Android types, so it is JVM-testable.
 *
 * Kang (2026-12-13): a comic image that is clearly two scanned
 * pages side by side should be shown as single pages, otherwise it
 * is far too small on a small e-ink reader. Each spread image
 * becomes two logical pages (halves); page count, progress bar,
 * page jump and progress sync all count logical pages.
 *
 * Detection: a typical single manga page is portrait, w/h about
 * 0.7; a two-page spread is therefore about 1.4. An image counts
 * as a spread only when it is clearly landscape (w/h > 1.2), each
 * half still looks like a plausible single page (half w/h within
 * 0.50..1.00, which rejects wide banners such as 3:1), and — when
 * the book also contains ordinary portrait pages — the half ratio
 * is close to the book's typical single-page ratio (within 20%),
 * which rejects landscape illustrations whose halves would not
 * match the book's pages. Anything ambiguous is left whole; the
 * user can also turn splitting off entirely in settings.
 *
 * Reading order: Japanese manga spreads read right half first
 * (default), configurable to left half first.
 *
 * Progress compatibility: Book.pdfPage/pdfTotal hold logical pages
 * while splitting is on and physical pages while it is off (and in
 * versions before this feature). The stored total tells which
 * basis a stored page uses — it equals either the physical count
 * or the split logical count — so convertStored() can map old
 * progress, and progress synced from a device with the opposite
 * setting, onto the current basis by page identity. A total that
 * matches neither (e.g. rescaled by a sync merge) falls back to
 * preserving the percentage.
 */
public final class ComicSpread {
    /** Half identifiers: whole page, left half, right half. */
    public static final int WHOLE = -1;
    public static final int LEFT = 0;
    public static final int RIGHT = 1;

    /** Clearly landscape: above this w/h an image may be a spread. */
    public static final double MIN_SPREAD_RATIO = 1.2;
    /** Plausible single-page half ratio range. */
    public static final double MIN_HALF_RATIO = 0.50;
    public static final double MAX_HALF_RATIO = 1.00;
    /** Half ratio must be within this fraction of the book's
     *  typical single-page ratio (when known). */
    public static final double REF_TOLERANCE = 0.20;

    private final int physicalCount;
    private final int[] physicalOf; // per logical page
    private final int[] halfOf;     // per logical page

    private ComicSpread(int physicalCount, int[] physicalOf, int[] halfOf) {
        this.physicalCount = physicalCount;
        this.physicalOf = physicalOf;
        this.halfOf = halfOf;
    }

    /**
     * Typical single-page w/h for a book: median ratio of its
     * portrait pages (0.4..1.0). Returns 0 when fewer than three
     * such pages exist (e.g. every page is a spread), meaning the
     * reference check is skipped.
     */
    public static double referenceRatio(int[] widths, int[] heights) {
        List<Double> ratios = new ArrayList<>();
        int n = Math.min(widths.length, heights.length);
        for (int i = 0; i < n; i++) {
            if (widths[i] <= 0 || heights[i] <= 0) continue;
            double r = widths[i] / (double) heights[i];
            if (r >= 0.4 && r <= 1.0) ratios.add(r);
        }
        if (ratios.size() < 3) return 0;
        double[] sorted = new double[ratios.size()];
        for (int i = 0; i < sorted.length; i++) sorted[i] = ratios.get(i);
        Arrays.sort(sorted);
        int mid = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[mid]
                : (sorted[mid - 1] + sorted[mid]) / 2.0;
    }

    /** Is this image clearly a two-page spread? See class doc. */
    public static boolean isSpread(int width, int height, double refRatio) {
        if (width <= 0 || height <= 0) return false;
        double ratio = width / (double) height;
        if (ratio <= MIN_SPREAD_RATIO) return false;
        double half = ratio / 2.0;
        if (half < MIN_HALF_RATIO || half > MAX_HALF_RATIO) return false;
        if (refRatio > 0
                && Math.abs(half - refRatio) > refRatio * REF_TOLERANCE)
            return false;
        return true;
    }

    /** Spread flags for every page of a book. */
    public static boolean[] detect(int[] widths, int[] heights) {
        double ref = referenceRatio(widths, heights);
        int n = Math.min(widths.length, heights.length);
        boolean[] spreads = new boolean[n];
        for (int i = 0; i < n; i++)
            spreads[i] = isSpread(widths[i], heights[i], ref);
        return spreads;
    }

    /** Build the split logical-page map for a book. */
    public static ComicSpread build(boolean[] spreads, boolean rightFirst) {
        List<Integer> phys = new ArrayList<>();
        List<Integer> half = new ArrayList<>();
        for (int i = 0; i < spreads.length; i++) {
            if (spreads[i]) {
                int first = rightFirst ? RIGHT : LEFT;
                phys.add(i); half.add(first);
                phys.add(i); half.add(1 - first);
            } else {
                phys.add(i); half.add(WHOLE);
            }
        }
        int[] p = new int[phys.size()];
        int[] h = new int[half.size()];
        for (int i = 0; i < p.length; i++) { p[i] = phys.get(i); h[i] = half.get(i); }
        return new ComicSpread(spreads.length, p, h);
    }

    public int physicalCount() { return physicalCount; }

    /** Logical page count with splitting on. */
    public int total() { return physicalOf.length; }

    /** Logical page count for the given setting. */
    public int total(boolean splitEnabled) {
        return splitEnabled ? total() : physicalCount;
    }

    public int spreadCount() { return total() - physicalCount; }

    private int clampLogical(int logical) {
        if (physicalOf.length == 0) return 0;
        return Math.max(0, Math.min(physicalOf.length - 1, logical));
    }

    /** Physical image index behind a split logical page. */
    public int physicalOf(int logical) {
        return physicalOf.length == 0 ? 0 : physicalOf[clampLogical(logical)];
    }

    /** WHOLE / LEFT / RIGHT for a split logical page. */
    public int halfOf(int logical) {
        return halfOf.length == 0 ? WHOLE : halfOf[clampLogical(logical)];
    }

    /**
     * Split logical page for a physical image and half. half WHOLE
     * (or a half the image does not have) gives the first logical
     * page of that image in reading order.
     */
    public int logicalOf(int physical, int half) {
        int first = -1;
        for (int i = 0; i < physicalOf.length; i++) {
            if (physicalOf[i] != physical) continue;
            if (first < 0) first = i;
            if (halfOf[i] == half) return i;
        }
        return first < 0 ? clampLogical(physical) : first;
    }

    /**
     * Convert a position between split on/off without losing the
     * page (and half) being read: toggling the setting, or
     * changing the half reading order (pass a map built with the
     * new order as {@code toMap} via convertOrder).
     */
    public int convertToggle(int page, boolean fromEnabled,
                             boolean toEnabled) {
        if (fromEnabled == toEnabled)
            return Math.max(0, Math.min(total(toEnabled) - 1, page));
        if (toEnabled) return logicalOf(page, WHOLE);
        return physicalOf(page);
    }

    /** Same physical page/half under a different half order. */
    public int convertOrder(ComicSpread newOrder, int logical) {
        return newOrder.logicalOf(physicalOf(logical), halfOf(logical));
    }

    /**
     * Map a stored (page, total) progress record onto the current
     * basis. The stored total identifies the basis it was written
     * in: physical count (splitting off / old version) or split
     * logical count (splitting on). See class doc.
     */
    public int convertStored(int storedPage, int storedTotal,
                             boolean splitEnabled) {
        int curTotal = total(splitEnabled);
        if (curTotal <= 0) return 0;
        if (storedTotal <= 0)
            return Math.max(0, Math.min(curTotal - 1, storedPage));
        int page = Math.max(0, Math.min(storedTotal - 1, storedPage));
        if (storedTotal == curTotal) return page;
        int otherTotal = total(!splitEnabled);
        if (storedTotal == otherTotal && otherTotal != curTotal) {
            // Written in the opposite basis: map by page identity.
            // Split-on stored pages land on their physical image;
            // physical stored pages land on that image's first
            // logical page in reading order.
            return splitEnabled ? logicalOf(page, WHOLE)
                    : physicalOf(page);
        }
        // Unknown basis (e.g. a sync merge rescaled the total):
        // preserve the percentage, same rule as ProgressCore.
        int converted = (int) Math.round(
                (page + 1) / (double) storedTotal * curTotal) - 1;
        return Math.max(0, Math.min(curTotal - 1, converted));
    }
}
