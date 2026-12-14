import com.kang.watermelonreader.PdfReflow;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Pure-JVM unit tests for the glyph reassembly algorithm.
 * Run: javac -d /tmp/t src/com/kang/watermelonreader/PdfReflow.java tests/PdfReflowTest.java
 *      java -cp /tmp/t PdfReflowTest
 */
public class PdfReflowTest {
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        System.out.println("ok - " + msg);
    }

    static void addColumn(List<PdfReflow.Glyph> gs, float x, float top, String text) {
        float y = top;
        for (char c : text.toCharArray()) {
            gs.add(new PdfReflow.Glyph(String.valueOf(c), x, y, 14.8f, 5f, 10f, 0f));
            y += 11.7f;
        }
    }

    static void addRow(List<PdfReflow.Glyph> gs, float left, float y, String text) {
        float x = left;
        for (char c : text.toCharArray()) {
            float w = PdfReflow.isCjk(c) ? 10f : 5.5f;
            if (c != ' ') gs.add(new PdfReflow.Glyph(String.valueOf(c), x, y, w, 5f, 10f, 0f));
            x += (c == ' ' ? 5f : w);
        }
    }

    static PdfReflow.Page verticalPage(int num, boolean withHeader) {
        PdfReflow.Page page = new PdfReflow.Page(num, 420, 595);
        List<PdfReflow.Glyph> gs = page.glyphs;
        if (withHeader) addRow(gs, 280, 50, "測試書的書名頁首");
        // Paragraph 1: three full columns, right to left.
        addColumn(gs, 352, 136, "第一段的第一欄文字內容繼續寫下去直到欄位底部為止啊");
        addColumn(gs, 332, 136, "第一段的第二欄接著上一欄繼續把句子說完然後結束。");
        // Paragraph 2: indented first column (top lower), short last column.
        addColumn(gs, 312, 159, "第二段縮排開始這一欄的內容也寫滿到接近底部的位置");
        addColumn(gs, 292, 136, "第二段結束。");
        // Page number at the bottom.
        addRow(gs, 380, 566, String.valueOf(num));
        Collections.shuffle(gs, new Random(42 + num)); // scramble stream order
        return page;
    }

    static PdfReflow.Page horizontalPage(int num) {
        PdfReflow.Page page = new PdfReflow.Page(num, 595, 842);
        List<PdfReflow.Glyph> gs = page.glyphs;
        addRow(gs, 72, 100, "這是橫式排版的第一行文字內容繼續寫下去");
        addRow(gs, 72, 116, "第二行接著上一行把句子說完然後結束。");
        addRow(gs, 92, 148, "新段落縮排開始，包含 English words 測試");
        addRow(gs, 72, 164, "以及 hyphen-");
        addRow(gs, 72, 180, "ation 的合併。");
        Collections.shuffle(gs, new Random(7 + num));
        return page;
    }

    public static void main(String[] args) {
        // --- vertical detection + reassembly, scrambled glyph order ---
        List<PdfReflow.Page> vpages = new ArrayList<>();
        for (int i = 1; i <= 4; i++) vpages.add(verticalPage(i, true));
        PdfReflow.Result vr = PdfReflow.assembleDocument(vpages, PdfReflow.Direction.AUTO);
        check(vr.vertical, "vertical book detected as vertical");
        check(vr.text.contains("第一段的第一欄文字內容繼續寫下去直到欄位底部為止啊"
                + "第一段的第二欄接著上一欄繼續把句子說完然後結束。"),
                "vertical columns merged in right-to-left order");
        check(vr.text.contains("結束。\n\n第二段縮排開始"), "vertical paragraph break by indent");
        check(!vr.text.contains("測試書的書名頁首"), "running header removed");
        check(vr.text.contains("—— 第 1 / 4 頁 ——"), "page marker kept");

        // --- horizontal detection + reassembly ---
        List<PdfReflow.Page> hpages = new ArrayList<>();
        hpages.add(horizontalPage(1));
        PdfReflow.Result hr = PdfReflow.assembleDocument(hpages, PdfReflow.Direction.AUTO);
        check(!hr.vertical, "horizontal book detected as horizontal");
        check(hr.text.contains("這是橫式排版的第一行文字內容繼續寫下去"
                + "第二行接著上一行把句子說完然後結束。"),
                "horizontal rows merged in order");
        check(hr.text.contains("結束。\n\n新段落縮排開始"), "horizontal paragraph break by indent");
        check(hr.text.contains("English words"), "latin spaces preserved");
        check(hr.text.contains("hyphenation"), "de-hyphenation across lines");

        // --- manual override ---
        PdfReflow.Result forced = PdfReflow.assembleDocument(vpages,
                PdfReflow.Direction.VERTICAL);
        check(forced.vertical && forced.text.contains("第二段結束。"),
                "manual vertical override works");

        // --- image filtering + insertion (v1.3) ---
        // Horizontal page: para, image, caption, para; plus a full-page scan
        // background, a tiny decoration and (on page 2) a repeated logo.
        List<PdfReflow.Page> ipages = new ArrayList<>();
        PdfReflow.Page ip1 = new PdfReflow.Page(1, 595, 842);
        addRow(ip1.glyphs, 72, 100, "第一段文字在圖片之前出現繼續寫下去");
        addRow(ip1.glyphs, 72, 116, "第一段的第二行把句子說完然後結束。");
        addRow(ip1.glyphs, 72, 340, "圖一 這是圖片說明文字");
        addRow(ip1.glyphs, 92, 380, "第二段在圖片之後開始繼續寫下去");
        addRow(ip1.glyphs, 72, 396, "第二段的第二行把句子說完然後結束。");
        ip1.images.add(new PdfReflow.Image("p1_0", 1, 0, 0, 595, 842, 1700, 2400, "scan1"));
        ip1.images.add(new PdfReflow.Image("p1_1", 1, 150, 150, 300, 160, 900, 480, "fig1"));
        ip1.images.add(new PdfReflow.Image("p1_2", 1, 72, 60, 10, 10, 30, 30, "dot"));
        ip1.images.add(new PdfReflow.Image("p1_3", 1, 480, 40, 60, 40, 180, 120, "logo"));
        PdfReflow.Page ip2 = new PdfReflow.Page(2, 595, 842);
        addRow(ip2.glyphs, 72, 100, "第二頁的文字內容繼續寫下去直到結束。");
        ip2.images.add(new PdfReflow.Image("p2_0", 2, 480, 40, 60, 40, 180, 120, "logo"));
        ip2.images.add(new PdfReflow.Image("p2_1", 2, 0, 0, 590, 830, 1700, 2400, "scan2"));
        ipages.add(ip1); ipages.add(ip2);
        PdfReflow.Result ir = PdfReflow.assembleDocument(ipages,
                PdfReflow.Direction.HORIZONTAL);
        check(ir.keptImages.size() == 2, "kept figure + first logo only, got "
                + ir.keptImages.size());
        check(ir.imagesSkippedFullPage == 2, "full-page scans skipped");
        check(ir.imagesSkippedSmall == 1, "tiny decoration skipped");
        check(ir.imagesSkippedDuplicate == 1, "repeated logo deduplicated");
        int iPara1 = ir.text.indexOf("第一段文字");
        int iImg = ir.text.indexOf("[[IMG:p1_1]]");
        int iCap = ir.text.indexOf("圖一");
        int iPara2 = ir.text.indexOf("第二段在圖片之後");
        check(iPara1 >= 0 && iPara1 < iImg && iImg < iCap && iCap < iPara2,
                "horizontal image inserted between paragraphs, caption follows");
        check(!ir.text.contains("[[IMG:p1_0]]") && !ir.text.contains("[[IMG:p2_0]]"),
                "skipped images leave no marker");

        // Vertical page: image between right columns and left columns.
        PdfReflow.Page vp = new PdfReflow.Page(1, 420, 595);
        addColumn(vp.glyphs, 352, 136, "右邊第一欄的文字內容繼續寫下去直到欄位底部");
        addColumn(vp.glyphs, 332, 136, "右邊第二欄接著繼續把句子說完然後結束。");
        addColumn(vp.glyphs, 172, 159, "左邊段落縮排開始這一欄寫滿到接近底部位置");
        addColumn(vp.glyphs, 152, 136, "左邊段落結束。");
        vp.images.add(new PdfReflow.Image("p1_0", 1, 210, 180, 90, 200, 270, 600, "vfig"));
        List<PdfReflow.Page> vpages2 = new ArrayList<>();
        vpages2.add(vp);
        PdfReflow.Result vr2 = PdfReflow.assembleDocument(vpages2,
                PdfReflow.Direction.VERTICAL);
        int iRight = vr2.text.indexOf("右邊第一欄");
        int iVImg = vr2.text.indexOf("[[IMG:p1_0]]");
        int iLeft = vr2.text.indexOf("左邊段落縮排");
        check(iRight >= 0 && iRight < iVImg && iVImg < iLeft,
                "vertical image inserted between right and left columns");

        System.out.println("PDF REFLOW TEST PASS");
    }
}
