package com.kang.watermelonreader;

/**
 * Pure-Java layout arithmetic for v1.9 (unit-testable on the desktop
 * JVM): letter/line spacing and margin ranges, content-area sizing,
 * floating quick-button clamping (never overlapping the bottom
 * progress bar), and page-number input clamping for the
 * double-tap-to-jump dialog.
 */
public final class ReaderLayout {
    private ReaderLayout() {}

    // ---- spacing / margin ranges (settings sliders) ----
    /** Letter spacing in em (fraction of font size); 0 = default. */
    public static final float LETTER_SPACING_MAX_EM = 0.50f;
    /** Line spacing multiplier; 1.55 preserves the pre-v1.9 layout. */
    public static final float LINE_SPACING_MIN = 1.0f;
    public static final float LINE_SPACING_MAX = 2.5f;
    public static final float LINE_SPACING_DEFAULT = 1.55f;
    /** Content margins in dp, each side independent, 0 allowed.
     *  v1.14: max doubled 64 -> 128dp at Kang's request
     *  (even large settings still felt too close to the edge).
     *  v1.15: the setting was an offset from a 20dp base on every
     *  side (bottom margin 0 clipped glyphs).
     *  v1.17 (Kang): top/bottom base removed after the v1.16
     *  glyph-box fix; left/right kept the 20dp base so the
     *  floating button parked at a side edge does not overlap text.
     *  v1.18 (Kang): top margin 0 felt too close to the screen
     *  edge, so the top 20dp base returns. Bottom stays 0-based
     *  (0..128dp, flush above the progress bar, still unclipped);
     *  top/left/right are 20..148dp. */
    public static final int MARGIN_MAX_DP = 128;
    public static final int MARGIN_TOP_BASE_DP = 20;
    public static final int MARGIN_BOTTOM_BASE_DP = 0;
    public static final int MARGIN_SIDE_BASE_DP = 20;
    /** @deprecated v1.18: bases differ by edge; use the named
     *  top/bottom/side constants. Kept as the common 20dp base. */
    public static final int MARGIN_BASE_DP = MARGIN_SIDE_BASE_DP;

    /** Effective inset for a margin setting with the given base. */
    public static int effectiveMarginDp(int settingDp, int baseDp) {
        return Math.max(0, baseDp) + clampMarginDp(settingDp);
    }

    /** Top effective inset: 20dp base + setting (v1.18). */
    public static int effectiveTopMarginDp(int settingDp) {
        return effectiveMarginDp(settingDp, MARGIN_TOP_BASE_DP);
    }

    /** Bottom effective inset: setting as-is, 0 = flush (v1.18). */
    public static int effectiveBottomMarginDp(int settingDp) {
        return effectiveMarginDp(settingDp, MARGIN_BOTTOM_BASE_DP);
    }

    /** Left/right effective inset: 20dp base + setting. */
    public static int effectiveSideMarginDp(int settingDp) {
        return effectiveMarginDp(settingDp, MARGIN_SIDE_BASE_DP);
    }

    /** @deprecated v1.18: top and bottom bases differ. Kept as the
     *  left/right behaviour for compatibility. */
    public static int effectiveMarginDp(int settingDp) {
        return effectiveSideMarginDp(settingDp);
    }

    public static float clampLetterSpacingEm(float em) {
        if (Float.isNaN(em)) return 0f;
        return Math.max(0f, Math.min(LETTER_SPACING_MAX_EM, em));
    }

    public static float clampLineSpacing(float mult) {
        if (Float.isNaN(mult)) return LINE_SPACING_DEFAULT;
        return Math.max(LINE_SPACING_MIN,
                Math.min(LINE_SPACING_MAX, mult));
    }

    public static int clampMarginDp(int dp) {
        return Math.max(0, Math.min(MARGIN_MAX_DP, dp));
    }

    // ---- text metrics derived from the settings ----
    /** Horizontal line height; also drives vertical column pitch. */
    public static float lineHeightPx(float fontPx, float lineSpacing) {
        return fontPx * clampLineSpacing(lineSpacing);
    }

    /** Vertical-mode column width (line spacing acts as column gap;
     *  +0.10 keeps the pre-v1.9 1.65em column at the 1.55 default). */
    public static float columnWidthPx(float fontPx, float lineSpacing) {
        return fontPx * (clampLineSpacing(lineSpacing) + 0.10f);
    }

    /** Vertical-mode per-character advance (letter spacing included). */
    public static float charAdvancePx(float fontPx, float letterEm) {
        return fontPx * 1.18f + fontPx * clampLetterSpacingEm(letterEm);
    }

    /** Extra room below the last baseline for glyph descent when
     *  line spacing is tight: baseline sits fontPx into its line
     *  box, descent reaches ~1.25em, so a 1.0x line box would let
     *  descenders spill past the content area (v1.15).
     *  Kept for compatibility; v1.16 pagination uses the exact
     *  Paint.FontMetrics box below instead of this estimate. */
    public static float descentGuardPx(float fontPx, float lineSpacing) {
        return Math.max(0f, fontPx * 1.25f
                - lineHeightPx(fontPx, lineSpacing));
    }

    // ---- v1.16 exact glyph-box fit (Kang: vertical, bottom margin 0,
    //      last glyph of every column clipped after a font-size change)
    //
    // Root cause in the old arithmetic: charsPerColumn divided the
    // content height by the per-char advance, i.e. it assumed the
    // first glyph starts at the content top and every glyph occupies
    // exactly one advance. Drawing actually puts the first baseline
    // one fontPx below the top margin, so the last glyph's bottom is
    //   marginTop + fontPx + (n-1)*advance + descent
    // which overshoots the content bottom whenever the division
    // remainder is small (font-size changes move the remainder, which
    // is why it appeared only after resizing). The descent guard did
    // not help vertical mode at default line spacing (guard = 0).
    // A second, larger contributor: the reader reserved a fixed
    // 88dp for the bottom bar, but the bar's real height grows when
    // the footer wraps to two lines (longer page count after a font
    // change), and its opaque background then covered the bottom
    // strip of the text view. MainActivity now lays the bar out
    // below the reading area instead of overlaying it.
    //
    // The fit functions below take the real Paint.FontMetrics
    // (ascent < 0 < descent) and guarantee, for any font size,
    // letter/line spacing and margins:
    //   glyphBox + (count-1)*pitch <= contentH
    // with the first baseline at marginTop - ascent, so the last
    // glyph bottom is <= viewHeight - marginBottom. Never clipped.

    /** Full glyph box height from FontMetrics ascent/descent. */
    public static float glyphBoxPx(float ascent, float descent) {
        return Math.max(0f, descent - ascent);
    }

    /** How many glyphs/lines of the given pitch fit in contentH
     *  when the first one needs its whole glyph box. At least 1. */
    public static int countFitting(float contentH, float pitch,
                                   float glyphBox) {
        if (pitch <= 0) return 1;
        if (contentH <= glyphBox) return 1;
        return 1 + (int) ((contentH - glyphBox) / pitch);
    }

    /** Bottom y of the last glyph: first baseline at
     *  marginTop - ascent, then (count-1) pitches, plus descent. */
    public static float lastGlyphBottom(float marginTop, float ascent,
            float descent, float pitch, int count) {
        return marginTop - ascent
                + Math.max(0, count - 1) * pitch + descent;
    }

    /** Vertical chars per column using exact font metrics. */
    public static int charsPerColumnFit(float contentH, float fontPx,
            float letterEm, float ascent, float descent) {
        return countFitting(contentH,
                charAdvancePx(fontPx, letterEm),
                glyphBoxPx(ascent, descent));
    }

    /** Horizontal lines per page using exact font metrics. */
    public static int linesPerPageFit(float contentH, float fontPx,
            float lineSpacing, float ascent, float descent) {
        return countFitting(contentH,
                lineHeightPx(fontPx, lineSpacing),
                glyphBoxPx(ascent, descent));
    }

    /** Usable content extent after margins; never below {@code min}
     *  so extreme margins on a narrow screen cannot make pagination
     *  loop or divide by zero. */
    public static float contentExtent(float total, float marginStart,
                                      float marginEnd, float min) {
        return Math.max(min, total - Math.max(0f, marginStart)
                - Math.max(0f, marginEnd));
    }

    /**
     * v1.18: half the leftover when an integer number of fixed-size
     * grid cells (vertical columns) fits in {@code contentExtent}.
     * Columns were anchored to the right margin, so the whole
     * division remainder accumulated as extra blank space on the
     * left (Kang: left/right both set 0, yet the left blank looked
     * larger). Shifting the grid left by this offset splits the
     * remainder evenly: with equal left/right margins the visual
     * blanks on both sides are equal. Returns 0 when even one cell
     * is wider than the content area (extreme margins).
     */
    public static float centeredGridOffset(float contentExtent,
                                           float cellSize, int count) {
        if (cellSize <= 0 || count <= 0) return 0f;
        return Math.max(0f,
                (contentExtent - cellSize * count) / 2f);
    }

    /**
     * Same remainder split for a glyph-box grid along the reading
     * axis: vertical chars per column and horizontal lines per
     * page. The occupied extent of a full grid is
     * glyphBox + (count-1)*pitch; half the leftover goes before
     * the first glyph/line and half after the last, instead of
     * all of it accumulating at the bottom.
     */
    public static float centeredFitOffset(float contentExtent,
                                          float pitch, float glyphBox) {
        int count = countFitting(contentExtent, pitch, glyphBox);
        float occupied = glyphBox + Math.max(0, count - 1) * pitch;
        return Math.max(0f, (contentExtent - occupied) / 2f);
    }

    public static int charsPerColumn(float contentH, float fontPx,
                                     float letterEm) {
        float adv = charAdvancePx(fontPx, letterEm);
        if (adv <= 0) return 1;
        return Math.max(1, (int) (contentH / adv));
    }

    public static int columnsPerPage(float contentW, float fontPx,
                                     float lineSpacing) {
        float colW = columnWidthPx(fontPx, lineSpacing);
        if (colW <= 0) return 1;
        return Math.max(1, (int) (contentW / colW));
    }

    public static int linesPerPage(float contentH, float fontPx,
                                   float lineSpacing) {
        float lh = lineHeightPx(fontPx, lineSpacing);
        if (lh <= 0) return 1;
        return Math.max(1, (int) (contentH / lh));
    }

    // ---- bookmark ribbon (Kang, 2026-12-13) ----
    /** Desired ribbon size: small, 50% grey (#808080, drawn by
     *  MainActivity), swallowtail notch, flush with the top edge. */
    public static final int BOOKMARK_RIBBON_W_DP = 16;
    public static final int BOOKMARK_RIBBON_H_DP = 28;

    /**
     * Geometry for the current-page bookmark ribbon, in dp:
     * {visualW, visualH, touchW, touchH, rightInset}.
     *
     * The ribbon must NEVER cover body content. Content starts at
     * the effective top margin and ends at (width - effective right
     * margin), so the visual ribbon is confined to the corner
     * rectangle [width-rightMargin, width] x [0, topMargin]:
     * visualW <= right margin, visualH <= top margin, shrinking
     * below the desired 16x28dp when either margin is smaller
     * (top/right effective margins are at least 20dp, so the usual
     * minimum is 16x20dp). rightInset keeps a small gap from the
     * screen edge without pushing the ribbon's left edge into the
     * text area: rightInset <= rightMargin - visualW.
     *
     * The touch rect is wider than the ribbon for an easy tap, but
     * its height never exceeds the top margin, so the extra touch
     * area extends only leftwards along the top margin strip —
     * above the text — and never over body content or the page-turn
     * area below the margin.
     */
    public static int[] bookmarkRibbonDp(int topMarginDp,
            int rightMarginDp) {
        int top = Math.max(0, topMarginDp);
        int right = Math.max(0, rightMarginDp);
        int visualW = Math.min(BOOKMARK_RIBBON_W_DP, right);
        int visualH = Math.min(BOOKMARK_RIBBON_H_DP, top);
        int rightInset = Math.min(4, Math.max(0, right - visualW));
        int touchW = Math.max(visualW + rightInset, 44);
        int touchH = Math.min(44, top);
        return new int[]{visualW, visualH, touchW, touchH, rightInset};
    }

    // ---- floating quick button ----
    /**
     * Clamps the floating button's top-left corner into the reader
     * area, keeping it fully above the progress bar: the button's
     * bottom edge may not pass {@code progressBarTop} (the y where the
     * bottom progress/footer bar starts). Pass progressBarTop <= 0
     * when the bar height is unknown; the whole height is then used.
     * Returns {x, y}.
     */
    public static int[] clampFloatingButton(int x, int y, int btnW,
            int btnH, int rootW, int rootH, int progressBarTop) {
        return clampFloatingButtonVisual(x, y, btnW, btnH, 0,
                rootW, rootH, progressBarTop);
    }

    /**
     * v1.17 (Kang): clamp by the VISUAL circle, not the touch view.
     * The view is larger than the circle by {@code visualInset} on
     * every side (transparent touch margin); the circle itself may
     * go flush with every boundary — left/top edge of the reader,
     * right edge, and the progress bar's top edge at the bottom —
     * but never past it, so the circle is never cut off. The view's
     * top-left may therefore sit at -visualInset, and its bottom may
     * extend visualInset into the bar area (transparent, touch only).
     * Returns {x, y} for the view's top-left corner.
     */
    public static int[] clampFloatingButtonVisual(int x, int y,
            int btnW, int btnH, int visualInset,
            int rootW, int rootH, int progressBarTop) {
        int inset = Math.max(0, visualInset);
        int minX = -inset;
        int maxX = Math.max(minX, rootW - btnW + inset);
        int bottomLimit = progressBarTop > 0
                ? Math.min(progressBarTop, rootH) : rootH;
        int minY = -inset;
        int maxY = Math.max(minY, bottomLimit - btnH + inset);
        return new int[]{
                Math.max(minX, Math.min(x, maxX)),
                Math.max(minY, Math.min(y, maxY))};
    }

    /** True when a drag distance counts as dragging (not a tap). */
    public static boolean isDrag(float dx, float dy, float thresholdPx) {
        return dx * dx + dy * dy > thresholdPx * thresholdPx;
    }

    // ---- page-number input (double-tap footer) ----
    /** Clamps a 1-based requested page into [1, totalPages]. */
    public static int clampPage(int requestedOneBased, int totalPages) {
        int total = Math.max(1, totalPages);
        return Math.max(1, Math.min(requestedOneBased, total));
    }

    /**
     * Parses user page input and clamps it to [1, totalPages].
     * Returns the 1-based page, or -1 for empty/non-numeric input
     * (caller shows a hint and does not jump).
     */
    public static int parsePageInput(String input, int totalPages) {
        if (input == null) return -1;
        String s = input.trim();
        if (s.isEmpty()) return -1;
        try {
            // Accept full-width digits too (some IMEs produce them).
            StringBuilder sb = new StringBuilder(s.length());
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c >= '０' && c <= '９') c = (char) ('0' + c - '０');
                sb.append(c);
            }
            String digits = sb.toString();
            // Absurdly long digit strings clamp instead of overflowing.
            String unsigned = digits.startsWith("-")
                    ? digits.substring(1) : digits;
            if (unsigned.length() > 9
                    && unsigned.chars().allMatch(Character::isDigit))
                return clampPage(digits.startsWith("-") ? 1
                        : Integer.MAX_VALUE, totalPages);
            long v = Long.parseLong(digits);
            if (v > Integer.MAX_VALUE) v = Integer.MAX_VALUE;
            if (v < Integer.MIN_VALUE) v = Integer.MIN_VALUE;
            return clampPage((int) v, totalPages);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
