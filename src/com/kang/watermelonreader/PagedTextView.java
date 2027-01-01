package com.kang.watermelonreader;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Custom paged text view for e-ink: no scrolling, no animation.
 * Horizontal mode: left-to-right lines. Vertical mode: columns right-to-left,
 * characters top-to-bottom (CJK vertical layout; latin/digits stacked per char).
 *
 * v1.3: PDF-reflow figure markers ([[IMG:id]] on their own line) are laid
 * out as image blocks. Pagination and drawing share the same layout pass,
 * so page breaks always match what is drawn. Horizontal: the image is
 * scaled to the text width, height capped at 65% of the page; if it does
 * not fit in the remaining space it moves to the next page. Vertical: the
 * image is drawn upright (not rotated) spanning whole columns at the top
 * of those columns, and text continues in the following columns.
 * A missing/undecodable image file draws a placeholder box labelled 圖片.
 */
public class PagedTextView extends View {
    public interface Listener {
        /** Tap position as fractions of width/height (0..1); the activity
         *  maps it to prev/next/center using the user's tap-zone setting. */
        void onTap(float xFrac, float yFrac);
        /**
         * @param userInitiated true only for explicit page turns / jumps.
         *        Repagination (open, font/layout change, rotation) and
         *        programmatic goToOffset report false: the snapped page
         *        start must never be saved as new progress with a fresh
         *        timestamp (v1.10 — that made merely opening a book on
         *        device B outrank device A's real progress). */
        void onPageChanged(int offset, int page, int totalPages,
                           boolean userInitiated);
        /** Long-press drag selection finished (v1.21 highlights).
         *  Offsets are character offsets into the book text,
         *  start < end. The tap that ends a selection never
         *  turns a page. */
        default void onSelection(int start, int end) {}
    }

    private static final float MAX_IMAGE_HEIGHT_RATIO = 0.65f;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint imagePaint = new Paint(Paint.ANTI_ALIAS_FLAG
            | Paint.FILTER_BITMAP_FLAG);
    private String text = "";
    private boolean vertical = false;
    private float fontSizePx = 56f;
    // v1.9 typography: letter spacing (em), line spacing multiplier
    // (vertical mode: column pitch), and independent content margins.
    private float letterSpacingEm = 0f;
    private float lineSpacing = ReaderLayout.LINE_SPACING_DEFAULT;
    private float marginL = 24f, marginT = 24f, marginR = 24f, marginB = 24f;
    private final List<Integer> pageStarts = new ArrayList<>();
    private int currentPage = 0;
    private int pendingOffset = 0;
    private Listener listener;

    // Highlights + in-progress long-press selection (v1.21).
    private List<Annotations.Entry> highlights = new ArrayList<>();
    private int selStart = -1, selEnd = -1, selAnchor = -1;
    private boolean selecting = false;
    private float touchDownX, touchDownY;
    private boolean touchDown = false;
    private final Runnable longPressTask = () -> {
        if (!touchDown) return;
        int off = offsetAt(touchDownX, touchDownY);
        if (off < 0) return;
        selecting = true;
        selAnchor = off;
        selStart = off;
        selEnd = Math.min(text.length(), off + 1);
        invalidate();
    };

    // Eye-care page colours (tablet/phone text pages only;
    // MainActivity keeps plain white/black on e-ink and for
    // image pages). Embedded figure bitmaps are drawn
    // unchanged; only page background, text and highlight
    // washes follow these colours.
    private int pageBgArgb = Color.WHITE;
    private int pageTextArgb = Color.BLACK;
    private boolean pageNight = false;
    private boolean pageTexture = false;

    private File imageDir;
    private boolean imagesEnabled = false;
    private final Map<String, Float> aspectCache = new HashMap<>();
    private final Map<String, Bitmap> bitmapCache = new HashMap<>();

    public PagedTextView(Context c) {
        super(c);
        paint.setColor(Color.BLACK);
        setBackgroundColor(Color.WHITE);
    }

    public void setListener(Listener l) { listener = l; }

    /** Eye-care colours for this text page; no repagination,
     *  colours never change layout or progress. */
    public void setEyeColors(int bgArgb, int textArgb,
            boolean night, boolean texture) {
        if (bgArgb == pageBgArgb && textArgb == pageTextArgb
                && night == pageNight
                && texture == pageTexture) return;
        pageBgArgb = bgArgb;
        pageTextArgb = textArgb;
        pageNight = night;
        pageTexture = texture;
        setBackgroundColor(bgArgb);
        invalidate();
    }

    /** Highlights for the open book (live entries only). */
    public void setHighlights(List<Annotations.Entry> list) {
        highlights = list == null ? new ArrayList<>() : list;
        invalidate();
    }

    public void clearSelection() {
        selStart = selEnd = selAnchor = -1;
        selecting = false;
        invalidate();
    }
    public int getCurrentPage() { return currentPage; }
    public int getTotalPages() { return Math.max(1, pageStarts.size()); }
    public int getCurrentOffset() {
        return pageStarts.isEmpty() ? 0 : pageStarts.get(Math.min(currentPage, pageStarts.size() - 1));
    }
    /** Exclusive char offset where the current page ends (next
     *  page start, or text length on the last page). */
    public int getCurrentPageEndOffset() {
        if (pageStarts.isEmpty()) return text.length();
        int next = Math.min(currentPage + 1, pageStarts.size() - 1);
        return currentPage + 1 < pageStarts.size()
                ? pageStarts.get(next) : text.length();
    }
    public int getTextLength() { return text.length(); }
    public boolean isVertical() { return vertical; }

    /** Directory holding cached figure PNGs (PDF reflow); null disables. */
    public void setImageDir(File dir, boolean enabled) {
        imageDir = dir;
        imagesEnabled = enabled && dir != null;
        aspectCache.clear();
        bitmapCache.clear();
    }

    /** Snippet of the current page text, for the font-size preview. */
    public String getTextSnippet(int maxChars) {
        if (text.isEmpty()) return "";
        int start = Math.min(getCurrentOffset(), text.length());
        int end = Math.min(text.length(), start + maxChars + 40);
        return text.substring(start, end)
                .replaceAll("\\[\\[IMG:[^]]*]]", " ")
                .replace("\n", " ").trim();
    }

    public void setBookText(String t, int startOffset) {
        text = t == null ? "" : t;
        pendingOffset = startOffset;
        repaginate();
    }

    /**
     * Reading typeface (built-in family or imported font file).
     * Anchored repagination: the current character offset is kept,
     * so switching fonts never loses the reading position. Missing
     * glyphs fall back to the system font via Android's font
     * fallback chain (both horizontal lines and per-character
     * vertical drawing go through Paint.drawText).
     */
    public void setTypeface(Typeface tf) {
        if (tf == paint.getTypeface()) return;
        pendingOffset = getCurrentOffset();
        paint.setTypeface(tf);
        repaginate();
    }

    public void setFontSizePx(float px) {
        if (Math.abs(px - fontSizePx) < 0.5f) return;
        pendingOffset = getCurrentOffset();
        fontSizePx = px;
        repaginate();
    }

    public void setVertical(boolean v) {
        if (v == vertical) return;
        pendingOffset = getCurrentOffset();
        vertical = v;
        repaginate();
    }

    /** v1.9: letter/line spacing + four content margins in one call so
     *  dragging a settings slider repaginates once, anchored at the
     *  current character offset (reading position is preserved). */
    public void setTextLayout(float letterEm, float lineMult,
                              float mL, float mT, float mR, float mB) {
        float newLetter = ReaderLayout.clampLetterSpacingEm(letterEm);
        float newLine = ReaderLayout.clampLineSpacing(lineMult);
        if (Math.abs(newLetter - letterSpacingEm) < 0.001f
                && Math.abs(newLine - lineSpacing) < 0.001f
                && mL == marginL && mT == marginT
                && mR == marginR && mB == marginB) return;
        pendingOffset = getCurrentOffset();
        letterSpacingEm = newLetter;
        lineSpacing = newLine;
        marginL = Math.max(0f, mL);
        marginT = Math.max(0f, mT);
        marginR = Math.max(0f, mR);
        marginB = Math.max(0f, mB);
        repaginate();
    }

    public void goToOffset(int offset) {
        pendingOffset = offset;
        if (!pageStarts.isEmpty()) {
            currentPage = pageForOffset(offset);
            invalidate();
            notifyPage(false);
        }
    }

    public void goToPage(int page) {
        if (pageStarts.isEmpty()) return;
        currentPage = Math.max(0, Math.min(page, pageStarts.size() - 1));
        pendingOffset = getCurrentOffset();
        invalidate();
        notifyPage(true);
    }

    public boolean nextPage() {
        if (currentPage < pageStarts.size() - 1) {
            currentPage++;
            pendingOffset = getCurrentOffset();
            invalidate();
            notifyPage(true);
            return true;
        }
        return false;
    }

    public boolean prevPage() {
        if (currentPage > 0) {
            currentPage--;
            pendingOffset = getCurrentOffset();
            invalidate();
            notifyPage(true);
            return true;
        }
        return false;
    }

    private void notifyPage(boolean userInitiated) {
        if (listener != null) listener.onPageChanged(
                getCurrentOffset(), currentPage, getTotalPages(),
                userInitiated);
    }

    private int pageForOffset(int offset) {
        int lo = 0, hi = pageStarts.size() - 1, ans = 0;
        while (lo <= hi) {
            int mid = (lo + hi) / 2;
            if (pageStarts.get(mid) <= offset) { ans = mid; lo = mid + 1; }
            else hi = mid - 1;
        }
        return ans;
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        pendingOffset = getCurrentOffset() > 0 ? getCurrentOffset() : pendingOffset;
        repaginate();
    }

    private float lineHeight() {
        return ReaderLayout.lineHeightPx(fontSizePx, lineSpacing);
    }
    private float colWidth() {
        return ReaderLayout.columnWidthPx(fontSizePx, lineSpacing);
    }
    private float availW(int w) {
        return ReaderLayout.contentExtent(w, marginL, marginR, fontSizePx);
    }
    /** Exact font metrics for the current size (v1.16). Pagination
     *  and drawing both derive baselines/counts from these, so a
     *  font-size change can never leave a stale glyph height in
     *  the column/line count. */
    private Paint.FontMetrics fontMetrics() {
        paint.setTextSize(fontSizePx);
        paint.setLetterSpacing(letterSpacingEm);
        return paint.getFontMetrics();
    }
    private float ascent() { return fontMetrics().ascent; }
    private float glyphBox() {
        Paint.FontMetrics fm = fontMetrics();
        return ReaderLayout.glyphBoxPx(fm.ascent, fm.descent);
    }

    private float availH(int h) {
        // Content height between the margins. The glyph-box fit in
        // ReaderLayout (v1.16) guarantees the last glyph bottom
        // stays at or above h - marginB; no estimated descent
        // guard is subtracted here any more.
        return ReaderLayout.contentExtent(h, marginT, marginB,
                glyphBox());
    }

    public void repaginate() {
        pageStarts.clear();
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0 || text.isEmpty()) {
            if (!text.isEmpty()) pageStarts.add(0);
            invalidate();
            return;
        }
        paint.setTextSize(fontSizePx);
        paint.setLetterSpacing(letterSpacingEm);
        int offset = 0, len = text.length();
        pageStarts.add(0);
        while (offset < len) {
            Layout layout = vertical ? layoutVertical(offset, w, h)
                                     : layoutHorizontal(offset, w, h);
            int next = layout.nextOffset;
            if (next <= offset) next = offset + 1;
            offset = next;
            if (offset < len) pageStarts.add(offset);
        }
        if (pageStarts.isEmpty()) pageStarts.add(0);
        currentPage = pageForOffset(Math.min(pendingOffset, Math.max(0, text.length() - 1)));
        invalidate();
        notifyPage(false); // repagination snap, not a user page turn
    }

    // ------------------------------------------------------------- layout

    private static class Item {
        int start, next;
        boolean image;
        String imageId;
        float height;    // horizontal: total block height incl. margins
        float imgW, imgH;
        int columns;     // vertical: columns occupied
    }

    private static class Layout {
        final List<Item> items = new ArrayList<>();
        int nextOffset;
    }

    /** If an image marker starts at {@code offset}, returns its id and sets
     *  {@code nextOut[0]} just past the marker and following newlines. */
    private String imageMarkerAt(int offset, int[] nextOut) {
        if (!imagesEnabled) return null;
        if (!text.startsWith("[[IMG:", offset)) return null;
        int end = text.indexOf("]]", offset + 6);
        if (end < 0 || end - offset > 64) return null;
        String id = text.substring(offset + 6, end);
        if (id.isEmpty() || id.indexOf('\n') >= 0 || id.indexOf('/') >= 0) return null;
        int next = end + 2;
        while (next < text.length() && text.charAt(next) == '\n') next++;
        nextOut[0] = next;
        return id;
    }

    private float imageAspect(String id) {
        Float cached = aspectCache.get(id);
        if (cached != null) return cached;
        float aspect = 4f / 3f; // placeholder aspect when the file is missing
        if (imageDir != null) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(new File(imageDir, id + ".png").getPath(), opts);
            if (opts.outWidth > 0 && opts.outHeight > 0)
                aspect = opts.outWidth / (float) opts.outHeight;
        }
        aspectCache.put(id, aspect);
        return aspect;
    }

    /** Display size for an image within maxW x maxH, preserving aspect. */
    private float[] imageDisplaySize(String id, float maxW, float maxH) {
        float aspect = imageAspect(id);
        float w = maxW, h = w / aspect;
        if (h > maxH) { h = maxH; w = h * aspect; }
        if (w > maxW) { w = maxW; h = w / aspect; }
        return new float[]{Math.max(1f, w), Math.max(1f, h)};
    }

    private Layout layoutHorizontal(int start, int w, int h) {
        Layout layout = new Layout();
        float availW = availW(w);
        float availH = availH(h);
        float box = glyphBox();
        // Cursor offset from the content top. A text line fits only
        // if its whole glyph box (cursor..cursor+box) is inside the
        // content area; the cursor then advances one line pitch,
        // which may be smaller than the box at tight line spacing.
        float used = 0;
        int offset = start, len = text.length();
        int[] markerNext = new int[1];
        while (offset < len) {
            String imageId = imageMarkerAt(offset, markerNext);
            if (imageId != null) {
                float[] size = imageDisplaySize(imageId, availW,
                        availH * MAX_IMAGE_HEIGHT_RATIO);
                float blockH = size[1] + fontSizePx * 0.6f;
                if (used > 0 && used + blockH > availH) break;
                Item item = new Item();
                item.start = offset; item.next = markerNext[0];
                item.image = true; item.imageId = imageId;
                item.imgW = size[0]; item.imgH = size[1]; item.height = blockH;
                layout.items.add(item);
                used += blockH;
                offset = markerNext[0];
                continue;
            }
            int next = nextLineEnd(offset, availW);
            if (next <= offset) next = offset + 1;
            if (used > 0 && used + box > availH) break;
            Item item = new Item();
            item.start = offset; item.next = next; item.height = lineHeight();
            layout.items.add(item);
            used += lineHeight();
            offset = next;
        }
        layout.nextOffset = offset;
        return layout;
    }

    private Layout layoutVertical(int start, int w, int h) {
        Layout layout = new Layout();
        float availW = availW(w);
        float availH = availH(h);
        int perCol = charsPerColumn(h);
        int colsPerPage = columnsPerPage(w);
        int colsUsed = 0;
        int offset = start, len = text.length();
        int[] markerNext = new int[1];
        while (offset < len) {
            String imageId = imageMarkerAt(offset, markerNext);
            if (imageId != null) {
                float[] size = imageDisplaySize(imageId, availW * 0.92f,
                        availH * MAX_IMAGE_HEIGHT_RATIO);
                int colsNeeded = (int) Math.ceil((size[0] + colWidth() * 0.5f)
                        / colWidth());
                colsNeeded = Math.max(1, Math.min(colsPerPage, colsNeeded));
                if (colsUsed > 0 && colsUsed + colsNeeded > colsPerPage) break;
                Item item = new Item();
                item.start = offset; item.next = markerNext[0];
                item.image = true; item.imageId = imageId;
                item.imgW = size[0]; item.imgH = size[1]; item.columns = colsNeeded;
                layout.items.add(item);
                colsUsed += colsNeeded;
                offset = markerNext[0];
                continue;
            }
            if (colsUsed >= colsPerPage) break;
            int next = nextColumnEnd(offset, perCol);
            if (next <= offset) next = offset + 1;
            Item item = new Item();
            item.start = offset; item.next = next; item.columns = 1;
            layout.items.add(item);
            colsUsed++;
            offset = next;
        }
        layout.nextOffset = offset;
        return layout;
    }

    /** Returns offset just past the end of one display line starting at {@code start}. */
    private int nextLineEnd(int start, float availW) {
        int len = text.length();
        int nl = text.indexOf('\n', start);
        int hardEnd = (nl < 0) ? len : nl;
        if (hardEnd == start) return start + 1; // blank line
        int chunkEnd = Math.min(hardEnd, start + 600);
        int count = paint.breakText(text, start, chunkEnd, true, availW, null);
        if (count <= 0) count = 1;
        int end = start + count;
        if (end >= hardEnd) return (nl < 0) ? len : nl + 1;
        // Try to break at a space for latin text if reasonably close.
        int sp = text.lastIndexOf(' ', end);
        if (sp > start + count / 2) return sp + 1;
        return end;
    }

    private int charsPerColumn(int h) {
        Paint.FontMetrics fm = fontMetrics();
        return ReaderLayout.charsPerColumnFit(availH(h), fontSizePx,
                letterSpacingEm, fm.ascent, fm.descent);
    }
    private int columnsPerPage(int w) {
        return ReaderLayout.columnsPerPage(availW(w), fontSizePx,
                lineSpacing);
    }

    private int nextColumnEnd(int start, int perCol) {
        int len = text.length();
        int i = start, count = 0;
        while (i < len && count < perCol) {
            char c = text.charAt(i);
            i++;
            if (c == '\n') break;
            count++;
        }
        return i;
    }

    // ------------------------------------------------------------- drawing

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(pageBgArgb);
        if (pageTexture)
            canvas.drawRect(0, 0, getWidth(), getHeight(),
                    PaperTexture.tilePaint());
        if (text.isEmpty() || pageStarts.isEmpty()) return;
        paint.setTextSize(fontSizePx);
        paint.setLetterSpacing(letterSpacingEm);
        paint.setColor(pageTextArgb);
        int start = getCurrentOffset();
        if (vertical) drawVertical(canvas, start); else drawHorizontal(canvas, start);
    }

    private Bitmap loadBitmap(String id) {
        Bitmap cached = bitmapCache.get(id);
        if (cached != null) return cached;
        if (imageDir == null) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            String path = new File(imageDir, id + ".png").getPath();
            BitmapFactory.decodeFile(path, bounds);
            if (bounds.outWidth <= 0) return null;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= 1200) sample *= 2;
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeFile(path, opts);
            if (bmp != null) {
                if (bitmapCache.size() > 12) bitmapCache.clear();
                bitmapCache.put(id, bmp);
            }
            return bmp;
        } catch (Throwable t) {
            return null; // placeholder box instead of crashing
        }
    }

    private void drawImageBlock(Canvas canvas, Item item, float left, float top) {
        Bitmap bmp = loadBitmap(item.imageId);
        RectF dst = new RectF(left, top, left + item.imgW, top + item.imgH);
        if (bmp != null) {
            canvas.drawBitmap(bmp, null, dst, imagePaint);
        } else {
            Paint box = new Paint();
            box.setColor(pageTextArgb);
            box.setStyle(Paint.Style.STROKE);
            box.setStrokeWidth(Math.max(2f, fontSizePx * 0.04f));
            canvas.drawRect(dst, box);
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("圖片", dst.centerX(),
                    dst.centerY() + fontSizePx * 0.35f, paint);
            paint.setTextAlign(Paint.Align.LEFT);
        }
    }

    private void drawHorizontal(Canvas canvas, int start) {
        Layout layout = layoutHorizontal(start, getWidth(), getHeight());
        // v1.18: split the line-grid division remainder between
        // top and bottom instead of leaving it all at the bottom.
        // The offset is derived from a full page's line capacity
        // (stable across pages), capped by this page's actual
        // extent so image blocks can never overflow the bottom
        // margin. Left/right have no fixed grid in horizontal
        // mode (lines break to the content width), so no
        // horizontal remainder exists to split.
        float availH = availH(getHeight());
        float topOffset = ReaderLayout.centeredFitOffset(availH,
                lineHeight(), glyphBox());
        float extent = 0;
        for (Item item : layout.items) extent += item.height;
        if (!layout.items.isEmpty()) {
            Item last = layout.items.get(layout.items.size() - 1);
            if (!last.image)
                extent += glyphBox() - lineHeight();
        }
        topOffset = Math.min(topOffset,
                Math.max(0f, (availH - extent) / 2f));
        float y = marginT + topOffset;
        drawRangesHorizontal(canvas, layout, y, false);
        for (Item item : layout.items) {
            if (item.image) {
                float left = marginL + (availW(getWidth()) - item.imgW) / 2f;
                drawImageBlock(canvas, item, left,
                        y + (item.height - item.imgH) / 2f);
            } else {
                String s = text.substring(item.start,
                        Math.min(item.next, text.length())).replace("\n", "");
                if (!s.trim().isEmpty())
                    // Baseline one ascent below the line top, so the
                    // glyph box is exactly y..y+glyphBox (v1.16).
                    canvas.drawText(s, marginL, y - ascent(), paint);
            }
            y += item.height;
        }
        drawRangesHorizontal(canvas, layout, marginT + topOffset, true);
    }

    /** Highlight washes / underlines (selectionOnly=false) or the
     *  in-progress selection (true) for horizontal lines. Light
     *  pastel washes: distinguishable on colour e-ink, light
     *  grey on monochrome panels. */
    private void drawRangesHorizontal(Canvas canvas, Layout layout,
            float topY, boolean selectionOnly) {
        Paint hl = new Paint();
        float y = topY;
        for (Item item : layout.items) {
            if (!item.image) {
                String s = text.substring(item.start,
                        Math.min(item.next, text.length()))
                        .replace("\n", "");
                if (selectionOnly) {
                    drawRangeOnLine(canvas, hl, item, s, y,
                            selStart, selEnd,
                            EyeCare.washArgb(0xB3BDE0FE, pageNight), false);
                } else {
                    for (Annotations.Entry e : highlights)
                        drawRangeOnLine(canvas, hl, item, s, y,
                                e.offset, e.endOffset,
                                Annotations.STYLE_UNDERLINE.equals(e.style)
                                        ? Annotations.underlineArgb(e.color)
                                        : EyeCare.washArgb(
                                                Annotations.colorArgb(e.color),
                                                pageNight),
                                Annotations.STYLE_UNDERLINE.equals(e.style));
                }
            }
            y += item.height;
        }
        paint.setColor(pageTextArgb);
    }

    private void drawRangeOnLine(Canvas canvas, Paint hl, Item item,
            String s, float y, int rangeStart, int rangeEnd,
            int argb, boolean underline) {
        if (rangeStart < 0 || rangeEnd <= rangeStart) return;
        int a = Math.max(rangeStart, item.start);
        int b = Math.min(rangeEnd, item.start + s.length());
        if (b <= a) return;
        float x1 = marginL + paint.measureText(
                s.substring(0, a - item.start));
        float x2 = marginL + paint.measureText(
                s.substring(0, b - item.start));
        if (underline) {
            // Horizontal: coloured line below the glyphs.
            hl.setStyle(Paint.Style.STROKE);
            hl.setColor(argb);
            hl.setStrokeCap(Paint.Cap.ROUND);
            hl.setStrokeWidth(Math.max(2.5f, fontSizePx * 0.055f));
            float uy = y + glyphBox() + fontSizePx * 0.08f;
            canvas.drawLine(x1, uy, Math.max(x2, x1 + 2), uy, hl);
        } else {
            hl.setStyle(Paint.Style.FILL);
            hl.setColor(argb);
            canvas.drawRect(x1, y, Math.max(x2, x1 + 2),
                    y + glyphBox(), hl);
        }
    }

    private void drawVertical(Canvas canvas, int start) {
        Layout layout = layoutVertical(start, getWidth(), getHeight());
        float colW = colWidth();
        float charH = ReaderLayout.charAdvancePx(fontSizePx,
                letterSpacingEm);
        // v1.18 (Kang: left/right both 0 yet the left blank looked
        // larger): columns were anchored to the right margin, so
        // the remainder of availW / colW accumulated entirely on
        // the left. Shift the whole column grid left by half the
        // remainder so both sides share it. The grid is based on
        // page capacity, not columns used, so a short last page
        // keeps the same column positions. Likewise split the
        // chars-per-column remainder between top and bottom.
        float gridShift = ReaderLayout.centeredGridOffset(
                availW(getWidth()), colW, columnsPerPage(getWidth()));
        float topOffset = ReaderLayout.centeredFitOffset(
                availH(getHeight()), charH, glyphBox());
        drawRangesVertical(canvas, layout, gridShift, topOffset, false);
        paint.setTextAlign(Paint.Align.CENTER);
        int colCursor = 0;
        for (Item item : layout.items) {
            if (item.image) {
                float rightX = getWidth() - marginR - gridShift
                        - colW * colCursor;
                float leftX = rightX - colW * item.columns;
                float imgLeft = leftX + (colW * item.columns - item.imgW) / 2f;
                paint.setTextAlign(Paint.Align.LEFT);
                drawImageBlock(canvas, item, imgLeft, marginT
                        + Math.min(topOffset, Math.max(0f,
                                (availH(getHeight()) - item.imgH) / 2f)));
                paint.setTextAlign(Paint.Align.CENTER);
                colCursor += item.columns;
                continue;
            }
            float x = getWidth() - marginR - gridShift
                    - colW * (colCursor + 0.5f);
            // First baseline one ascent below the (remainder-
            // centred) content top; with charsPerColumnFit the
            // last glyph bottom stays <= height - marginB minus
            // the same top offset, at any font size (v1.16/1.18).
            float y = marginT + topOffset - ascent();
            for (int i = item.start; i < item.next && i < text.length(); i++) {
                char c = text.charAt(i);
                if (c != '\n' && c != ' ') {
                    drawVerticalChar(canvas, c, x, y);
                }
                y += charH;
                if (c == '\n') break;
            }
            colCursor++;
        }
        paint.setTextAlign(Paint.Align.LEFT);
        drawRangesVertical(canvas, layout, gridShift, topOffset, true);
    }

    /**
     * One vertical-mode glyph at column centre {@code x} and
     * baseline {@code y}, with traditional vertical punctuation
     * placement (Kang 2026-12-19: 「分寸」 brackets faced the
     * horizontal way). Display only — text and offsets unchanged.
     * Brackets/quotes/dashes rotate 90 degrees clockwise about
     * the glyph-box centre; sentence punctuation stays centred
     * and aligned with the column (Kang 2026-12-19). See
     * VerticalPunct for the mapping.
     */
    private void drawVerticalChar(Canvas canvas, char c,
                                  float x, float y) {
        String s = String.valueOf(c);
        switch (VerticalPunct.placement(c)) {
            case VerticalPunct.ROTATE: {
                float centreY = y + ascent() + glyphBox() / 2f;
                canvas.save();
                canvas.translate(x, centreY);
                canvas.rotate(90f);
                canvas.drawText(s, 0f, y - centreY, paint);
                canvas.restore();
                break;
            }
            default:
                canvas.drawText(s, x, y, paint);
                break;
        }
    }

    /** Highlight washes / underlines or selection for vertical
     *  columns (right-to-left). Underline runs down the LEFT
     *  side of the column (Kang, 2026-12-13; was right). */
    private void drawRangesVertical(Canvas canvas, Layout layout,
            float gridShift, float topOffset, boolean selectionOnly) {
        float colW = colWidth();
        float charH = ReaderLayout.charAdvancePx(fontSizePx,
                letterSpacingEm);
        Paint hl = new Paint();
        int colCursor = 0;
        for (Item item : layout.items) {
            if (item.image) { colCursor += item.columns; continue; }
            float x = getWidth() - marginR - gridShift
                    - colW * (colCursor + 0.5f);
            if (selectionOnly) {
                drawRangeOnColumn(canvas, hl, item, x, topOffset,
                        charH, colW, selStart, selEnd,
                        EyeCare.washArgb(0xB3BDE0FE, pageNight),
                        false);
            } else {
                for (Annotations.Entry e : highlights)
                    drawRangeOnColumn(canvas, hl, item, x, topOffset,
                            charH, colW, e.offset, e.endOffset,
                            Annotations.STYLE_UNDERLINE.equals(e.style)
                                    ? Annotations.underlineArgb(e.color)
                                    : EyeCare.washArgb(
                                            Annotations.colorArgb(e.color),
                                            pageNight),
                            Annotations.STYLE_UNDERLINE.equals(e.style));
            }
            colCursor++;
        }
        paint.setColor(pageTextArgb);
        paint.setTextAlign(Paint.Align.LEFT);
    }

    private void drawRangeOnColumn(Canvas canvas, Paint hl, Item item,
            float x, float topOffset, float charH, float colW,
            int rangeStart, int rangeEnd, int argb, boolean underline) {
        if (rangeStart < 0 || rangeEnd <= rangeStart) return;
        int a = Math.max(rangeStart, item.start);
        int b = Math.min(rangeEnd, item.next);
        if (b <= a) return;
        float y1 = marginT + topOffset + (a - item.start) * charH;
        float y2 = marginT + topOffset + (b - item.start) * charH;
        // Cap at the glyph box of the last selected char.
        y2 = Math.min(y2, y1 + (b - a - 1) * charH + glyphBox());
        if (underline) {
            // Vertical: coloured line on the LEFT of the glyphs.
            hl.setStyle(Paint.Style.STROKE);
            hl.setColor(argb);
            hl.setStrokeCap(Paint.Cap.ROUND);
            hl.setStrokeWidth(Math.max(2.5f, fontSizePx * 0.055f));
            float ux = x - colW * 0.42f;
            canvas.drawLine(ux, y1, ux, Math.max(y2, y1 + 2), hl);
        } else {
            hl.setStyle(Paint.Style.FILL);
            hl.setColor(argb);
            canvas.drawRect(x - colW * 0.42f, y1, x + colW * 0.42f,
                    Math.max(y2, y1 + 2), hl);
        }
    }

    /** Character offset nearest a touch point on the current
     *  page (both orientations), or -1 when no text is shown. */
    public int offsetAt(float px, float py) {
        if (text.isEmpty() || pageStarts.isEmpty()) return -1;
        paint.setTextSize(fontSizePx);
        paint.setLetterSpacing(letterSpacingEm);
        int start = getCurrentOffset();
        if (vertical) {
            Layout layout = layoutVertical(start, getWidth(), getHeight());
            float colW = colWidth();
            float charH = ReaderLayout.charAdvancePx(fontSizePx,
                    letterSpacingEm);
            float gridShift = ReaderLayout.centeredGridOffset(
                    availW(getWidth()), colW, columnsPerPage(getWidth()));
            float topOffset = ReaderLayout.centeredFitOffset(
                    availH(getHeight()), charH, glyphBox());
            int col = (int) Math.floor((getWidth() - marginR
                    - gridShift - px) / colW);
            int colCursor = 0;
            Item best = null;
            int bestDist = Integer.MAX_VALUE;
            for (Item item : layout.items) {
                if (item.image) { colCursor += item.columns; continue; }
                int d = Math.abs(colCursor - col);
                if (d < bestDist) { bestDist = d; best = item; }
                colCursor++;
            }
            if (best == null) return -1;
            int idx = (int) Math.floor(
                    (py - marginT - topOffset) / charH);
            idx = Math.max(0, Math.min(idx,
                    Math.max(0, best.next - best.start - 1)));
            return Math.min(text.length() - 1, best.start + idx);
        } else {
            Layout layout = layoutHorizontal(start, getWidth(),
                    getHeight());
            float availH = availH(getHeight());
            float topOffset = ReaderLayout.centeredFitOffset(availH,
                    lineHeight(), glyphBox());
            float extent = 0;
            for (Item item : layout.items) extent += item.height;
            if (!layout.items.isEmpty()) {
                Item last = layout.items.get(layout.items.size() - 1);
                if (!last.image) extent += glyphBox() - lineHeight();
            }
            topOffset = Math.min(topOffset,
                    Math.max(0f, (availH - extent) / 2f));
            float y = marginT + topOffset;
            Item best = null;
            float bestDist = Float.MAX_VALUE;
            for (Item item : layout.items) {
                if (!item.image) {
                    float d = py < y ? y - py
                            : py > y + item.height
                                    ? py - (y + item.height) : 0;
                    if (d < bestDist) { bestDist = d; best = item; }
                }
                y += item.height;
            }
            if (best == null) return -1;
            String s = text.substring(best.start,
                    Math.min(best.next, text.length()))
                    .replace("\n", "");
            float rel = px - marginL;
            int idx = 0;
            while (idx < s.length()
                    && paint.measureText(s.substring(0, idx + 1))
                            < rel)
                idx++;
            return Math.min(text.length() - 1, best.start + idx);
        }
    }

    @Override public boolean onTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchDown = true;
                touchDownX = ev.getX();
                touchDownY = ev.getY();
                // Long-press starts highlight selection; a plain
                // tap (released before this fires, or moved) keeps
                // the existing tap-zone page turning.
                postDelayed(longPressTask, 450);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (selecting) {
                    int off = offsetAt(ev.getX(), ev.getY());
                    if (off >= 0) {
                        selStart = Math.min(selAnchor, off);
                        selEnd = Math.min(text.length(),
                                Math.max(selAnchor, off) + 1);
                        invalidate();
                    }
                } else if (Math.hypot(ev.getX() - touchDownX,
                        ev.getY() - touchDownY) > 24) {
                    removeCallbacks(longPressTask);
                }
                return true;
            case MotionEvent.ACTION_UP:
                removeCallbacks(longPressTask);
                touchDown = false;
                if (selecting) {
                    selecting = false;
                    int a = selStart, b = selEnd;
                    if (listener != null && b > a)
                        listener.onSelection(a, b);
                    else clearSelection();
                    return true; // never turn a page
                }
                float xFrac = getWidth() > 0
                        ? ev.getX() / getWidth() : 0.5f;
                float yFrac = getHeight() > 0
                        ? ev.getY() / getHeight() : 0.5f;
                if (listener != null) listener.onTap(xFrac, yFrac);
                return true;
            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(longPressTask);
                touchDown = false;
                if (selecting) clearSelection();
                return true;
            default:
                return true;
        }
    }
}
