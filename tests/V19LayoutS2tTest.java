import com.kang.watermelonreader.ReaderLayout;
import com.kang.watermelonreader.S2TConverter;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * Pure-JVM tests for v1.9: simplified->traditional conversion
 * (character + phrase level, one-to-many disambiguation), letter/line
 * spacing and margin pagination arithmetic, floating-button clamping
 * (never over the progress bar), drag-vs-tap threshold, and
 * page-number input clamping.
 * Run from project root:
 *   javac -encoding UTF-8 -d /tmp/t \
 *     src/com/kang/watermelonreader/S2TConverter.java \
 *     src/com/kang/watermelonreader/ReaderLayout.java \
 *     tests/V19LayoutS2tTest.java
 *   java -cp /tmp/t V19LayoutS2tTest
 */
public class V19LayoutS2tTest {
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        System.out.println("ok - " + msg);
    }

    public static void main(String[] args) throws Exception {
        // ---- S2T conversion with the real bundled data ----
        S2TConverter s2t;
        try (FileReader r = new FileReader("assets/s2t.txt",
                StandardCharsets.UTF_8)) {
            s2t = S2TConverter.parse(r);
        }
        check(s2t.charCount() > 3000, "char table loaded: " + s2t.charCount());
        check(s2t.phraseCount() > 5000,
                "phrase table loaded: " + s2t.phraseCount());

        check(s2t.convert("简体中文").equals("簡體中文"), "basic chars 简体中文->簡體中文");
        check(s2t.convert("学习汉语").equals("學習漢語"), "学习汉语->學習漢語");
        // One-to-many: 发 = 髮 in 头发 but 發 in 发现/出发
        check(s2t.convert("头发").equals("頭髮"), "头发->頭髮 (phrase)");
        check(s2t.convert("发现").equals("發現"), "发现->發現");
        check(s2t.convert("出发").equals("出發"), "出发->出發");
        // 干 = 乾 in 干杯/干燥 but 幹 in 干部
        check(s2t.convert("干杯").equals("乾杯"), "干杯->乾杯 (phrase)");
        check(s2t.convert("干燥").equals("乾燥"), "干燥->乾燥 (phrase)");
        check(s2t.convert("干部").equals("幹部"), "干部->幹部");
        // 后 stays 后 in 皇后 but becomes 後 in 以后/后面
        check(s2t.convert("皇后").equals("皇后"), "皇后->皇后 (phrase, unchanged)");
        check(s2t.convert("以后").equals("以後"), "以后->以後");
        check(s2t.convert("后面").equals("後面"), "后面->後面");
        // Sentence level + length preservation (progress anchor safe)
        String src = "她把头发扎起来，干杯之后发现皇后在后面等他。";
        String dst = s2t.convert(src);
        check(dst.equals("她把頭髮紮起來，乾杯之後發現皇后在後面等他。"),
                "sentence conversion: " + dst);
        check(dst.length() == src.length(), "conversion preserves length");
        // Already-traditional and non-CJK text pass through unchanged
        check(s2t.convert("繁體中文 ABC 123。").equals("繁體中文 ABC 123。"),
                "traditional/ASCII unchanged");
        check(s2t.convert("").equals("") && s2t.convert(null) == null,
                "empty/null pass through");
        // Image markers used by PDF reflow must survive conversion
        check(s2t.convert("前文\n[[IMG:fig1]]\n后文")
                .equals("前文\n[[IMG:fig1]]\n後文"),
                "[[IMG:]] markers untouched");

        // ---- spacing / margin ranges ----
        check(ReaderLayout.clampLetterSpacingEm(-1f) == 0f
                && ReaderLayout.clampLetterSpacingEm(9f) == 0.50f
                && ReaderLayout.clampLetterSpacingEm(0.2f) == 0.2f,
                "letter spacing clamped 0..0.50em");
        check(ReaderLayout.clampLineSpacing(0.5f) == 1.0f
                && ReaderLayout.clampLineSpacing(9f) == 2.5f
                && ReaderLayout.clampLineSpacing(Float.NaN)
                        == ReaderLayout.LINE_SPACING_DEFAULT,
                "line spacing clamped 1.0..2.5");
        check(ReaderLayout.clampMarginDp(-5) == 0
                && ReaderLayout.clampMarginDp(999) == 128
                && ReaderLayout.clampMarginDp(16) == 16
                && ReaderLayout.clampMarginDp(128) == 128,
                "margins clamped 0..128dp (v1.14 doubled)");
        // v1.18: top/left/right keep 20dp base (20..148);
        // bottom no base (0 = flush, 0..128)
        check(ReaderLayout.effectiveTopMarginDp(0) == 20
                && ReaderLayout.effectiveTopMarginDp(16) == 36
                && ReaderLayout.effectiveTopMarginDp(128) == 148
                && ReaderLayout.effectiveTopMarginDp(-5) == 20
                && ReaderLayout.effectiveTopMarginDp(999) == 148
                && ReaderLayout.effectiveBottomMarginDp(0) == 0
                && ReaderLayout.effectiveBottomMarginDp(16) == 16
                && ReaderLayout.effectiveBottomMarginDp(128) == 128
                && ReaderLayout.effectiveBottomMarginDp(-5) == 0
                && ReaderLayout.effectiveBottomMarginDp(999) == 128
                && ReaderLayout.effectiveSideMarginDp(0) == 20
                && ReaderLayout.effectiveSideMarginDp(16) == 36
                && ReaderLayout.effectiveSideMarginDp(128) == 148,
                "v1.18 margins: top/side 20dp base, bottom as set");
        // Bookmark ribbon (Kang): 16x28dp max, confined to the
        // top/right margin corner, never over body content.
        {
            int[] g = ReaderLayout.bookmarkRibbonDp(36, 36);
            check(g[0] == 16 && g[1] == 28 && g[4] == 4,
                    "ribbon full size at default margins");
            g = ReaderLayout.bookmarkRibbonDp(20, 20);
            check(g[0] == 16 && g[1] == 20 && g[4] == 4
                    && g[3] == 20,
                    "ribbon shrinks to 16x20 at minimum margins");
            boolean confined = true;
            for (int top = 0; top <= 148; top++)
            for (int right = 0; right <= 148; right++) {
                int[] r = ReaderLayout.bookmarkRibbonDp(top, right);
                // Visual ribbon inside corner rectangle:
                // height <= top margin, width+inset <= right margin.
                if (r[1] > top || r[0] + r[4] > right) confined = false;
                if (r[0] > 16 || r[1] > 28) confined = false;
                // Touch rect never below the top margin strip.
                if (r[3] > top) confined = false;
                if (top >= 20 && right >= 20
                        && (r[0] != 16 || r[1] != Math.min(28, top)))
                    confined = false;
            }
            check(confined,
                    "ribbon always within top/right margins (sweep)");
        }
        // v1.18 remainder centring (Kang: vertical, left/right
        // both 0, left blank larger). Columns anchored right left
        // the whole availW % colW remainder on the left; shifting
        // the grid by half of it equalises both visual blanks.
        {
            boolean symmetric = true;
            for (float density : new float[]{1f, 2f, 2.625f, 3f})
            for (int sp = 14; sp <= 40; sp += 2)
            for (float line : new float[]{1.0f, 1.55f, 2.0f, 2.5f})
            for (int viewW : new int[]{720, 900, 1080, 1264, 1600}) {
                float fontPx = sp * density;
                float m = ReaderLayout.effectiveSideMarginDp(0)
                        * density;
                float availW = ReaderLayout.contentExtent(viewW, m, m,
                        fontPx);
                float colW = ReaderLayout.columnWidthPx(fontPx, line);
                int cols = ReaderLayout.columnsPerPage(availW, fontPx,
                        line);
                if (colW > availW) continue; // extreme, offset 0
                float shift = ReaderLayout.centeredGridOffset(availW,
                        colW, cols);
                float leftBlank = m + shift;
                float rightBlank = viewW
                        - (m + shift + cols * colW);
                float remainder = availW - cols * colW;
                if (Math.abs(leftBlank - rightBlank) > 0.01f
                        || shift < 0 || remainder < -0.01f
                        || remainder >= colW + 0.01f)
                    symmetric = false;
            }
            check(symmetric,
                    "vertical column remainder split left/right");
            // Concrete regression shape: remainder is real and was
            // previously all on the left.
            float availW = 1000f, colW = 92.4f;
            int cols = (int) (availW / colW);
            float shift = ReaderLayout.centeredGridOffset(availW,
                    colW, cols);
            check(cols == 10 && shift > 30f
                    && Math.abs(shift * 2
                            - (availW - cols * colW)) < 0.01f,
                    "grid shift is half the remainder: " + shift);
            check(ReaderLayout.centeredGridOffset(50f, 92.4f, 1) == 0f,
                    "cell wider than content: no shift");
        }
        // Reading-axis remainder (vertical chars/column and
        // horizontal lines/page) split top/bottom equally.
        {
            boolean symmetric = true;
            for (float density : new float[]{1f, 3f})
            for (int sp = 14; sp <= 40; sp += 3)
            for (float pitchMult : new float[]{1.18f, 1.55f, 2.5f})
            for (int contentH : new int[]{600, 1200, 1700, 2047}) {
                float fontPx = sp * density;
                float ascent = -0.88f * fontPx;
                float descent = 0.25f * fontPx;
                float box = ReaderLayout.glyphBoxPx(ascent, descent);
                float pitch = fontPx * pitchMult;
                int count = ReaderLayout.countFitting(contentH, pitch,
                        box);
                float offset = ReaderLayout.centeredFitOffset(
                        contentH, pitch, box);
                float occupied = box + (count - 1) * pitch;
                float bottomBlank = contentH - offset - occupied;
                if (Math.abs(offset - bottomBlank) > 0.01f
                        || offset < 0)
                    symmetric = false;
            }
            check(symmetric,
                    "reading-axis remainder split top/bottom");
        }
        // Descent guard only when line box is tighter than 1.25em
        check(ReaderLayout.descentGuardPx(56f, 1.0f) == 14f
                && ReaderLayout.descentGuardPx(56f, 1.25f) == 0f
                && ReaderLayout.descentGuardPx(56f, 1.55f) == 0f,
                "descent guard for tight line spacing (v1.15)");

        // ---- pagination arithmetic does not overflow / degenerate ----
        float font = 56f;
        // Default line spacing reproduces pre-v1.9 metrics
        check(ReaderLayout.lineHeightPx(font, 1.55f) == font * 1.55f,
                "default line height = 1.55em (pre-v1.9)");
        check(Math.abs(ReaderLayout.columnWidthPx(font, 1.55f)
                - font * 1.65f) < 0.01f,
                "default column width = 1.65em (pre-v1.9)");
        // Wider letter spacing -> fewer chars per vertical column
        int perCol0 = ReaderLayout.charsPerColumn(1200, font, 0f);
        int perColWide = ReaderLayout.charsPerColumn(1200, font, 0.5f);
        check(perColWide < perCol0 && perColWide >= 1,
                "letter spacing reduces chars/column " + perCol0
                        + "->" + perColWide);
        // Larger line spacing -> fewer lines and fewer columns
        check(ReaderLayout.linesPerPage(1200, font, 2.5f)
                < ReaderLayout.linesPerPage(1200, font, 1.0f),
                "line spacing reduces lines/page");
        check(ReaderLayout.columnsPerPage(900, font, 2.5f)
                < ReaderLayout.columnsPerPage(900, font, 1.0f),
                "line spacing reduces columns/page (vertical)");
        // Extreme margins still leave a usable, positive content area
        float extent = ReaderLayout.contentExtent(360, 64 * 3, 64 * 3, font);
        check(extent == font, "extreme margins clamp to min extent");
        check(ReaderLayout.contentExtent(1000, 48, 48, font) == 904f,
                "normal margins subtract both sides");
        check(ReaderLayout.charsPerColumn(10, font, 0.5f) == 1
                && ReaderLayout.columnsPerPage(10, font, 2.5f) == 1
                && ReaderLayout.linesPerPage(10, font, 2.5f) == 1,
                "tiny content area still paginates (>=1)");

        // ---- floating button clamping / progress-bar avoidance ----
        // Root 1000x1600, button 120x120, progress bar starts at y=1450
        int[] p = ReaderLayout.clampFloatingButton(
                500, 2000, 120, 120, 1000, 1600, 1450);
        check(p[0] == 500 && p[1] == 1450 - 120,
                "dragged into progress bar -> pushed above it");
        p = ReaderLayout.clampFloatingButton(
                -50, -50, 120, 120, 1000, 1600, 1450);
        check(p[0] == 0 && p[1] == 0, "clamped to top-left");
        p = ReaderLayout.clampFloatingButton(
                5000, 500, 120, 120, 1000, 1600, 1450);
        check(p[0] == 1000 - 120 && p[1] == 500, "clamped to right edge");
        p = ReaderLayout.clampFloatingButton(
                100, 100, 120, 120, 1000, 1600, 0);
        check(p[0] == 100 && p[1] == 100,
                "unknown bar height: position kept");
        p = ReaderLayout.clampFloatingButton(
                100, 100, 2000, 2000, 1000, 1600, 1450);
        check(p[0] == 0 && p[1] == 0, "oversized button clamps to 0,0");
        check(!ReaderLayout.isDrag(3, 4, 24) && ReaderLayout.isDrag(30, 0, 24),
                "drag threshold distinguishes tap vs drag");
        // v1.17 visual-circle clamp: view 120, inset 21 (7dp @3x),
        // root 1000x1600, bar top 1450. Circle flush, never cut.
        p = ReaderLayout.clampFloatingButtonVisual(
                -500, -500, 120, 120, 21, 1000, 1600, 1450);
        check(p[0] == -21 && p[1] == -21,
                "visual circle flush top-left (view at -inset)");
        p = ReaderLayout.clampFloatingButtonVisual(
                5000, 5000, 120, 120, 21, 1000, 1600, 1450);
        check(p[0] == 1000 - 120 + 21 && p[1] == 1450 - 120 + 21,
                "visual circle flush right + progress-bar top");
        // Circle edges at extremes exactly on the boundaries
        check(p[0] + 21 + (120 - 42) == 1000
                && p[1] + 21 + (120 - 42) == 1450,
                "circle right/bottom edges on boundary, not past");
        p = ReaderLayout.clampFloatingButtonVisual(
                500, 500, 120, 120, 21, 1000, 1600, 1450);
        check(p[0] == 500 && p[1] == 500, "visual clamp keeps inside pos");

        // ---- page-number input ----
        check(ReaderLayout.parsePageInput("5", 100) == 5, "page 5");
        check(ReaderLayout.parsePageInput("0", 100) == 1, "page 0 clamps to 1");
        check(ReaderLayout.parsePageInput("-3", 100) == 1, "negative clamps to 1");
        check(ReaderLayout.parsePageInput("9999", 100) == 100,
                "beyond total clamps to total");
        check(ReaderLayout.parsePageInput(" 42 ", 100) == 42, "spaces trimmed");
        check(ReaderLayout.parsePageInput("４２", 100) == 42,
                "full-width digits accepted");
        check(ReaderLayout.parsePageInput("", 100) == -1, "empty rejected");
        check(ReaderLayout.parsePageInput("abc", 100) == -1, "non-numeric rejected");
        check(ReaderLayout.parsePageInput(null, 100) == -1, "null rejected");
        check(ReaderLayout.parsePageInput("99999999999999999999", 100) == 100,
                "huge number clamps, no overflow crash");
        check(ReaderLayout.clampPage(1, 0) == 1, "total 0 treated as 1");

        // Bundled data file carries its licence/source header
        String head = new String(Files.readAllBytes(
                Paths.get("assets/s2t.txt")), StandardCharsets.UTF_8)
                .substring(0, 400);
        check(head.contains("OpenCC") && head.contains("Apache"),
                "s2t.txt header credits OpenCC Apache-2.0");

        // ---- v1.16 glyph-box fit: no clipped last glyph ----
        // Kang regression: vertical, bottom margin setting 0
        // (bottom effective 0dp, flush), fine until a font-size
        // change, then the
        // last glyph of every column was cut. Sweep font sizes
        // (incl. a resize sequence), letter/line spacing, view
        // heights and margins; the last glyph bottom must always
        // stay at or above viewH - marginBottom.
        // Metrics model: ascent -0.88em, descent +0.25em (typical
        // CJK font); also try a taller box -1.0/+0.35em.
        float[][] metricSets = {{-0.88f, 0.25f}, {-1.0f, 0.35f},
                {-0.75f, 0.20f}};
        int combos = 0;
        for (float[] ms : metricSets)
        for (float density : new float[]{1f, 2f, 2.625f, 3f, 3.5f})
        for (int sp = 14; sp <= 40; sp++)
        for (float letter : new float[]{0f, 0.1f, 0.25f, 0.5f})
        for (float line : new float[]{1.0f, 1.25f, 1.55f, 2.0f, 2.5f})
        for (int viewH : new int[]{600, 900, 1200, 1700, 2047, 2560})
        for (int mSet : new int[]{0, 16, 64, 128}) {
            float fontPx = sp * density;
            float ascent = ms[0] * fontPx, descent = ms[1] * fontPx;
            float mT = ReaderLayout.effectiveTopMarginDp(mSet)
                    * density;
            float mB = ReaderLayout.effectiveBottomMarginDp(0)
                    * density;
            float contentH = viewH - mT - mB;
            if (contentH < ReaderLayout.glyphBoxPx(ascent, descent))
                continue;
            int perCol = ReaderLayout.charsPerColumnFit(contentH,
                    fontPx, letter, ascent, descent);
            float vOffset = ReaderLayout.centeredFitOffset(contentH,
                    ReaderLayout.charAdvancePx(fontPx, letter),
                    ReaderLayout.glyphBoxPx(ascent, descent));
            float bottom = ReaderLayout.lastGlyphBottom(mT + vOffset,
                    ascent, descent,
                    ReaderLayout.charAdvancePx(fontPx, letter), perCol);
            if (bottom > viewH - mB + 0.01f)
                throw new AssertionError("vertical clip sp=" + sp
                        + " density=" + density + " letter=" + letter
                        + " viewH=" + viewH + " bottom=" + bottom
                        + " limit=" + (viewH - mB));
            int lines = ReaderLayout.linesPerPageFit(contentH,
                    fontPx, line, ascent, descent);
            float hOffset = ReaderLayout.centeredFitOffset(contentH,
                    ReaderLayout.lineHeightPx(fontPx, line),
                    ReaderLayout.glyphBoxPx(ascent, descent));
            float lBottom = ReaderLayout.lastGlyphBottom(mT + hOffset,
                    ascent, descent,
                    ReaderLayout.lineHeightPx(fontPx, line), lines);
            if (lBottom > viewH - mB + 0.01f)
                throw new AssertionError("horizontal clip sp=" + sp
                        + " line=" + line + " bottom=" + lBottom);
            combos++;
        }
        check(combos > 10000,
                "glyph-box fit sweep, no clip in " + combos + " combos");
        // Font-size change sequence at fixed geometry (the reported
        // trigger): every step repaginates and must fit, and a
        // larger font must not keep the smaller font's count.
        {
            float density = 3f, mT = 20 * density, mB = 0;
            int viewH = 1700;
            int prevPerCol = Integer.MAX_VALUE;
            for (int sp = 14; sp <= 40; sp += 2) {
                float fontPx = sp * density;
                float ascent = -0.88f * fontPx;
                float descent = 0.25f * fontPx;
                int perCol = ReaderLayout.charsPerColumnFit(
                        viewH - mT - mB, fontPx, 0f, ascent, descent);
                float bottom = ReaderLayout.lastGlyphBottom(mT,
                        ascent, descent,
                        ReaderLayout.charAdvancePx(fontPx, 0f), perCol);
                check(bottom <= viewH - mB + 0.01f && perCol >= 1,
                        "resize step sp=" + sp + " perCol=" + perCol
                                + " bottom<=" + (viewH - mB));
                check(perCol <= prevPerCol,
                        "larger font, no more chars/column sp=" + sp);
                prevPerCol = perCol;
            }
        }
        // The old formula really could overshoot (regression proof):
        // contentH exactly k advances -> old count k, last bottom
        // beyond content bottom by descent-(advance-fontPx) > 0.
        {
            float fontPx = 60f, ascent = -0.88f * fontPx;
            float descent = 0.25f * fontPx;
            float adv = ReaderLayout.charAdvancePx(fontPx, 0f);
            float contentH = adv * 20;
            int oldCount = ReaderLayout.charsPerColumn(contentH,
                    fontPx, 0f);
            float oldBottom = 0 + fontPx + (oldCount - 1) * adv
                    + descent; // old baseline: marginTop + fontPx
            int newCount = ReaderLayout.charsPerColumnFit(contentH,
                    fontPx, 0f, ascent, descent);
            float newBottom = ReaderLayout.lastGlyphBottom(0, ascent,
                    descent, adv, newCount);
            check(oldBottom > contentH && newBottom <= contentH,
                    "old formula overshot, fit formula does not ("
                            + oldCount + "->" + newCount + " chars)");
        }

        System.out.println("ALL V19 TESTS PASSED");
    }
}
