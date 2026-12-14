import com.kang.watermelonreader.Annotations;
import com.kang.watermelonreader.EpubParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * TOC / bookmarks / highlights pure-logic tests (v1.21).
 * Run: javac -d /tmp/t src/com/kang/watermelonreader/Annotations.java \
 *        src/com/kang/watermelonreader/EpubParser.java tests/AnnotationsTest.java
 *      java -cp /tmp/t AnnotationsTest
 */
public class AnnotationsTest {
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        System.out.println("ok - " + msg);
    }

    static Annotations.Entry entry(String id, String kind, long upd,
            long del) {
        Annotations.Entry e = new Annotations.Entry();
        e.id = id; e.kind = kind;
        e.hash = "abc123"; e.title = "測試書"; e.format = "epub";
        e.size = 1000; e.offset = 10; e.endOffset = 20;
        e.quote = "引文"; e.createdAt = 1;
        e.updatedAt = upd; e.deletedAt = del;
        return e;
    }

    static byte[] epub(String opf, String[][] files) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ZipOutputStream z = new ZipOutputStream(bos);
        z.putNextEntry(new ZipEntry("META-INF/container.xml"));
        z.write(("<?xml version=\"1.0\"?><container><rootfiles>"
                + "<rootfile full-path=\"OEBPS/content.opf\"/>"
                + "</rootfiles></container>")
                .getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
        z.putNextEntry(new ZipEntry("OEBPS/content.opf"));
        z.write(opf.getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
        for (String[] f : files) {
            z.putNextEntry(new ZipEntry("OEBPS/" + f[0]));
            z.write(f[1].getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        z.close();
        return bos.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        // Merge: newest wins, tombstone beats stale live copy.
        List<Annotations.Entry> merged = Annotations.merge(Arrays.asList(
                entry("a", "highlight", 100, 0),
                entry("a", "highlight", 50, 200),   // deleted later
                entry("b", "bookmark", 100, 0),
                entry("b", "bookmark", 100, 100))); // tie: tombstone
        check(merged.size() == 2, "merge keeps tombstones");
        boolean allDeleted = true;
        for (Annotations.Entry m : merged) allDeleted &= m.isDeleted();
        check(allDeleted, "deletion tombstone wins (incl. tie)");
        List<Annotations.Entry> live = Annotations.forBook(merged, null,
                "abc123", "", "測試書", "epub", 1000);
        check(live.isEmpty(), "deleted annotations not listed");
        // A newer edit after deletion revives only via newer stamp.
        merged = Annotations.merge(Arrays.asList(
                entry("a", "highlight", 300, 200)));
        check(!merged.get(0).isDeleted(), "newer update beats old tombstone");

        // Book matching: hash authoritative, title evidence fallback.
        Annotations.Entry e = entry("x", "bookmark", 1, 0);
        check(Annotations.matchesBook(e, "abc123", "", "別名", "epub", 9),
                "hash match");
        check(!Annotations.matchesBook(e, "other", "", "測試書", "epub", 1000),
                "different hash rejected");
        e.hash = "";
        check(Annotations.matchesBook(e, "abc123", "", "測試書", "epub", 1000),
                "title+format+size fallback");

        // Colours: light yellow/blue/pink selectable (orange
        // removed from the picker, Kang 2026-12-13); legacy orange
        // entries still render and label, never lost.
        check(Annotations.colorArgb("yellow") == 0xFFFFF3B0, "light yellow");
        check(Annotations.colorArgb("blue") == 0xFFBDE0FE, "light blue");
        check(Annotations.colorArgb("pink") == 0xFFFFC8DD, "light pink");
        check(Annotations.COLORS.length == 3
                && !java.util.Arrays.asList(Annotations.COLORS)
                        .contains("orange"),
                "three selectable colours, orange removed");
        check(Annotations.colorArgb("orange") == 0xFFFFD8A8
                && Annotations.styleLabel("orange", "").equals("淺橘")
                && Annotations.styleLabel("orange", "underline")
                        .equals("淺橘底線"),
                "legacy orange still displays");

        // Coloured underlines: same hues, readable stroke; legacy
        // underline (color=yellow) labels as 淺黃底線.
        check(Annotations.underlineArgb("yellow") != Annotations.colorArgb("yellow")
                && Annotations.underlineArgb("blue") != Annotations.underlineArgb("pink")
                && Annotations.underlineArgb("orange") != Annotations.underlineArgb("blue"),
                "underline colours distinct");
        check(Annotations.styleLabel("blue", "underline").equals("淺藍底線"),
                "blue underline label");
        check(Annotations.styleLabel("yellow", "underline").equals("淺黃底線"),
                "legacy underline label");
        check(Annotations.styleLabel("pink", "").equals("淺粉"),
                "wash label unchanged");

        // Whole-highlight deletion: a selection touching only part
        // of a long highlight still targets the entire entry, and
        // its tombstone keeps the full range for sync.
        Annotations.Entry longHl = entry("hl", "highlight", 100, 0);
        longHl.offset = 10; longHl.endOffset = 90;
        Annotations.Entry other = entry("hl2", "highlight", 100, 0);
        other.offset = 200; other.endOffset = 220;
        List<Annotations.Entry> ov = Annotations.overlappingHighlights(
                Arrays.asList(longHl, other), 40, 45);
        check(ov.size() == 1 && ov.get(0).offset == 10
                && ov.get(0).endOffset == 90,
                "partial touch selects whole highlight");
        Annotations.Entry tomb = Annotations.tombstoneWhole(ov.get(0), 500);
        check(tomb.isDeleted() && tomb.offset == 10
                && tomb.endOffset == 90 && tomb.id.equals("hl"),
                "tombstone keeps whole range");
        List<Annotations.Entry> afterDel = Annotations.merge(Arrays.asList(
                longHl, tomb, other));
        check(Annotations.forBook(afterDel,
                Annotations.KIND_HIGHLIGHT, "abc123", "",
                "測試書", "epub", 1000).size() == 1,
                "whole deletion syncs, other highlight stays");

        // Chapter detection.
        String text = "書名\n\n第一章 開始\n內文內文內文，這是第一章的內容，繼續寫很多很多字，寫到超過四十字以上才會到下一章，繼續補字補字補字。\n\n"
                + "第二章 發展\n他說第三章的時候大家都笑了，這行是內文不是標題因為太長太長太長太長太長太長太長太長太長太長。\n\n"
                + "Chapter 3 End\nbody body body body body body body body body body body.\n\n後記\n謝謝閱讀。\n";
        List<Annotations.TocEntry> toc = Annotations.detectChapters(text);
        check(toc.size() == 4, "detect chapters count=" + toc.size());
        check(toc.get(0).title.startsWith("第一章"), "detect 第一章");
        check(text.substring(toc.get(1).offset).startsWith("第二章"),
                "chapter offset points at heading");
        check(Annotations.currentTocIndex(toc, toc.get(1).offset + 5,
                0, false) == 1, "current chapter by offset");
        check(Annotations.currentTocIndex(toc, 0, 0, false) == -1,
                "before first chapter");

        // PDF reflow page markers -> outline offsets.
        String reflow = "\n\n—— 第 1 / 3 頁 ——\n\n甲\n\n—— 第 2 / 3 頁 ——\n\n乙\n";
        Map<Integer, Integer> pages =
                Annotations.pageOffsetsFromReflowText(reflow);
        check(pages.size() == 2 && reflow.substring(pages.get(2))
                .startsWith("—— 第 2"), "page marker offsets");
        List<Annotations.TocEntry> outline = new ArrayList<>();
        outline.add(new Annotations.TocEntry("第二頁章", 0, -1, 1));
        Annotations.fillOffsetsFromPages(outline, pages);
        check(outline.get(0).offset == pages.get(2).intValue(),
                "outline page -> reflow offset");
        check(Annotations.currentTocIndex(outline, 0, 1, true) == 0,
                "current chapter by pdf page");

        // EPUB3 nav TOC with fragment.
        String opf3 = "<?xml version=\"1.0\"?>"
                + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\">"
                + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                + "<dc:title>導航書</dc:title></metadata><manifest>"
                + "<item id=\"nav\" href=\"nav.xhtml\" properties=\"nav\" media-type=\"application/xhtml+xml\"/>"
                + "<item id=\"c1\" href=\"ch1.xhtml\" media-type=\"application/xhtml+xml\"/>"
                + "<item id=\"c2\" href=\"ch2.xhtml\" media-type=\"application/xhtml+xml\"/>"
                + "</manifest><spine><itemref idref=\"c1\"/><itemref idref=\"c2\"/></spine></package>";
        byte[] epub3 = epub(opf3, new String[][]{
                {"nav.xhtml", "<html><body><nav epub:type=\"toc\"><ol>"
                        + "<li><a href=\"ch1.xhtml\">第一章</a><ol>"
                        + "<li><a href=\"ch1.xhtml#s2\">第一節</a></li></ol></li>"
                        + "<li><a href=\"ch2.xhtml\">第二章</a></li>"
                        + "</ol></nav></body></html>"},
                {"ch1.xhtml", "<html><body><h1>第一章</h1><p>內容一</p>"
                        + "<h2 id=\"s2\">第一節標題</h2><p>內容二</p></body></html>"},
                {"ch2.xhtml", "<html><body><h1>第二章</h1><p>內容三</p></body></html>"}});
        EpubParser.Result r3 = EpubParser.parse(
                new ByteArrayInputStream(epub3));
        check(r3.toc.size() == 3, "epub3 nav toc size=" + r3.toc.size());
        check(r3.toc.get(1).level == 1, "nav nested level");
        check(r3.text.substring(r3.toc.get(1).offset)
                .startsWith("第一節標題"), "nav fragment offset");
        check(r3.text.substring(r3.toc.get(2).offset)
                .startsWith("第二章"), "nav chapter offset");

        // EPUB2 NCX TOC.
        String opf2 = "<?xml version=\"1.0\"?>"
                + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"2.0\">"
                + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                + "<dc:title>NCX書</dc:title></metadata><manifest>"
                + "<item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>"
                + "<item id=\"c1\" href=\"ch1.xhtml\" media-type=\"application/xhtml+xml\"/>"
                + "</manifest><spine toc=\"ncx\"><itemref idref=\"c1\"/></spine></package>";
        byte[] epub2 = epub(opf2, new String[][]{
                {"toc.ncx", "<?xml version=\"1.0\"?>"
                        + "<ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\">"
                        + "<navMap><navPoint id=\"n1\"><navLabel><text>第一章</text></navLabel>"
                        + "<content src=\"ch1.xhtml\"/></navPoint></navMap></ncx>"},
                {"ch1.xhtml", "<html><body><h1>第一章</h1><p>內容</p></body></html>"}});
        EpubParser.Result r2 = EpubParser.parse(
                new ByteArrayInputStream(epub2));
        check(r2.toc.size() == 1 && r2.toc.get(0).title.equals("第一章"),
                "epub2 ncx toc");

        // Fallback: spine first lines when no nav/NCX.
        String opf0 = opf2.replace(" toc=\"ncx\"", "")
                .replace("<item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>", "");
        EpubParser.Result r0 = EpubParser.parse(new ByteArrayInputStream(
                epub(opf0, new String[][]{
                        {"ch1.xhtml", "<html><body><h1>第一章</h1><p>內容</p></body></html>"}})));
        check(!r0.toc.isEmpty(), "spine first-line fallback toc");

        // Bookmark ribbon current-page matching.
        {
            Annotations.Entry bm = new Annotations.Entry();
            bm.kind = Annotations.KIND_BOOKMARK;
            bm.offset = 150;
            check(Annotations.bookmarkOnTextPage(bm, 100, 200, 1000, null),
                    "bookmark inside current text page");
            check(!Annotations.bookmarkOnTextPage(bm, 200, 300, 1000, null),
                    "bookmark not on next page");
            bm.offset = 200;
            check(!Annotations.bookmarkOnTextPage(bm, 100, 200, 1000, null)
                    && Annotations.bookmarkOnTextPage(bm, 200, 300, 1000, null),
                    "bookmark at page end belongs to next page");
            bm.offset = 1000;
            check(Annotations.bookmarkOnTextPage(bm, 900, 1000, 1000, null),
                    "bookmark at text end shows on last page");
            // PDF-original bookmark (pdfPage only) in reflow text.
            Annotations.Entry pdfBm = new Annotations.Entry();
            pdfBm.kind = Annotations.KIND_BOOKMARK;
            pdfBm.pdfPage = 1;
            java.util.Map<Integer, Integer> offs =
                    Annotations.pageOffsetsFromReflowText(
                            "—— 第 1 / 2 頁 ——\n甲\n—— 第 2 / 2 頁 ——\n乙");
            int p2 = offs.get(2);
            check(Annotations.bookmarkOnTextPage(pdfBm, p2, p2 + 50,
                    1000, offs),
                    "pdf-original bookmark maps to reflow page");
            check(Annotations.pdfPageForOffset(offs, p2 + 5) == 1
                    && Annotations.pdfPageForOffset(offs, 0) == 0,
                    "reflow offset maps back to pdf page");
            pdfBm.deletedAt = 10; pdfBm.updatedAt = 1;
            check(!Annotations.bookmarkOnTextPage(pdfBm, p2, p2 + 50,
                    1000, offs),
                    "deleted bookmark never shows ribbon");
        }

        System.out.println("ANNOTATIONS TEST PASS");
    }
}
