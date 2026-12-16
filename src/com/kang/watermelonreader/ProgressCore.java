package com.kang.watermelonreader;

/**
 * Pure-Java reading-progress rules (v1.12), shared by the library
 * display, the reader footer and the sync merge so every device
 * computes the same percentage from the same stored position, and
 * so merely opening a book can never rewrite its progress.
 *
 * Kang's v1.11 report: phone at 53/71/72%, e-ink opened the three
 * books at 13:04 and they became 37/36/38% with a fresh timestamp,
 * which then outranked the phone in the sync merge. The audit found
 * three paths that let an open/restore change the stored position
 * or its meaning without a user page turn:
 *  1. saveProgress() stamped "now" whenever the in-memory book
 *     differed from the stored (converged) record — opening a stale
 *     duplicate copy, or a pdfPage clamped during restore, counted
 *     as a "change" on close/pause/sync.
 *  2. Opening rewrote textLen from the freshly parsed text while
 *     keeping the old char offset: if this device's extraction
 *     length differed (PDF reflow direction, image markers), the
 *     same offset suddenly meant a different percentage
 *     (71% -> ~36% when the denominator roughly doubles).
 *  3. PDF original (pdfPage/pdfTotal) and PDF reflow
 *     (offset/textLen) percentages were computed from whichever
 *     field the current mode used, with no conversion on mode
 *     switch, and SyncCore.progressFraction ignored the mode
 *     entirely (textLen first even for PDF original).
 */
public final class ProgressCore {
    private ProgressCore() {}

    /**
     * The one percentage definition (v1.12): text formats and PDF
     * reflow use char offset / total chars; PDF original and comics
     * use (page+1) / total pages. Font size, orientation and device
     * never enter into it, so the same stored position shows the
     * same percentage everywhere.
     */
    public static double percent(String format, boolean pdfReflow,
                                 int offset, int textLen,
                                 int pdfPage, int pdfTotal) {
        boolean paged = BookFormats.isComic(format)
                || ("pdf".equals(format) && !pdfReflow);
        if (paged) {
            if (pdfTotal > 0)
                return clamp01((pdfPage + 1) / (double) pdfTotal);
            if (textLen > 0) return clamp01(offset / (double) textLen);
            return 0;
        }
        if (textLen > 0) return clamp01(offset / (double) textLen);
        if (pdfTotal > 0)
            return clamp01((pdfPage + 1) / (double) pdfTotal);
        return 0;
    }

    private static double clamp01(double v) {
        return Math.max(0, Math.min(1.0, v));
    }

    /**
     * Rescale a char offset when the extracted text length changes
     * (different device / reflow direction / parser version), so the
     * percentage — the only thing the user recognises — is preserved
     * instead of the raw offset silently changing meaning. No-op
     * when either length is unknown or they are (nearly) equal: the
     * anchor then still points at the same character.
     */
    public static int rescaleOffset(int offset, int oldLen, int newLen) {
        if (offset <= 0 || oldLen <= 0 || newLen <= 0) return offset;
        if (Math.abs(newLen - oldLen) <= Math.max(16, oldLen / 50))
            return Math.min(offset, newLen);
        long scaled = Math.round(offset * (double) newLen / oldLen);
        return (int) Math.max(0, Math.min(newLen, scaled));
    }

    /** Char offset for a reading fraction (PDF original -> reflow). */
    public static int offsetForFraction(double fraction, int textLen) {
        if (textLen <= 0) return 0;
        return (int) Math.max(0, Math.min(textLen,
                Math.round(clamp01(fraction) * textLen)));
    }

    /** 0-based page for a reading fraction (reflow -> PDF original).
     *  Inverse of (page+1)/total, so 72% of 300 pages is page 215
     *  (displayed 216/300 = 72%), not page 216. */
    public static int pageForFraction(double fraction, int total) {
        if (total <= 0) return 0;
        int page = (int) Math.round(clamp01(fraction) * total) - 1;
        return Math.max(0, Math.min(total - 1, page));
    }

    /**
     * May saveProgress stamp a fresh updatedAt? Only when the user
     * actually turned/jumped a page in this reading session AND the
     * position really changed. Opening, restoring, repaginating,
     * clamping an out-of-range page, closing, pausing and syncing
     * must never stamp: a fresh timestamp on a restored (possibly
     * stale or rescaled) position outranks the other device's real
     * progress in the merge (Kang v1.11, 13:04).
     */
    public static boolean shouldStamp(boolean userMoved,
                                      int storedOffset, int storedPdfPage,
                                      int curOffset, int curPdfPage) {
        return userMoved
                && (storedOffset != curOffset
                || storedPdfPage != curPdfPage);
    }

    /** A jump to the page already shown is not a progress change. */
    public static boolean isRealJump(int currentPage, int targetPage) {
        return currentPage != targetPage;
    }

    /**
     * Cover as first page (v2.1, Kang): opening a book with no
     * reading progress shows its cover first; turning forward
     * enters the text. With progress, opening jumps straight to
     * the saved position and never shows the cover. Paged-image
     * books (PDF original, comics) already open on their first
     * page image, which is the cover, so no extra cover page.
     * Books without a cover simply never display one (the caller
     * hides the cover view when extraction finds none).
     */
    public static boolean shouldShowCoverPage(String format,
                                              boolean pdfReflow,
                                              int offset, int pdfPage) {
        if (BookFormats.isComic(format)) return false;
        if ("pdf".equals(format) && !pdfReflow) return false;
        return offset <= 0 && pdfPage <= 0;
    }
}
