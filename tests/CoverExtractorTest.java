import com.kang.watermelonreader.ComicArchive;
import com.kang.watermelonreader.CoverExtractor;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/**
 * JVM tests for v1.10 cover extraction. Fixtures are generated in
 * code (EPUB/FB2/DOCX/CBZ/MOBI with known cover bytes) plus the
 * repo fixtures. PDF covers are rendered by Android PdfRenderer in
 * the app, so here we only assert the pure extractor declines PDF
 * (text-cover fallback path) instead of crashing.
 * Run: javac -cp libs/junrar-8.1.2.jar:libs/commons-compress-1.21.jar:libs/xz-1.9.jar \
 *        -d /tmp/t src/com/kang/watermelonreader/*.java tests/CoverExtractorTest.java
 *      java -cp /tmp/t:libs/... CoverExtractorTest
 */
public class CoverExtractorTest {
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        System.out.println("ok - " + msg);
    }

    // 1x1 PNG.
    static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8"
            + "Xw8AAwMCAO+ip1sAAAAASUVORK5CYII=");
    static final byte[] JPG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF,
            (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F', 0, 1, 2, 3};

    static byte[] zip(Map<String, byte[]> entries) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    static Map<String, byte[]> map(Object... kv) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2)
            m.put((String) kv[i], kv[i + 1] instanceof String
                    ? ((String) kv[i + 1]).getBytes(StandardCharsets.UTF_8)
                    : (byte[]) kv[i + 1]);
        return m;
    }

    public static void main(String[] args) throws Exception {
        // --- EPUB 3 cover-image property
        String opf3 = "<?xml version=\"1.0\"?>"
                + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\">"
                + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                + "<dc:title>封面書</dc:title></metadata><manifest>"
                + "<item id=\"cov\" href=\"images/cover.png\" media-type=\"image/png\" properties=\"cover-image\"/>"
                + "<item id=\"c1\" href=\"ch1.xhtml\" media-type=\"application/xhtml+xml\"/>"
                + "</manifest><spine><itemref idref=\"c1\"/></spine></package>";
        byte[] epub3 = zip(map(
                "mimetype", "application/epub+zip",
                "META-INF/container.xml",
                "<container><rootfiles><rootfile full-path=\"OEBPS/content.opf\"/></rootfiles></container>",
                "OEBPS/content.opf", opf3,
                "OEBPS/images/cover.png", PNG,
                "OEBPS/ch1.xhtml", "<html><body>hi</body></html>"));
        check(Arrays.equals(PNG, CoverExtractor.extract("epub", epub3)),
                "EPUB3 properties=cover-image extracted");

        // --- EPUB 2 meta name=cover
        String opf2 = "<?xml version=\"1.0\"?>"
                + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"2.0\">"
                + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                + "<dc:title>舊封面書</dc:title><meta name=\"cover\" content=\"mycover\"/></metadata>"
                + "<manifest>"
                + "<item id=\"mycover\" href=\"cov.jpg\" media-type=\"image/jpeg\"/>"
                + "<item id=\"c1\" href=\"ch1.xhtml\" media-type=\"application/xhtml+xml\"/>"
                + "</manifest><spine><itemref idref=\"c1\"/></spine></package>";
        byte[] epub2 = zip(map(
                "META-INF/container.xml",
                "<container><rootfiles><rootfile full-path=\"content.opf\"/></rootfiles></container>",
                "content.opf", opf2, "cov.jpg", JPG,
                "ch1.xhtml", "<html/>"));
        check(Arrays.equals(JPG, CoverExtractor.extract("epub", epub2)),
                "EPUB2 meta cover extracted");

        // --- EPUB guide cover page wrapping an img
        String opfG = opf2.replace("<meta name=\"cover\" content=\"mycover\"/>", "")
                .replace("</package>",
                        "<guide><reference type=\"cover\" href=\"cover.xhtml\"/></guide></package>");
        byte[] epubG = zip(map(
                "META-INF/container.xml",
                "<container><rootfiles><rootfile full-path=\"content.opf\"/></rootfiles></container>",
                "content.opf", opfG, "cov.jpg", JPG,
                "cover.xhtml", "<html><body><img src=\"cov.jpg\"/></body></html>",
                "ch1.xhtml", "<html/>"));
        check(Arrays.equals(JPG, CoverExtractor.extract("epub", epubG)),
                "EPUB guide cover page img extracted");

        // --- EPUB without cover metadata: first image fallback;
        //     repo test epub has no image at all -> null (text cover)
        byte[] repoEpub = Files.readAllBytes(
                Paths.get("tests/test-book.epub"));
        check(CoverExtractor.extract("epub", repoEpub) == null,
                "EPUB without any image returns null (text cover)");

        // --- FB2 coverpage (repo fixture binary id=cover.png)
        byte[] fb2 = Files.readAllBytes(Paths.get("tests/fixtures/test.fb2"));
        byte[] fb2Cover = CoverExtractor.extract("fb2", fb2);
        check(fb2Cover != null && fb2Cover.length > 4
                && (fb2Cover[0] & 0xFF) == 0x89 && fb2Cover[1] == 'P',
                "FB2 embedded cover binary extracted");
        String fb2Cp = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<FictionBook xmlns=\"http://www.gribuser.ru/xml/fictionbook/2.0\" "
                + "xmlns:l=\"http://www.w3.org/1999/xlink\"><description><title-info>"
                + "<book-title>書</book-title><coverpage>"
                + "<image l:href=\"#real.jpg\"/></coverpage></title-info></description>"
                + "<body><section><p>x</p></section></body>"
                + "<binary id=\"other.png\" content-type=\"image/png\">"
                + Base64.getEncoder().encodeToString(PNG) + "</binary>"
                + "<binary id=\"real.jpg\" content-type=\"image/jpeg\">"
                + Base64.getEncoder().encodeToString(JPG) + "</binary>"
                + "</FictionBook>";
        check(Arrays.equals(JPG, CoverExtractor.extract("fb2",
                fb2Cp.getBytes(StandardCharsets.UTF_8))),
                "FB2 coverpage wins over other binaries");

        // --- DOCX first media image (repo fixture)
        byte[] docx = Files.readAllBytes(
                Paths.get("tests/fixtures/test.docx"));
        byte[] docxCover = CoverExtractor.extract("docx", docx);
        check(docxCover != null && docxCover.length > 4,
                "DOCX embedded image extracted as cover");

        // --- CBZ first page in natural order (repo fixture: page1)
        byte[] first = ComicArchive.firstPageBytes("cbz",
                Paths.get("tests/fixtures/test-comic.cbz").toFile());
        check(first != null && first.length > 4
                && (first[0] & 0xFF) == 0xFF && (first[1] & 0xFF) == 0xD8,
                "CBZ first page (natural order) extracted");

        // --- MOBI EXTH cover offset (synthetic PalmDB)
        byte[] mobi = syntheticMobi();
        check(Arrays.equals(JPG, CoverExtractor.extract("mobi", mobi)),
                "MOBI EXTH 201 cover offset extracted");

        // --- No-cover formats and garbage: null, never crash
        check(CoverExtractor.extract("txt",
                "hello".getBytes(StandardCharsets.UTF_8)) == null,
                "TXT has no embedded cover (text cover)");
        check(CoverExtractor.extract("pdf",
                Files.readAllBytes(Paths.get("tests/test-book.pdf")))
                == null,
                "PDF declined by pure extractor (app renders page 1)");
        check(CoverExtractor.extract("epub",
                "not a zip".getBytes(StandardCharsets.UTF_8)) == null,
                "garbage EPUB returns null, no crash");
        check(CoverExtractor.extract("mobi", new byte[10]) == null,
                "truncated MOBI returns null, no crash");

        // --- Cache key stability
        String hash = "a".repeat(64);
        check(CoverExtractor.cacheKey(hash, "書", 1, "epub").equals(hash),
                "cache key is content hash when known");
        String k1 = CoverExtractor.cacheKey("", "書", 123, "txt");
        String k2 = CoverExtractor.cacheKey(null, "書", 123, "txt");
        String k3 = CoverExtractor.cacheKey("", "書", 124, "txt");
        check(k1.equals(k2) && !k1.equals(k3) && k1.length() == 64,
                "cache key stable per title+size+format");

        System.out.println("ALL TESTS PASSED");
    }

    /** Minimal MOBI: record0 with EXTH cover offset 1 (second image
     *  record is the cover), image records PNG then JPG. */
    static byte[] syntheticMobi() throws Exception {
        int headerLen = 0xE8;
        ByteArrayOutputStream rec0 = new ByteArrayOutputStream();
        rec0.write(new byte[16]);                    // PalmDOC header
        rec0.write("MOBI".getBytes(StandardCharsets.ISO_8859_1));
        writeU32(rec0, headerLen);
        rec0.write(new byte[0x6C - 24]);             // up to 0x6C
        writeU32(rec0, 3);                           // firstImageIndex=3
        rec0.write(new byte[0x80 - 0x70]);           // up to EXTH flags
        writeU32(rec0, 0x40);                        // EXTH present
        rec0.write(new byte[16 + headerLen - 0x84]); // rest of MOBI hdr
        // EXTH: one record, type 201, value 1.
        rec0.write("EXTH".getBytes(StandardCharsets.ISO_8859_1));
        writeU32(rec0, 12 + 12);
        writeU32(rec0, 1);
        writeU32(rec0, 201);
        writeU32(rec0, 12);
        writeU32(rec0, 1);
        byte[][] records = {rec0.toByteArray(),
                "text".getBytes(StandardCharsets.UTF_8),
                "text2".getBytes(StandardCharsets.UTF_8), PNG, JPG};
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] header = new byte[78];
        System.arraycopy("BOOKMOBI".getBytes(StandardCharsets.ISO_8859_1),
                0, header, 60, 8);
        header[76] = (byte) (records.length >> 8);
        header[77] = (byte) records.length;
        out.write(header);
        int offset = 78 + records.length * 8;
        for (byte[] r : records) {
            writeU32(out, offset);
            writeU32(out, 0);
            offset += r.length;
        }
        for (byte[] r : records) out.write(r);
        return out.toByteArray();
    }

    static void writeU32(ByteArrayOutputStream out, long v) {
        out.write((int) (v >> 24) & 0xFF);
        out.write((int) (v >> 16) & 0xFF);
        out.write((int) (v >> 8) & 0xFF);
        out.write((int) v & 0xFF);
    }
}
