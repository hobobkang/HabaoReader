import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDInlineImage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.apache.pdfbox.util.Matrix;
import com.kang.watermelonreader.PdfReflow;
import java.awt.geom.Point2D;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Desktop-JVM verification harness: runs the same PdfReflow algorithm the app
 * uses, but with desktop Apache PDFBox (org.apache.pdfbox:pdfbox) instead of
 * PdfBox-Android, which cannot run on a plain JVM.
 * API differences vs the Android fork: package names
 * (org.apache.pdfbox.* vs com.tom_roush.pdfbox.*), no
 * PDFBoxResourceLoader.init() call, Matrix.transformPoint returns
 * java.awt.geom.Point2D.Float instead of android.graphics.PointF, and
 * PDImageXObject.getImage() returns BufferedImage instead of Bitmap
 * (not used here; image filtering/insertion is pure PdfReflow logic).
 * TextPosition/PDFTextStripper/PDFStreamEngine methods used here are
 * otherwise identical.
 *
 * Usage: java -cp ... DesktopReflowTest <file.pdf> [page,page,...]
 * Jars in tests/desktop-libs/ (pdfbox/fontbox/commons-logging from Maven Central).
 */
public class DesktopReflowTest {
    static class Collector extends PDFTextStripper {
        final List<PdfReflow.Glyph> glyphs = new ArrayList<>();
        Collector() throws IOException { setSortByPosition(false); }
        @Override protected void processTextPosition(TextPosition t) {
            glyphs.add(new PdfReflow.Glyph(t.getUnicode(), t.getX(), t.getY(),
                    t.getWidth(), t.getHeight(), t.getFontSizeInPt(), t.getDir()));
        }
    }

    /** Mirrors PdfText.ImageCollector on Android. */
    static class ImageCollector extends PDFGraphicsStreamEngine {
        final List<PdfReflow.Image> images = new ArrayList<>();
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
            } catch (Exception ignored) {}
        }

        private void collect(PDImage img) {
            Matrix ctm = getGraphicsState().getCurrentTransformationMatrix();
            Point2D.Float[] corners = {
                    ctm.transformPoint(0, 0), ctm.transformPoint(1, 0),
                    ctm.transformPoint(0, 1), ctm.transformPoint(1, 1)};
            float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
            float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            for (Point2D.Float pt : corners) {
                minX = Math.min(minX, pt.x); maxX = Math.max(maxX, pt.x);
                minY = Math.min(minY, pt.y); maxY = Math.max(maxY, pt.y);
            }
            String id = "p" + pageNumber + "_" + (counter++);
            long dataLength = img instanceof PDImageXObject
                    ? ((PDImageXObject) img).getCOSObject().getLength()
                    : img instanceof PDInlineImage
                            ? ((PDInlineImage) img).getData().length : 0;
            String fingerprint = img.getWidth() + "x" + img.getHeight() + "x"
                    + img.getBitsPerComponent() + "_" + dataLength;
            images.add(new PdfReflow.Image(id, pageNumber,
                    minX - crop.getLowerLeftX(), crop.getUpperRightY() - maxY,
                    maxX - minX, maxY - minY, img.getWidth(), img.getHeight(),
                    fingerprint));
        }

        @Override public void appendRectangle(Point2D p0, Point2D p1, Point2D p2, Point2D p3) {}
        @Override public void clip(int windingRule) {}
        @Override public void moveTo(float x, float y) {}
        @Override public void lineTo(float x, float y) {}
        @Override public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) {}
        @Override public Point2D getCurrentPoint() { return new Point2D.Float(); }
        @Override public void closePath() {}
        @Override public void endPath() {}
        @Override public void strokePath() {}
        @Override public void fillPath(int windingRule) {}
        @Override public void fillAndStrokePath(int windingRule) {}
        @Override public void shadingFill(COSName shadingName) {}
    }

    public static void main(String[] args) throws Exception {
        PDDocument doc = PDDocument.load(new File(args[0]));
        int total = doc.getNumberOfPages();
        List<PdfReflow.Page> pages = new ArrayList<>();
        long t0 = System.currentTimeMillis();
        int rawImages = 0;
        for (int p = 1; p <= total; p++) {
            Collector c = new Collector();
            c.setStartPage(p);
            c.setEndPage(p);
            c.getText(doc);
            PDPage pd = doc.getPage(p - 1);
            float w = pd.getMediaBox().getWidth(), h = pd.getMediaBox().getHeight();
            if (pd.getRotation() == 90 || pd.getRotation() == 270) {
                float tmp = w; w = h; h = tmp;
            }
            PdfReflow.Page page = new PdfReflow.Page(p, w, h);
            page.glyphs.addAll(c.glyphs);
            ImageCollector ic = new ImageCollector(pd, p, pd.getCropBox());
            ic.processPage(pd);
            page.images.addAll(ic.images);
            rawImages += ic.images.size();
            pages.add(page);
        }
        PdfReflow.Result r = PdfReflow.assembleDocument(pages, PdfReflow.Direction.AUTO);
        System.out.println("pages=" + total + " glyphs=" + r.glyphCount
                + " vertical=" + r.vertical + " chars=" + r.text.length()
                + " ms=" + (System.currentTimeMillis() - t0));
        System.out.println("images raw=" + rawImages + " kept=" + r.keptImages.size()
                + " skippedFullPage=" + r.imagesSkippedFullPage
                + " skippedSmall=" + r.imagesSkippedSmall
                + " skippedDuplicate=" + r.imagesSkippedDuplicate);
        for (PdfReflow.Image img : r.keptImages) {
            System.out.println("  kept " + img.id + " page=" + img.page
                    + " placed=" + Math.round(img.w) + "x" + Math.round(img.h) + "pt"
                    + " at (" + Math.round(img.x) + "," + Math.round(img.y) + ")"
                    + " pixels=" + img.pixelW + "x" + img.pixelH);
        }
        if (args.length > 1) {
            for (String pn : args[1].split(",")) {
                int p = Integer.parseInt(pn);
                String marker = "—— 第 " + p + " / " + total + " 頁 ——";
                int i = r.text.indexOf(marker);
                if (i < 0) continue;
                int j = r.text.indexOf("—— 第 ", i + marker.length());
                String seg = r.text.substring(i, j < 0 ? r.text.length() : j);
                System.out.println("==== PAGE " + p + " ====");
                System.out.println(seg.substring(0, Math.min(seg.length(), 1200)));
            }
        }
        doc.close();
    }
}
