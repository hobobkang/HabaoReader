package com.kang.watermelonreader;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java PDF text reassembly from glyph positions (no Android / PdfBox deps,
 * so it can be unit-tested on a desktop JVM).
 *
 * Why this exists: PDFTextStripper.setSortByPosition(true) assumes horizontal
 * left-to-right text. A vertically-typeset Chinese book (columns right-to-left,
 * characters top-to-bottom) gets read row-by-row and comes out scrambled.
 * OCR-produced PDFs (e.g. ABBYY FineReader) place every glyph individually
 * with dir=0 even for vertical text, so direction cannot be trusted from the
 * glyph direction flag alone; we detect it geometrically instead:
 * in vertical text the tight neighbour direction is downwards (character
 * advance ~1.1x font size, column pitch ~1.7-2x), in horizontal text the
 * tight neighbour direction is rightwards (advance ~1x, line pitch ~1.6x).
 *
 * Coordinates: page space, x rightwards, y downwards (PdfBox getX()/getY()).
 */
public class PdfReflow {

    public enum Direction { AUTO, VERTICAL, HORIZONTAL }

    public static class Glyph {
        public final String text;
        public final float x, y, w, h, size, dir;
        public Glyph(String text, float x, float y, float w, float h, float size, float dir) {
            this.text = text; this.x = x; this.y = y;
            this.w = w; this.h = h; this.size = size; this.dir = dir;
        }
        float cx() { return x + w / 2f; }
    }

    /** A raster image placed on a page, in display coordinates
     *  (x rightwards, y downwards from the top-left, points). */
    public static class Image {
        public final String id;        // stable marker id, e.g. "p3_0"
        public final int page;         // 1-based
        public final float x, y, w, h; // placed size on the page, points
        public final int pixelW, pixelH;
        public final String fingerprint; // for cross-page duplicate detection
        public Image(String id, int page, float x, float y, float w, float h,
                int pixelW, int pixelH, String fingerprint) {
            this.id = id; this.page = page;
            this.x = x; this.y = y; this.w = w; this.h = h;
            this.pixelW = pixelW; this.pixelH = pixelH;
            this.fingerprint = fingerprint == null ? "" : fingerprint;
        }
        float cx() { return x + w / 2f; }
        float cy() { return y + h / 2f; }
    }

    // Image filtering thresholds (v1.3). A scanned book has one full-page
    // background image per page; keeping those would flood the reflow with
    // page scans, so anything covering most of the page is skipped.
    /** Skip images covering at least this fraction of the page area. */
    public static final float FULL_PAGE_AREA_RATIO = 0.80f;
    /** Skip images whose width or height is below this fraction of the page. */
    public static final float MIN_IMAGE_SIZE_RATIO = 0.03f;

    /** Marker line embedded in the reflow text where an image belongs. */
    public static String imageMarker(String id) { return "[[IMG:" + id + "]]"; }

    public static class Page {
        public final int number;          // 1-based
        public final float width, height; // points, 0 if unknown
        public final List<Glyph> glyphs = new ArrayList<>();
        public final List<Image> images = new ArrayList<>();
        public Page(int number, float width, float height) {
            this.number = number; this.width = width; this.height = height;
        }
    }

    public static class Result {
        public String text = "";
        public boolean vertical = false;  // detected (or forced) direction
        public int glyphCount = 0;
        public final List<Image> keptImages = new ArrayList<>();
        public int imagesSkippedFullPage = 0;
        public int imagesSkippedSmall = 0;
        public int imagesSkippedDuplicate = 0;
        /** 1-based PDF page -> char offset of its separator in
         *  text (TOC outline mapping for reflow mode). */
        public final java.util.Map<Integer, Integer> pageOffsets =
                new java.util.LinkedHashMap<>();
        /** PDF outline (bookmarks) with pdfPage set; offset is
         *  filled from pageOffsets by the caller. */
        public List<Annotations.TocEntry> outline = new ArrayList<>();
    }

    // ------------------------------------------------------------------ API

    public static Result assembleDocument(List<Page> pages, Direction mode) {
        Result r = new Result();
        List<Page> cleaned = removeHeadersFooters(pages);
        // removeHeadersFooters copies pages; carry the images over.
        for (int i = 0; i < pages.size() && i < cleaned.size(); i++)
            cleaned.get(i).images.addAll(pages.get(i).images);
        int total = pages.size();
        StringBuilder sb = new StringBuilder();
        int vertGlyphs = 0, horizGlyphs = 0;
        java.util.Set<String> seenFingerprints = new java.util.HashSet<>();
        for (Page p : cleaned) {
            List<Glyph> gs = usable(p.glyphs);
            r.glyphCount += gs.size();
            boolean vert = mode == Direction.VERTICAL
                    || (mode == Direction.AUTO && detectVertical(gs));
            if (vert) vertGlyphs += gs.size(); else horizGlyphs += gs.size();
            List<Image> kept = filterImages(p, seenFingerprints, r);
            r.keptImages.addAll(kept);
            String pageText = assemblePageWithImages(gs, vert, kept);
            r.pageOffsets.put(p.number, sb.length() + 2);
            sb.append("\n\n—— 第 ").append(p.number).append(" / ").append(total)
              .append(" 頁 ——\n\n");
            if (!pageText.isEmpty()) sb.append(pageText).append("\n");
        }
        r.vertical = vertGlyphs >= horizGlyphs && vertGlyphs > 0;
        r.text = sb.toString();
        return r;
    }

    /**
     * Drops full-page scan backgrounds, tiny decorations and images already
     * seen on earlier pages (logos / running-head art). Kept images retain
     * their placed position for reading-order insertion.
     */
    static List<Image> filterImages(Page p, java.util.Set<String> seen, Result r) {
        List<Image> kept = new ArrayList<>();
        float pageArea = p.width * p.height;
        for (Image img : p.images) {
            if (img.w <= 0 || img.h <= 0) { r.imagesSkippedSmall++; continue; }
            if (pageArea > 0 && (img.w * img.h >= pageArea * FULL_PAGE_AREA_RATIO
                    || (img.w >= p.width * 0.95f && img.h >= p.height * 0.95f))) {
                r.imagesSkippedFullPage++;
                continue;
            }
            if (p.width > 0 && (img.w < p.width * MIN_IMAGE_SIZE_RATIO
                    || img.h < p.height * MIN_IMAGE_SIZE_RATIO)) {
                r.imagesSkippedSmall++;
                continue;
            }
            if (!img.fingerprint.isEmpty() && !seen.add(img.fingerprint)) {
                r.imagesSkippedDuplicate++;
                continue;
            }
            kept.add(img);
        }
        return kept;
    }

    /** Geometric direction detection for one page of glyphs. */
    public static boolean detectVertical(List<Glyph> glyphs) {
        List<Glyph> gs = usable(glyphs);
        if (gs.size() < 8) return false;
        // True vertical writing-mode PDFs mark most glyphs dir 90/270.
        int dirVert = 0;
        for (Glyph g : gs) if (isVerticalDir(g.dir)) dirVert++;
        if (dirVert > gs.size() * 0.6) return true;
        // Otherwise (incl. OCR PDFs where every glyph is dir=0) use geometry:
        // count glyphs whose tight neighbour is below vs to the right.
        float unit = unitOf(gs);
        int stride = gs.size() > 900 ? gs.size() / 900 + 1 : 1;
        int downVotes = 0, rightVotes = 0;
        for (int i = 0; i < gs.size(); i += stride) {
            Glyph a = gs.get(i);
            float bestRight = Float.MAX_VALUE, bestDown = Float.MAX_VALUE;
            for (int j = 0; j < gs.size(); j++) {
                if (j == i) continue;
                Glyph b = gs.get(j);
                float dx = b.x - a.x, dy = b.y - a.y;
                if (dx > unit * 0.25f && dx < unit * 1.7f && Math.abs(dy) < unit * 0.45f)
                    bestRight = Math.min(bestRight, dx);
                if (dy > unit * 0.45f && dy < unit * 1.7f && Math.abs(dx) < unit * 0.45f)
                    bestDown = Math.min(bestDown, dy);
            }
            boolean hasR = bestRight != Float.MAX_VALUE;
            boolean hasD = bestDown != Float.MAX_VALUE;
            if (hasD && (!hasR || bestDown < bestRight * 0.92f)) downVotes++;
            else if (hasR && (!hasD || bestRight < bestDown * 0.92f)) rightVotes++;
        }
        return downVotes > rightVotes;
    }

    // ------------------------------------------------------------- assembly

    private static class Line {
        final List<Glyph> glyphs = new ArrayList<>();
        float pos;        // column centre-x (vertical) or row y (horizontal)
        float start;      // top y (vertical) or left x (horizontal)
        float end;        // bottom y / right x
        float avgSize;
        int orderGroup = 0; // horizontal multi-column: 0 = left block, 1 = right
        String text = "";
    }

    /** One paragraph (or image marker) with its reading-order key. */
    private static class Block {
        final String text;
        final float key; // ascending = reading order
        Block(String text, float key) { this.text = text; this.key = key; }
    }

    public static String assemblePage(List<Glyph> glyphs, boolean vertical) {
        return assemblePageWithImages(glyphs, vertical, Collections.emptyList());
    }

    /**
     * Assembles one page, inserting image markers between paragraphs at the
     * position closest to each image's place in the reading order
     * (vertical: by column x, right to left; horizontal: by row y, top to
     * bottom). A caption paragraph directly after an image therefore stays
     * next to it in the common layouts.
     */
    static String assemblePageWithImages(List<Glyph> glyphs, boolean vertical,
            List<Image> images) {
        List<Block> blocks = new ArrayList<>();
        List<Glyph> gs = usable(glyphs);
        if (!gs.isEmpty()) {
            float unit = unitOf(gs);
            List<Line> lines = vertical ? clusterColumns(gs, unit) : clusterRows(gs, unit);
            for (Line ln : lines) {
                ln.text = vertical ? joinColumn(ln, unit) : joinRow(ln, unit);
                ln.avgSize = avgSize(ln.glyphs, unit);
                if (vertical) {
                    ln.start = minY(ln.glyphs); ln.end = maxY(ln.glyphs);
                } else {
                    ln.start = minX(ln.glyphs); ln.end = maxX(ln.glyphs);
                }
            }
            lines.removeIf(ln -> ln.text.trim().isEmpty());
            if (!lines.isEmpty()) blocks.addAll(mergeParagraphs(lines, unit, vertical));
        }
        for (Image img : images) {
            float key = vertical ? -img.cx() : img.cy();
            blocks.add(new Block(imageMarker(img.id), key));
        }
        // Stable sort: text blocks keep their relative order; an image lands
        // before the first paragraph that starts after it in reading order.
        blocks.sort(Comparator.comparingDouble((Block b) -> b.key));
        StringBuilder out = new StringBuilder();
        for (Block b : blocks) {
            if (out.length() > 0) out.append("\n\n");
            out.append(b.text);
        }
        return out.toString().trim();
    }

    private static List<Line> clusterColumns(List<Glyph> gs, float unit) {
        List<Glyph> sorted = new ArrayList<>(gs);
        sorted.sort((a, b) -> Float.compare(b.cx(), a.cx())); // right to left
        float tol = Math.max(2.5f, unit * 0.5f);
        List<Line> cols = new ArrayList<>();
        for (Glyph g : sorted) {
            Line best = null; float bestD = Float.MAX_VALUE;
            for (Line c : cols) {
                float d = Math.abs(c.pos - g.cx());
                if (d < bestD) { bestD = d; best = c; }
            }
            if (best == null || bestD > tol) {
                best = new Line(); best.pos = g.cx(); cols.add(best);
            }
            best.glyphs.add(g);
        }
        cols.sort((a, b) -> Float.compare(b.pos, a.pos));
        for (Line c : cols)
            c.glyphs.sort(Comparator.comparingDouble((Glyph g) -> g.y)
                    .thenComparingDouble(g -> -g.x));
        return cols;
    }

    private static List<Line> clusterRows(List<Glyph> gs, float unit) {
        // XY-cut for multi-column horizontal pages (e.g. two-column papers):
        // split at a wide vertical whitespace gutter, left block first.
        List<Line> cut = tryColumnCut(gs, unit);
        if (cut != null) return cut;
        List<Glyph> sorted = new ArrayList<>(gs);
        sorted.sort(Comparator.comparingDouble((Glyph g) -> g.y));
        float tol = Math.max(2.5f, unit * 0.5f);
        List<Line> rows = new ArrayList<>();
        for (Glyph g : sorted) {
            Line best = null; float bestD = Float.MAX_VALUE;
            for (Line r : rows) {
                float d = Math.abs(r.pos - g.y);
                if (d < bestD) { bestD = d; best = r; }
            }
            if (best == null || bestD > tol) {
                best = new Line(); best.pos = g.y; rows.add(best);
            }
            best.glyphs.add(g);
        }
        rows.sort(Comparator.comparingDouble((Line r) -> r.pos));
        for (Line r : rows)
            r.glyphs.sort(Comparator.comparingDouble((Glyph g) -> g.x));
        return rows;
    }

    private static List<Line> tryColumnCut(List<Glyph> gs, float unit) {
        if (gs.size() < 80) return null;
        float minX = minX(gs), maxX = maxX(gs);
        float width = maxX - minX;
        if (width < unit * 20) return null;
        // Scan candidate gutter positions; a gutter is a vertical band that
        // no glyph crosses, at least 1.5 units wide, with substantial text
        // on both sides.
        float bestCut = -1, bestWidth = unit * 1.5f;
        int steps = 60;
        for (int s = 0; s <= steps; s++) {
            float cx = minX + width * (0.25f + 0.5f * s / steps);
            float leftEdge = cx, rightEdge = cx;
            int left = 0, right = 0; boolean crossed = false;
            for (Glyph g : gs) {
                if (g.x < cx && g.x + g.w > cx) { crossed = true; break; }
                if (g.x + g.w <= cx) { left++; leftEdge = Math.max(leftEdge, g.x + g.w); }
                else { right++; rightEdge = Math.min(rightEdge, g.x); }
            }
            if (crossed) continue;
            if (left < gs.size() * 0.15 || right < gs.size() * 0.15) continue;
            float gw = rightEdge - leftEdge;
            if (gw > bestWidth) { bestWidth = gw; bestCut = (leftEdge + rightEdge) / 2f; }
        }
        if (bestCut < 0) return null;
        List<Glyph> leftGs = new ArrayList<>(), rightGs = new ArrayList<>();
        for (Glyph g : gs) (g.cx() < bestCut ? leftGs : rightGs).add(g);
        if (leftGs.isEmpty() || rightGs.isEmpty()) return null;
        List<Line> out = new ArrayList<>();
        out.addAll(clusterRowsNoCut(leftGs, unit));
        // Force a paragraph break at the column boundary via a sentinel line
        // with a huge pitch and different size handled in mergeParagraphs:
        // simplest is a marker line with empty text filtered later, so instead
        // tag first right line by shifting its pos far away.
        List<Line> rightLines = clusterRowsNoCut(rightGs, unit);
        for (Line ln : rightLines) ln.orderGroup = 1;
        if (!rightLines.isEmpty()) rightLines.get(0).pos += 100000f;
        out.addAll(rightLines);
        return out;
    }

    private static List<Line> clusterRowsNoCut(List<Glyph> gs, float unit) {
        List<Glyph> sorted = new ArrayList<>(gs);
        sorted.sort(Comparator.comparingDouble((Glyph g) -> g.y));
        float tol = Math.max(2.5f, unit * 0.5f);
        List<Line> rows = new ArrayList<>();
        for (Glyph g : sorted) {
            Line best = null; float bestD = Float.MAX_VALUE;
            for (Line r : rows) {
                float d = Math.abs(r.pos - g.y);
                if (d < bestD) { bestD = d; best = r; }
            }
            if (best == null || bestD > tol) {
                best = new Line(); best.pos = g.y; rows.add(best);
            }
            best.glyphs.add(g);
        }
        rows.sort(Comparator.comparingDouble((Line r) -> r.pos));
        for (Line r : rows)
            r.glyphs.sort(Comparator.comparingDouble((Glyph g) -> g.x));
        return rows;
    }

    private static String joinColumn(Line col, float unit) {
        StringBuilder sb = new StringBuilder();
        Glyph prev = null;
        for (Glyph g : col.glyphs) {
            if (prev != null) {
                float dy = g.y - prev.y;
                if (dy > unit * 3.2f) sb.append("\n\n");
                else if (dy > unit * 1.55f && isLatinWord(prev.text) && isLatinWord(g.text))
                    sb.append(' ');
            }
            sb.append(g.text);
            prev = g;
        }
        return cleanup(sb.toString());
    }

    private static String joinRow(Line row, float unit) {
        StringBuilder sb = new StringBuilder();
        Glyph prev = null;
        for (Glyph g : row.glyphs) {
            if (prev != null) {
                float gap = g.x - (prev.x + prev.w);
                if (gap > unit * 2.2f) sb.append("　");
                else if (gap > unit * 0.3f
                        && !isCjk(lastChar(prev.text)) && !isCjk(firstChar(g.text)))
                    sb.append(' ');
            }
            sb.append(g.text);
            prev = g;
        }
        return cleanup(sb.toString());
    }

    private static List<Block> mergeParagraphs(List<Line> lines, float unit,
            boolean vertical) {
        List<Line> longLines = new ArrayList<>();
        for (Line ln : lines) if (ln.text.length() >= 5) longLines.add(ln);
        List<Line> basis = longLines.size() >= 3 ? longLines : lines;
        float typicalStart = medianOf(basis, true);
        float typicalEnd = medianOf(basis, false);
        float typicalPitch = typicalPitch(lines, unit);

        List<Block> out = new ArrayList<>();
        StringBuilder para = new StringBuilder();
        float paraKey = 0;
        for (int i = 0; i < lines.size(); i++) {
            Line ln = lines.get(i);
            if (i > 0 && isParagraphBreak(lines.get(i - 1), ln, unit,
                    typicalStart, typicalEnd, typicalPitch)) {
                flushPara(out, para, paraKey);
            }
            if (para.length() == 0) paraKey = lineKey(ln, vertical);
            appendJoined(para, ln.text);
        }
        flushPara(out, para, paraKey);
        return out;
    }

    /** Reading-order key of a line: vertical columns right-to-left (-x),
     *  horizontal rows top-to-bottom (y), right text block after left. */
    private static float lineKey(Line ln, boolean vertical) {
        if (vertical) return -ln.pos;
        float pos = ln.pos > 50000f ? ln.pos - 100000f : ln.pos;
        return ln.orderGroup * 1000000f + pos;
    }

    private static boolean isParagraphBreak(Line prev, Line next, float unit,
            float typicalStart, float typicalEnd, float typicalPitch) {
        if (prev.text.endsWith("-")) return false; // hyphenated word continues
        float pitch = Math.abs(next.pos - prev.pos);
        if (pitch > 50000f) return true;                    // column-cut sentinel
        if (typicalPitch > 0 && pitch > typicalPitch * 1.6f) return true; // section gap
        if (next.start > typicalStart + unit * 1.4f && prev.text.length() >= 3
                && next.text.length() >= 4)
            return true;                                     // indent = new paragraph
        if (prev.end < typicalEnd - unit * 2.4f && prev.text.length() >= 3
                && next.text.length() >= 3)
            return true;                                     // short line = paragraph ended
        float ratio = next.avgSize / Math.max(1f, prev.avgSize);
        if (ratio > 1.35f || ratio < 0.74f) return true;    // heading <-> body
        return false;
    }

    private static void flushPara(List<Block> out, StringBuilder para, float key) {
        String p = cleanup(para.toString()).trim();
        para.setLength(0);
        if (p.isEmpty()) return;
        out.add(new Block(p, key));
    }

    private static void appendJoined(StringBuilder para, String text) {
        if (para.length() == 0) { para.append(text); return; }
        char last = para.charAt(para.length() - 1);
        char first = text.isEmpty() ? ' ' : text.charAt(0);
        if (last == '-' && Character.isLetter(first)) {
            para.setLength(para.length() - 1); // de-hyphenate
            para.append(text);
        } else if (isCjk(last) || isCjk(first) || last == ' ' || first == ' '
                || isClosingPunct(first) || isOpeningPunct(last)) {
            para.append(text);
        } else {
            para.append(' ').append(text);
        }
    }

    // ------------------------------------------------- header/footer removal

    /**
     * Removes running headers / page numbers. A margin cluster is removed if
     * its normalised pattern (digits -> #) repeats on many pages, if it looks
     * like a standalone page number, or if a cluster sits on the same margin
     * row (same y) on many pages and is well separated from the body text
     * (running heads whose text changes per chapter, e.g. OCR books where the
     * header row is at a fixed y but the chapter name varies).
     */
    private static class MarginCluster {
        List<Glyph> glyphs;
        boolean top;
        float avgY, gap, unit;
        String pattern;
    }

    private static List<Page> removeHeadersFooters(List<Page> pages) {
        List<List<MarginCluster>> perPage = new ArrayList<>();
        Map<String, Integer> patternPages = new HashMap<>();
        Map<String, Integer> rowPages = new HashMap<>();
        for (Page p : pages) {
            List<MarginCluster> clusters = marginClusters(p);
            perPage.add(clusters);
            List<String> seenPat = new ArrayList<>(), seenRow = new ArrayList<>();
            for (MarginCluster c : clusters) {
                if (!c.pattern.isEmpty() && !seenPat.contains(c.pattern)) {
                    seenPat.add(c.pattern);
                    Integer n = patternPages.get(c.pattern);
                    patternPages.put(c.pattern, n == null ? 1 : n + 1);
                }
                String rowKey = (c.top ? "T" : "B") + Math.round(c.avgY / 3f);
                if (!seenRow.contains(rowKey)) {
                    seenRow.add(rowKey);
                    Integer n = rowPages.get(rowKey);
                    rowPages.put(rowKey, n == null ? 1 : n + 1);
                }
            }
        }
        int threshold = Math.max(3, (int) Math.ceil(pages.size() * 0.25));
        List<Page> out = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            Page p = pages.get(i);
            Page copy = new Page(p.number, p.width, p.height);
            copy.glyphs.addAll(p.glyphs);
            for (MarginCluster c : perPage.get(i)) {
                Integer pc = patternPages.get(c.pattern);
                boolean repeated = pc != null && pc >= threshold;
                boolean pageNumberLike = c.pattern.matches("[#\\s\\-—·.]{1,8}")
                        && c.pattern.contains("#");
                String rowKey = (c.top ? "T" : "B") + Math.round(c.avgY / 3f);
                Integer rc = rowPages.get(rowKey);
                boolean fixedRow = rc != null && rc >= threshold
                        && c.gap > c.unit * 2.5f
                        && avgSize(c.glyphs, c.unit) <= c.unit * 1.25f;
                if (repeated || pageNumberLike || fixedRow)
                    copy.glyphs.removeAll(c.glyphs);
            }
            out.add(copy);
        }
        return out;
    }

    private static List<MarginCluster> marginClusters(Page p) {
        List<MarginCluster> clusters = new ArrayList<>();
        if (p.height <= 0) return clusters;
        float unit = unitOf(usable(p.glyphs));
        List<Glyph> margin = new ArrayList<>();
        float bodyTop = Float.MAX_VALUE, bodyBottom = -Float.MAX_VALUE;
        for (Glyph g : p.glyphs) {
            if (g.text == null || g.text.trim().isEmpty()) continue;
            if (g.y < p.height * 0.12f || g.y > p.height * 0.92f) margin.add(g);
            else {
                bodyTop = Math.min(bodyTop, g.y);
                bodyBottom = Math.max(bodyBottom, g.y);
            }
        }
        // Group by proximity in y (header is a horizontal row even in
        // vertical books; page number is a small cluster at the bottom).
        margin.sort(Comparator.comparingDouble((Glyph g) -> g.y)
                .thenComparingDouble(g -> g.x));
        List<List<Glyph>> groups = new ArrayList<>();
        for (Glyph g : margin) {
            List<Glyph> best = null;
            for (List<Glyph> grp : groups) {
                if (Math.abs(grp.get(0).y - g.y) < Math.max(3f, unit * 0.7f)) { best = grp; break; }
            }
            if (best == null) { best = new ArrayList<>(); groups.add(best); }
            best.add(g);
        }
        for (List<Glyph> grp : groups) {
            String pat = patternOf(grp);
            if (pat.length() > 40 || pat.isEmpty()) continue;
            MarginCluster c = new MarginCluster();
            c.glyphs = grp;
            c.unit = unit;
            c.pattern = pat;
            float sumY = 0, minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            for (Glyph g : grp) {
                sumY += g.y; minY = Math.min(minY, g.y); maxY = Math.max(maxY, g.y);
            }
            c.avgY = sumY / grp.size();
            c.top = c.avgY < p.height / 2f;
            c.gap = c.top
                    ? (bodyTop == Float.MAX_VALUE ? 9999f : bodyTop - maxY)
                    : (bodyBottom == -Float.MAX_VALUE ? 9999f : minY - bodyBottom);
            clusters.add(c);
        }
        return clusters;
    }

    private static String patternOf(List<Glyph> cluster) {
        List<Glyph> sorted = new ArrayList<>(cluster);
        sorted.sort(Comparator.comparingDouble((Glyph g) -> g.y)
                .thenComparingDouble(g -> g.x));
        StringBuilder sb = new StringBuilder();
        for (Glyph g : sorted) sb.append(g.text);
        return sb.toString().replaceAll("\\s+", "")
                .replaceAll("[0-9０-９]", "#");
    }

    // ------------------------------------------------------------ utilities

    private static List<Glyph> usable(List<Glyph> glyphs) {
        List<Glyph> out = new ArrayList<>();
        for (Glyph g : glyphs) {
            if (g == null || g.text == null) continue;
            String t = g.text.replace("\u0000", "").replace("\uFFFD", "");
            if (t.trim().isEmpty()) continue; // spaces inferred from gaps
            out.add(t.equals(g.text) ? g
                    : new Glyph(t, g.x, g.y, g.w, g.h, g.size, g.dir));
        }
        return out;
    }

    private static float unitOf(List<Glyph> gs) {
        List<Float> sizes = new ArrayList<>();
        for (Glyph g : gs) if (g.size > 0) sizes.add(g.size);
        if (sizes.isEmpty()) {
            for (Glyph g : gs) if (g.h > 0) sizes.add(g.h);
        }
        if (sizes.isEmpty()) return 10f;
        Collections.sort(sizes);
        float med = sizes.get(sizes.size() / 2);
        return med > 0 ? med : 10f;
    }

    private static float avgSize(List<Glyph> gs, float fallback) {
        if (gs.isEmpty()) return fallback;
        List<Float> sizes = new ArrayList<>();
        for (Glyph g : gs) if (g.size > 0) sizes.add(g.size);
        if (sizes.isEmpty()) return fallback;
        Collections.sort(sizes);
        return sizes.get(sizes.size() / 2);
    }

    private static float medianOf(List<Line> lines, boolean start) {
        List<Float> vals = new ArrayList<>();
        for (Line ln : lines) vals.add(start ? ln.start : ln.end);
        Collections.sort(vals);
        return vals.isEmpty() ? 0 : vals.get(vals.size() / 2);
    }

    private static float typicalPitch(List<Line> lines, float unit) {
        List<Float> pitches = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            float p = Math.abs(lines.get(i).pos - lines.get(i - 1).pos);
            if (p > unit * 0.5f && p < 50000f) pitches.add(p);
        }
        if (pitches.isEmpty()) return 0;
        Collections.sort(pitches);
        return pitches.get(pitches.size() / 2);
    }

    private static float minX(List<Glyph> gs) {
        float m = Float.MAX_VALUE; for (Glyph g : gs) m = Math.min(m, g.x); return m;
    }
    private static float maxX(List<Glyph> gs) {
        float m = -Float.MAX_VALUE; for (Glyph g : gs) m = Math.max(m, g.x + g.w); return m;
    }
    private static float minY(List<Glyph> gs) {
        float m = Float.MAX_VALUE; for (Glyph g : gs) m = Math.min(m, g.y); return m;
    }
    private static float maxY(List<Glyph> gs) {
        float m = -Float.MAX_VALUE; for (Glyph g : gs) m = Math.max(m, g.y); return m;
    }

    private static boolean isVerticalDir(float dir) {
        float d = ((dir % 360) + 360) % 360;
        return Math.abs(d - 90) < 20 || Math.abs(d - 270) < 20;
    }

    public static boolean isCjk(char c) {
        return (c >= 0x2E80 && c <= 0x9FFF) || (c >= 0xF900 && c <= 0xFAFF)
                || (c >= 0xFF00 && c <= 0xFF65) || (c >= 0x3000 && c <= 0x303F);
    }
    private static boolean isClosingPunct(char c) {
        return ",.!?;:%)]}，。！？；：、）】」』〉》".indexOf(c) >= 0;
    }
    private static boolean isOpeningPunct(char c) {
        return "([{（【「『〈《".indexOf(c) >= 0;
    }
    private static boolean isLatinWord(String s) {
        return !s.isEmpty() && Character.isLetterOrDigit(s.charAt(0)) && !isCjk(s.charAt(0));
    }
    private static char firstChar(String s) { return s.isEmpty() ? ' ' : s.charAt(0); }
    private static char lastChar(String s) { return s.isEmpty() ? ' ' : s.charAt(s.length() - 1); }

    /** Remove spaces between CJK characters, collapse runs of spaces. */
    static String cleanup(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t') {
                char prev = sb.length() == 0 ? '\n' : sb.charAt(sb.length() - 1);
                char next = ' ';
                for (int j = i + 1; j < s.length(); j++) {
                    if (s.charAt(j) != ' ' && s.charAt(j) != '\t') { next = s.charAt(j); break; }
                }
                if (prev == '\n' || prev == ' ' || next == ' ' || next == '\n') continue;
                if (isCjk(prev) && isCjk(next)) continue;
                if (isClosingPunct(next) || isOpeningPunct(prev)) continue;
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        return sb.toString().replaceAll("\n{3,}", "\n\n");
    }
}
