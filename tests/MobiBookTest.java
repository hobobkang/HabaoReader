import com.kang.watermelonreader.*;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/**
 * v1.29: image MOBI (comic) must stream page by page, never
 * readAll. Kang's 伊藤潤二 MOBI OOM-crashed in
 * TextBookParser.readAll and left 載入中 forever.
 *
 * Run from the project root:
 *   javac -encoding UTF-8 -cp libs/junrar-8.1.2.jar:libs/slf4j-api-1.7.36.jar:libs/commons-compress-1.21.jar:libs/xz-1.9.jar \
 *     -d /tmp/t src/com/kang/watermelonreader/BookFormats.java \
 *     src/com/kang/watermelonreader/EpubParser.java \
 *     src/com/kang/watermelonreader/TextBookParser.java \
 *     src/com/kang/watermelonreader/ComicArchive.java \
 *     src/com/kang/watermelonreader/MobiBook.java \
 *     src/com/kang/watermelonreader/Annotations.java \
 *     tests/MobiBookTest.java
 *   java -cp /tmp/t:libs/junrar-8.1.2.jar:libs/slf4j-api-1.7.36.jar:libs/commons-compress-1.21.jar:libs/xz-1.9.jar MobiBookTest
 */
public class MobiBookTest {
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        System.out.println("ok - " + msg);
    }

    static void put16(byte[] b, int off, int v) {
        b[off] = (byte) (v >> 8); b[off + 1] = (byte) v;
    }
    static void put32(byte[] b, int off, long v) {
        b[off] = (byte) (v >> 24); b[off + 1] = (byte) (v >> 16);
        b[off + 2] = (byte) (v >> 8); b[off + 3] = (byte) v;
    }

    /** Minimal uncompressed MOBI: rec0 + 1 text record + N JPEGs. */
    static byte[] makeMobi(String title, String html, int images,
                           boolean comicExth) throws Exception {
        byte[] htmlBytes = html.getBytes("UTF-8");
        byte[] titleBytes = title.getBytes("UTF-8");
        int headerLen = 0xE8;
        int exthLen = comicExth ? 12 + (8 + 4) + (8 + 8) : 0;
        int nameOff = 16 + headerLen + exthLen;
        byte[] rec0 = new byte[nameOff + titleBytes.length];
        put16(rec0, 0, 1);                       // no compression
        put32(rec0, 4, htmlBytes.length);        // text length
        put16(rec0, 8, 1);                       // text records
        put16(rec0, 12, 0);                      // no encryption
        System.arraycopy("MOBI".getBytes("ISO-8859-1"), 0, rec0, 16, 4);
        put32(rec0, 20, headerLen);
        put32(rec0, 28, 65001);                  // UTF-8
        put32(rec0, 0x54, nameOff);
        put32(rec0, 0x58, titleBytes.length);
        put32(rec0, 0x6C, 2);                    // first image record
        if (comicExth) {
            int e = 16 + headerLen;
            System.arraycopy("EXTH".getBytes("ISO-8859-1"), 0, rec0, e, 4);
            put32(rec0, e + 4, exthLen);
            put32(rec0, e + 8, 2);
            put32(rec0, e + 12, 122);            // fixed-layout
            put32(rec0, e + 16, 12);
            System.arraycopy("true".getBytes("ISO-8859-1"), 0, rec0, e + 20, 4);
            put32(rec0, e + 24, 123);            // book-type
            put32(rec0, e + 28, 16);
            System.arraycopy("comic\0\0\0".getBytes("ISO-8859-1"), 0,
                    rec0, e + 32, 8);
        }
        System.arraycopy(titleBytes, 0, rec0, nameOff, titleBytes.length);

        List<byte[]> records = new ArrayList<>();
        records.add(rec0);
        records.add(htmlBytes);
        for (int i = 0; i < images; i++) {
            byte[] jpg = new byte[64 + i];
            jpg[0] = (byte) 0xFF; jpg[1] = (byte) 0xD8; // JPEG SOI
            Arrays.fill(jpg, 2, jpg.length, (byte) (i + 1));
            records.add(jpg);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] head = new byte[78 + records.size() * 8];
        System.arraycopy("BOOKMOBI".getBytes("ISO-8859-1"), 0, head, 60, 8);
        put16(head, 76, records.size());
        int off = head.length;
        for (int i = 0; i < records.size(); i++) {
            put32(head, 78 + i * 8, off);
            off += records.get(i).length;
        }
        out.write(head);
        for (byte[] r : records) out.write(r);
        return out.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        // Image comic MOBI with EXTH comic metadata.
        StringBuilder html = new StringBuilder("<html><body>");
        for (int i = 1; i <= 10; i++)
            html.append("<p><img recindex=\"").append(i).append("\"/></p>");
        html.append("</body></html>");
        byte[] comic = makeMobi("伊藤潤二恐怖漫畫精選 - 第01卷",
                html.toString(), 10, true);
        MobiBook.Probe p = MobiBook.probe(comic);
        check(p.fixedLayout && "comic".equals(p.bookType),
                "EXTH fixed-layout/comic parsed");
        check(p.imageRecords.size() == 10, "10 image records found");
        check(MobiBook.isImageBook(p), "comic MOBI detected as image book");

        // Same shape without EXTH: little HTML per image still counts.
        byte[] comic2 = makeMobi("漫畫", html.toString(), 10, false);
        check(MobiBook.isImageBook(MobiBook.probe(comic2)),
                "image-dominant MOBI detected without EXTH");

        // Novel: lots of text, few images -> text book.
        StringBuilder novel = new StringBuilder("<html><body>");
        for (int i = 0; i < 2000; i++)
            novel.append("<p>這是小說內文段落，內容很多很多很多。</p>");
        novel.append("<img recindex=\"1\"/></body></html>");
        byte[] book = makeMobi("小說", novel.toString(), 10, false);
        check(!MobiBook.isImageBook(MobiBook.probe(book)),
                "text-heavy MOBI stays a text book");

        // Streaming extraction via FileChannel: pages + manifest.
        Path tmp = Files.createTempFile("mobi-comic", ".mobi");
        Files.write(tmp, comic);
        Path dir = Files.createTempDirectory("mobi-pages");
        List<String> pages;
        try (FileChannel ch = FileChannel.open(tmp)) {
            pages = MobiBook.extractImages(ch, dir.toFile(), null);
        }
        check(pages.size() == 10 && pages.get(0).equals("page-0000.jpg")
                && pages.get(9).equals("page-0009.jpg"),
                "pages extracted in order: " + pages);
        check(ComicArchive.readManifest(dir.toFile()).size() == 10,
                "manifest readable by comic reader");
        check(Files.size(dir.resolve("page-0009.jpg")) == 73,
                "page bytes intact");

        // Cover reads one record only.
        try (FileChannel ch = FileChannel.open(tmp)) {
            byte[] cover = MobiBook.coverBytes(ch);
            check(cover != null && cover.length == 64
                    && (cover[0] & 0xFF) == 0xFF, "cover record streamed");
        }

        // Text MOBI via channel (existing fixture) still parses,
        // including the recindex image.
        Path fixture = Paths.get("tests/fixtures/test.mobi");
        try (FileChannel ch = FileChannel.open(fixture)) {
            TextBookParser.Result r = MobiBook.parseText(ch);
            check(r.text.contains("PalmDOC 壓縮也要能正確解開")
                    && r.text.contains("[[IMG:mobi-1]]")
                    && r.images.size() == 1,
                    "text MOBI streaming parse + image");
        }

        // KF8 kindle:embed references become image markers.
        byte[] kf8 = makeMobi("KF8",
                "<html><body><p>內文</p>"
                + "<img src=\"kindle:embed:0001\"/></body></html>",
                1, false);
        TextBookParser.Result kr = TextBookParser.parse("mobi",
                new ByteArrayInputStream(kf8));
        check(kr.text.contains("[[IMG:mobi-1]]") && kr.images.size() == 1,
                "kindle:embed converted: " + kr.text.trim());

        // DRM / HUFF messages preserved through the new path.
        for (String f : new String[]{"test-drm.mobi", "test-huff.mobi"}) {
            try (FileChannel ch = FileChannel.open(
                    Paths.get("tests/fixtures", f))) {
                MobiBook.parseText(ch);
                check(false, f + " must throw");
            } catch (TextBookParser.UnsupportedBookException e) {
                check(true, f + " clear message: "
                        + e.getMessage().split("\n")[0]);
            }
        }
        System.out.println("ALL PASS");
    }
}
