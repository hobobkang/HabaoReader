package com.kang.watermelonreader;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PointF;
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.contentstream.PDFGraphicsStreamEngine;
import com.tom_roush.pdfbox.cos.COSName;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImage;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDInlineImage;
import com.tom_roush.pdfbox.text.PDFTextStripper;
import com.tom_roush.pdfbox.text.TextPosition;
import com.tom_roush.pdfbox.util.Matrix;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * PDF text + image extraction for reflow mode, via PdfBox-Android.
 * v1.1: collects glyph positions per page and reassembles them with
 * PdfReflow (vertical/horizontal auto-detection), instead of
 * PDFTextStripper.setSortByPosition(true) which scrambles vertical books.
 * v1.3: also collects placed raster images (Do operator + CTM) so figures
 * survive reflow; PdfReflow filters out full-page scan backgrounds, tiny
 * decorations and cross-page repeats, and inserts the rest between
 * paragraphs. Kept images are decoded and saved into the image cache dir.
 * Blocking; background thread only.
 */
public class PdfText {
    public interface Progress { void onPage(int page, int total); }

    /** Bump when the extraction algorithm changes; part of the cache name. */
    public static final int ALGORITHM_VERSION = 3;

    /** Longest edge of a cached figure bitmap, pixels. */
    private static final int MAX_IMAGE_EDGE = 1600;

    private static class GlyphCollector extends PDFTextStripper {
        final List<PdfReflow.Glyph> glyphs = new ArrayList<>();
        GlyphCollector() throws IOException {
            setSortByPosition(false); // we do our own geometric ordering
        }
        @Override protected void processTextPosition(TextPosition t) {
            float size = t.getFontSizeInPt();
            if (size <= 0) size = t.getFontSize();
            glyphs.add(new PdfReflow.Glyph(t.getUnicode(), t.getX(), t.getY(),
                    t.getWidth(), t.getHeight(), size, t.getDir()));
        }
    }

    /**
     * Collects raster images drawn on a page with their placed bounds.
     * PDFGraphicsStreamEngine registers the content-stream operators and
     * calls drawImage for both image XObjects and inline images; the CTM
     * at that moment transforms the image unit square to its placed rect
     * in PDF user space (origin bottom-left), converted here to the display
     * coordinates glyphs use (origin top-left of the crop box).
     * Images nested in form XObjects are visited with the form matrix
     * applied. Vector graphics are not collected.
     */
    private static class ImageCollector extends PDFGraphicsStreamEngine {
        final List<PdfReflow.Image> images = new ArrayList<>();
        final Map<String, PDImage> byId = new HashMap<>();
        private final int pageNumber;
        private final PDRectangle crop;
        private int counter = 0;

        ImageCollector(PDPage page, int pageNumber, PDRectangle crop) {
            super(page);
            this.pageNumber = pageNumber;
            this.crop = crop;
        }

        @Override public void drawImage(PDImage img) {
            try {
                if (!img.isStencil()) collect(img);
            } catch (Exception ignored) {
                // A broken image must not abort text extraction.
            }
        }

        private void collect(PDImage img) {
            Matrix ctm = getGraphicsState().getCurrentTransformationMatrix();
            PointF[] corners = {
                    ctm.transformPoint(0, 0), ctm.transformPoint(1, 0),
                    ctm.transformPoint(0, 1), ctm.transformPoint(1, 1)};
            float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
            float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            for (PointF pt : corners) {
                minX = Math.min(minX, pt.x); maxX = Math.max(maxX, pt.x);
                minY = Math.min(minY, pt.y); maxY = Math.max(maxY, pt.y);
            }
            float x = minX - crop.getLowerLeftX();
            float y = crop.getUpperRightY() - maxY;
            String id = "p" + pageNumber + "_" + (counter++);
            // Fingerprint without decoding: pixel size + component depth +
            // encoded data length identifies repeats across pages.
            long dataLength = img instanceof PDImageXObject
                    ? ((PDImageXObject) img).getCOSObject().getLength()
                    : img instanceof PDInlineImage
                            ? ((PDInlineImage) img).getData().length : 0;
            String fingerprint = img.getWidth() + "x" + img.getHeight() + "x"
                    + img.getBitsPerComponent() + "_" + dataLength;
            images.add(new PdfReflow.Image(id, pageNumber, x, y,
                    maxX - minX, maxY - minY, img.getWidth(), img.getHeight(),
                    fingerprint));
            byId.put(id, img);
        }

        // Graphics callbacks we do not need (vector art is not extracted).
        @Override public void appendRectangle(PointF p0, PointF p1, PointF p2, PointF p3) {}
        @Override public void clip(android.graphics.Path.FillType fillRule) {}
        @Override public void moveTo(float x, float y) {}
        @Override public void lineTo(float x, float y) {}
        @Override public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) {}
        @Override public PointF getCurrentPoint() { return new PointF(); }
        @Override public void closePath() {}
        @Override public void endPath() {}
        @Override public void strokePath() {}
        @Override public void fillPath(android.graphics.Path.FillType fillRule) {}
        @Override public void fillAndStrokePath(android.graphics.Path.FillType fillRule) {}
        @Override public void shadingFill(COSName shadingName) {}
    }

    public static PdfReflow.Result extract(Context ctx, InputStream in,
            PdfReflow.Direction direction, Progress progress,
            File imageDir) throws Exception {
        PDFBoxResourceLoader.init(ctx.getApplicationContext());
        PDDocument doc = PDDocument.load(in);
        try {
            int total = doc.getNumberOfPages();
            List<PdfReflow.Page> pages = new ArrayList<>();
            Map<String, PDImage> imageObjects = new HashMap<>();
            for (int i = 1; i <= total; i++) {
                GlyphCollector collector = new GlyphCollector();
                collector.setStartPage(i);
                collector.setEndPage(i);
                collector.getText(doc); // triggers processTextPosition per glyph
                PDPage pdPage = doc.getPage(i - 1);
                float w = pdPage.getMediaBox().getWidth();
                float h = pdPage.getMediaBox().getHeight();
                int rot = pdPage.getRotation();
                if (rot == 90 || rot == 270) { float tmp = w; w = h; h = tmp; }
                PdfReflow.Page page = new PdfReflow.Page(i, w, h);
                page.glyphs.addAll(collector.glyphs);
                try {
                    ImageCollector imageCollector =
                            new ImageCollector(pdPage, i, pdPage.getCropBox());
                    imageCollector.processPage(pdPage);
                    page.images.addAll(imageCollector.images);
                    imageObjects.putAll(imageCollector.byId);
                } catch (Exception ignored) {
                    // Images are best-effort; text extraction continues.
                }
                pages.add(page);
                if (progress != null) progress.onPage(i, total);
            }
            PdfReflow.Result result = PdfReflow.assembleDocument(pages, direction);
            result.outline = outlineOf(doc);
            if (result.glyphCount < 20 && result.keptImages.isEmpty()) {
                result.text = "__NO_TEXT_LAYER__";
                return result;
            }
            if (imageDir != null && !result.keptImages.isEmpty()) {
                saveImages(result.keptImages, imageObjects, imageDir);
            }
            return result;
        } finally {
            doc.close();
        }
    }

    /** PDF outline (bookmarks) only, for original-mode TOC.
     *  Blocking; background thread only. Empty when the PDF has
     *  no outline. */
    public static List<Annotations.TocEntry> extractOutline(
            Context ctx, InputStream in) throws Exception {
        PDFBoxResourceLoader.init(ctx.getApplicationContext());
        PDDocument doc = PDDocument.load(in);
        try {
            return outlineOf(doc);
        } finally {
            doc.close();
        }
    }

    private static List<Annotations.TocEntry> outlineOf(PDDocument doc) {
        List<Annotations.TocEntry> out = new ArrayList<>();
        try {
            PDDocumentOutline outline =
                    doc.getDocumentCatalog().getDocumentOutline();
            if (outline == null) return out;
            // Page identity -> 0-based index.
            Map<PDPage, Integer> pageIndex = new HashMap<>();
            for (int i = 0; i < doc.getNumberOfPages(); i++)
                pageIndex.put(doc.getPage(i), i);
            walkOutline(doc, outline.getFirstChild(), 0, pageIndex, out);
        } catch (Exception ignored) {
            // Outline is best-effort; reading must not fail for it.
        }
        return Annotations.dedupeToc(out);
    }

    private static void walkOutline(PDDocument doc, PDOutlineItem item,
            int level, Map<PDPage, Integer> pageIndex,
            List<Annotations.TocEntry> out) {
        for (PDOutlineItem cur = item; cur != null && out.size() < 1000;
                cur = cur.getNextSibling()) {
            String title = cur.getTitle();
            int page = -1;
            try {
                PDPage dest = cur.findDestinationPage(doc);
                if (dest != null && pageIndex.containsKey(dest))
                    page = pageIndex.get(dest);
            } catch (Exception ignored) {}
            if (title != null && !title.trim().isEmpty() && page >= 0)
                out.add(new Annotations.TocEntry(
                        title.trim(), level, -1, page));
            if (cur.hasChildren())
                walkOutline(doc, cur.getFirstChild(), level + 1,
                        pageIndex, out);
        }
    }

    /** Decodes kept figures into the cache dir as PNG. Only kept images are
     *  decoded, so full-page scans never hit the decoder. A failure leaves
     *  no file; the reader shows a placeholder box for that marker. */
    private static void saveImages(List<PdfReflow.Image> kept,
            Map<String, PDImage> objects, File imageDir) {
        //noinspection ResultOfMethodCallIgnored
        imageDir.mkdirs();
        for (PdfReflow.Image img : kept) {
            PDImage xobject = objects.get(img.id);
            if (xobject == null) continue;
            Bitmap bmp = null;
            try {
                bmp = xobject.getImage();
                if (bmp == null) continue;
                int longest = Math.max(bmp.getWidth(), bmp.getHeight());
                if (longest > MAX_IMAGE_EDGE) {
                    float scale = MAX_IMAGE_EDGE / (float) longest;
                    Bitmap scaled = Bitmap.createScaledBitmap(bmp,
                            Math.max(1, Math.round(bmp.getWidth() * scale)),
                            Math.max(1, Math.round(bmp.getHeight() * scale)), true);
                    if (scaled != bmp) { bmp.recycle(); bmp = scaled; }
                }
                try (OutputStream os = new FileOutputStream(
                        new File(imageDir, img.id + ".png"))) {
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
                }
            } catch (Throwable ignored) {
                // Includes OutOfMemoryError on huge figures: placeholder.
            } finally {
                if (bmp != null) bmp.recycle();
            }
        }
    }
}
