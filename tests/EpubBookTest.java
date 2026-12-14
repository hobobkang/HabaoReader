import com.kang.watermelonreader.*;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/**
 * v1.29: image EPUB (comic) must stream page by page, never
 * read every entry into RAM. Kang's 龍狼傳 EPUB: cover stuck
 * on 載入中, opening stuck 載入中 第1/1頁.
 *
 * Run from the project root:
 *   javac -encoding UTF-8 -cp libs/junrar-8.1.2.jar:libs/slf4j-api-1.7.36.jar:libs/commons-compress-1.21.jar:libs/xz-1.9.jar \
 *     -d /tmp/t src/com/kang/watermelonreader/BookFormats.java \
 *     src/com/kang/watermelonreader/EpubParser.java \
 *     src/com/kang/watermelonreader/TextBookParser.java \
 *     src/com/kang/watermelonreader/ComicArchive.java \
 *     src/com/kang/watermelonreader/CoverExtractor.java \
 *     src/com/kang/watermelonreader/MobiBook.java \
 *     src/com/kang/watermelonreader/ReadingStats.java \
 *     src/com/kang/watermelonreader/ProgressCore.java \
 *     src/com/kang/watermelonreader/SyncCore.java \
 *     src/com/kang/watermelonreader/EpubBook.java \
 *     src/com/kang/watermelonreader/Annotations.java \
 *     tests/EpubBookTest.java
 *   java -cp /tmp/t:libs/junrar-8.1.2.jar:libs/slf4j-api-1.7.36.jar:libs/commons-compress-1.21.jar:libs/xz-1.9.jar EpubBookTest
 */
public class EpubBookTest {
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        System.out.println("ok - " + msg);
    }

    static byte[] jpg(int seed, int len) {
        byte[] b = new byte[len];
        b[0] = (byte) 0xFF; b[1] = (byte) 0xD8;
        Arrays.fill(b, 2, len, (byte) seed);
        return b;
    }

    /** Image EPUB: spine order deliberately differs from zip
     *  entry order; one page wrapped in SVG; cover declared via
     *  properties="cover-image" and also first spine page. */
    static File makeImageEpub(boolean fixedLayout) throws Exception {
        int pages = 12;
        StringBuilder manifest = new StringBuilder();
        StringBuilder spine = new StringBuilder();
        manifest.append("<item id=\"cover\" href=\"images/cover.jpg\""
                + " media-type=\"image/jpeg\""
                + " properties=\"cover-image\"/>\n");
        for (int i = 1; i <= pages; i++) {
            manifest.append("<item id=\"p").append(i)
                    .append("\" href=\"text/p").append(i)
                    .append(".xhtml\" media-type=\"application/xhtml+xml\"/>\n");
            manifest.append("<item id=\"img").append(i)
                    .append("\" href=\"images/").append(i)
                    .append(".jpg\" media-type=\"image/jpeg\"/>\n");
            spine.append("<itemref idref=\"p").append(i).append("\"/>\n");
        }
        String opf = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<package xmlns=\"http://www.idpf.org/2007/opf\""
                + " unique-identifier=\"id\" version=\"3.0\">\n"
                + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                + "<dc:title>龍狼傳卷_02</dc:title>"
                + (fixedLayout
                        ? "<meta property=\"rendition:layout\">"
                                + "pre-paginated</meta>" : "")
                + "</metadata>\n<manifest>\n" + manifest
                + "</manifest>\n<spine>\n" + spine
                + "</spine>\n</package>\n";
        File f = File.createTempFile("image-epub", ".epub");
        f.deleteOnExit();
        try (ZipOutputStream zos = new ZipOutputStream(
                new FileOutputStream(f))) {
            put(zos, "mimetype", "application/epub+zip".getBytes("UTF-8"),
                    true);
            put(zos, "META-INF/container.xml",
                    ("<?xml version=\"1.0\"?><container><rootfiles>"
                    + "<rootfile full-path=\"OEBPS/content.opf\""
                    + " media-type=\"application/oebps-package+xml\"/>"
                    + "</rootfiles></container>").getBytes("UTF-8"),
                    false);
            put(zos, "OEBPS/content.opf", opf.getBytes("UTF-8"), false);
            // Images first, reverse order: extraction must still
            // follow spine order, not zip order.
            for (int i = pages; i >= 1; i--)
                put(zos, "OEBPS/images/" + i + ".jpg",
                        jpg(i, 5000 + i), i % 2 == 0);
            put(zos, "OEBPS/images/cover.jpg", jpg(99, 4000), false);
            for (int i = 1; i <= pages; i++) {
                String body;
                if (i == 1) {
                    body = "<img src=\"../images/cover.jpg\"/>";
                } else if (i == 2) {
                    // SVG-wrapped page image.
                    body = "<svg xmlns=\"http://www.w3.org/2000/svg\""
                            + " xmlns:xlink=\"http://www.w3.org/1999/xlink\">"
                            + "<image xlink:href=\"../images/2.jpg\"/>"
                            + "</svg>";
                } else {
                    body = "<img src=\"../images/" + i + ".jpg\"/>";
                }
                put(zos, "OEBPS/text/p" + i + ".xhtml",
                        ("<?xml version=\"1.0\"?><html><body>" + body
                        + "</body></html>").getBytes("UTF-8"), false);
            }
        }
        return f;
    }

    static void put(ZipOutputStream zos, String name, byte[] data,
                    boolean stored) throws Exception {
        ZipEntry e = new ZipEntry(name);
        if (stored) {
            e.setMethod(ZipEntry.STORED);
            e.setSize(data.length);
            CRC32 crc = new CRC32();
            crc.update(data);
            e.setCrc(crc.getValue());
        }
        zos.putNextEntry(e);
        zos.write(data);
        zos.closeEntry();
    }

    static File makeTextEpub() throws Exception {
        StringBuilder chapters = new StringBuilder();
        StringBuilder manifest = new StringBuilder();
        StringBuilder spine = new StringBuilder();
        for (int i = 1; i <= 10; i++) {
            manifest.append("<item id=\"c").append(i)
                    .append("\" href=\"c").append(i)
                    .append(".xhtml\" media-type=\"application/xhtml+xml\"/>\n");
            manifest.append("<item id=\"fig").append(i)
                    .append("\" href=\"fig").append(i)
                    .append(".jpg\" media-type=\"image/jpeg\"/>\n");
            spine.append("<itemref idref=\"c").append(i).append("\"/>\n");
        }
        String opf = "<?xml version=\"1.0\"?>\n"
                + "<package xmlns=\"http://www.idpf.org/2007/opf\""
                + " version=\"3.0\"><metadata"
                + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                + "<dc:title>文字書</dc:title></metadata>"
                + "<manifest>" + manifest + "</manifest>"
                + "<spine>" + spine + "</spine></package>";
        File f = File.createTempFile("text-epub", ".epub");
        f.deleteOnExit();
        try (ZipOutputStream zos = new ZipOutputStream(
                new FileOutputStream(f))) {
            put(zos, "META-INF/container.xml",
                    ("<container><rootfiles><rootfile"
                    + " full-path=\"content.opf\"/></rootfiles>"
                    + "</container>").getBytes("UTF-8"), false);
            put(zos, "content.opf", opf.getBytes("UTF-8"), false);
            StringBuilder pb = new StringBuilder();
            for (int i = 0; i < 60; i++)
                pb.append("這是內文段落，用來確認文字書不會被誤判成漫畫。");
            String para = pb.toString();
            for (int i = 1; i <= 10; i++) {
                put(zos, "c" + i + ".xhtml",
                        ("<html><body><h1>第" + i + "章</h1><p>" + para
                        + "</p><img src=\"fig" + i + ".jpg\"/></body>"
                        + "</html>").getBytes("UTF-8"), false);
                put(zos, "fig" + i + ".jpg", jpg(i, 3000), false);
            }
        }
        return f;
    }

    public static void main(String[] args) throws Exception {
        for (boolean fixed : new boolean[]{false, true}) {
            File epub = makeImageEpub(fixed);
            try (FileChannel ch = FileChannel.open(epub.toPath())) {
                EpubBook.Probe p = EpubBook.probe(ch);
                check("龍狼傳卷_02".equals(p.title), "probe title");
                check(p.fixedLayout == fixed, "fixedLayout=" + fixed);
                check(EpubBook.isImageBook(p),
                        "image EPUB detected (fixed=" + fixed + ")");
                check(p.pageImages.size() == 12,
                        "12 spine pages, got " + p.pageImages.size());
                check(p.pageImages.get(0).endsWith("cover.jpg"),
                        "cover is first page");
                check(p.pageImages.get(1).endsWith("/2.jpg"),
                        "svg-wrapped page resolved");
                check(p.coverPath != null
                        && p.coverPath.endsWith("cover.jpg"),
                        "cover path from cover-image property");
            }
            try (FileChannel ch = FileChannel.open(epub.toPath())) {
                byte[] cover = EpubBook.coverBytes(ch);
                check(cover != null && cover.length == 4000
                        && cover[2] == 99, "cover bytes only");
            }
            File dir = Files.createTempDirectory("epub-pages")
                    .toFile();
            try (FileChannel ch = FileChannel.open(epub.toPath())) {
                List<String> pages = EpubBook.extractImages(ch, dir,
                        null);
                check(pages.size() == 12, "extracted 12 pages");
                check(ComicArchive.readManifest(dir) != null
                        && ComicArchive.readManifest(dir).size() == 12,
                        "manifest readable by comic reader");
                byte[] page2 = Files.readAllBytes(
                        new File(dir, pages.get(1)).toPath());
                check(page2.length == 5002 && page2[2] == 2,
                        "page order follows spine, not zip order");
                byte[] page12 = Files.readAllBytes(
                        new File(dir, pages.get(11)).toPath());
                check(page12.length == 5012 && page12[2] == 12,
                        "last page correct");
            }
        }

        File text = makeTextEpub();
        try (FileChannel ch = FileChannel.open(text.toPath())) {
            EpubBook.Probe p = EpubBook.probe(ch);
            check(!EpubBook.isImageBook(p),
                    "illustrated text EPUB stays text");
        }
        try (FileChannel ch = FileChannel.open(text.toPath())) {
            EpubParser.Result r = EpubBook.parseText(ch);
            check(r.text.contains("內文段落") && r.chapters == 10,
                    "streaming text parse");
        }
        // Stream parse must not retain images either.
        try (InputStream is = new FileInputStream(text)) {
            EpubParser.Result r = EpubParser.parse(is);
            check(r.text.contains("內文段落"), "stream parse ok");
        }
        System.out.println("ALL PASS");
    }
}
