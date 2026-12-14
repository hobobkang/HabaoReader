package com.kang.watermelonreader;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.*;
import java.util.*;
import java.util.regex.*;

/**
 * Streaming MOBI/AZW3 reader (v1.29 fix).
 *
 * Kang's image MOBI comic OOM-crashed the app: the old parser read
 * the whole file into RAM (TextBookParser.readAll) plus a copy of
 * every image record, and the OutOfMemoryError killed the load
 * thread silently, leaving the 載入中 placeholder forever.
 *
 * This class never holds the whole book: records are read one at a
 * time through a FileChannel (positional reads, works for file://
 * and SAF fds). Image-dominant books (comics / fixed layout) are
 * detected by probe() and their image records are streamed to disk
 * page by page for the comic reader; text books decompress text
 * records one by one and load only the images the HTML references.
 * Pure Java, JVM-testable.
 */
public final class MobiBook {
    private MobiBook() {}

    /** Random access to the book bytes without loading them all. */
    interface Access {
        long length() throws IOException;
        /** Exactly len bytes at off, fewer at EOF. */
        byte[] read(long off, int len) throws IOException;
    }

    static Access channelAccess(final FileChannel ch) {
        return new Access() {
            public long length() throws IOException { return ch.size(); }
            public byte[] read(long off, int len) throws IOException {
                ByteBuffer buf = ByteBuffer.allocate(len);
                long pos = off;
                while (buf.hasRemaining()) {
                    int n = ch.read(buf, pos);
                    if (n < 0) break;
                    pos += n;
                }
                if (buf.position() == len) return buf.array();
                return Arrays.copyOf(buf.array(), buf.position());
            }
        };
    }

    static Access bytesAccess(final byte[] data) {
        return new Access() {
            public long length() { return data.length; }
            public byte[] read(long off, int len) {
                int from = (int) Math.max(0, Math.min(off, data.length));
                int to = (int) Math.max(from,
                        Math.min(off + len, data.length));
                return Arrays.copyOfRange(data, from, to);
            }
        };
    }

    /** Header facts gathered without reading the book body. */
    public static class Probe {
        public String title = "";
        public int compression;
        public int encryption;
        public long textLength;        // uncompressed HTML bytes
        public int textRecordCount;
        public int recordCount;
        public int firstImageIndex = -1;
        public boolean fixedLayout;    // EXTH 122
        public String bookType = "";   // EXTH 123, e.g. "comic"
        public int coverOffset = -1;   // EXTH 201, from firstImageIndex
        /** Record indices that hold images, in file order. */
        public final List<Integer> imageRecords = new ArrayList<>();
        long[] offsets;                // recordCount + 1 entries
        int encoding = 1252;
        int extraDataFlags;
    }

    public static Probe probe(FileChannel ch) throws Exception {
        return probe(channelAccess(ch));
    }

    public static Probe probe(byte[] data) throws Exception {
        return probe(bytesAccess(data));
    }

    static Probe probe(Access a) throws Exception {
        long size = a.length();
        if (size < 78)
            throw new TextBookParser.UnsupportedBookException(
                    "不是有效的 MOBI 檔案（檔案太小）");
        byte[] head = a.read(0, 78);
        String type = new String(head, 60, 8, StandardCharsets.ISO_8859_1);
        if (!type.startsWith("BOOKMOBI") && !type.startsWith("TEXtREAd")
                && !type.contains("MOBI"))
            throw new TextBookParser.UnsupportedBookException(
                    "不是有效的 MOBI/AZW3 檔案（缺少 BOOKMOBI 標記）");
        Probe p = new Probe();
        p.recordCount = u16(head, 76);
        if (p.recordCount <= 0 || 78L + p.recordCount * 8L > size)
            throw new TextBookParser.UnsupportedBookException(
                    "MOBI 檔案結構損壞");
        byte[] table = a.read(78, p.recordCount * 8);
        p.offsets = new long[p.recordCount + 1];
        for (int i = 0; i < p.recordCount; i++)
            p.offsets[i] = u32(table, i * 8);
        p.offsets[p.recordCount] = size;

        byte[] rec0 = readRecord(a, p, 0, 1024 * 1024);
        if (rec0.length < 16)
            throw new TextBookParser.UnsupportedBookException(
                    "MOBI 檔案結構損壞");
        p.compression = u16(rec0, 0);
        p.textLength = u32(rec0, 4);
        p.textRecordCount = u16(rec0, 8);
        p.encryption = u16(rec0, 12);
        if (rec0.length >= 20 && "MOBI".equals(
                new String(rec0, 16, 4, StandardCharsets.ISO_8859_1))) {
            int headerLen = (int) u32(rec0, 20);
            if (rec0.length >= 32) p.encoding = (int) u32(rec0, 28);
            if (rec0.length >= 0x70)
                p.firstImageIndex = (int) u32(rec0, 0x6C);
            if (headerLen >= 0xE4 && rec0.length >= 0xF4)
                p.extraDataFlags = u16(rec0, 0xF2);
            if (rec0.length >= 0x5C) {
                int nameOff = (int) u32(rec0, 0x54);
                int nameLen = (int) u32(rec0, 0x58);
                if (nameOff > 0 && nameLen > 0
                        && nameOff + nameLen <= rec0.length) {
                    p.title = new String(rec0, nameOff, nameLen,
                            p.encoding == 65001 ? StandardCharsets.UTF_8
                                    : Charset.forName("windows-1252"))
                            .trim();
                }
            }
            parseExth(rec0, headerLen, p);
        }
        // Image pool: records from firstImageIndex whose head is an
        // image signature. Only 16 head bytes per record are read,
        // so probing a 300 MB comic costs a few hundred small reads.
        if (p.firstImageIndex > 0 && p.firstImageIndex < p.recordCount) {
            for (int i = p.firstImageIndex; i < p.recordCount; i++) {
                byte[] h = a.read(p.offsets[i], 16);
                if (looksLikeImage(h)) p.imageRecords.add(i);
            }
        }
        return p;
    }

    /** EXTH block right after the MOBI header in record 0. */
    private static void parseExth(byte[] rec0, int headerLen, Probe p) {
        int exthOff = 16 + headerLen;
        if (headerLen <= 0 || exthOff + 12 > rec0.length) return;
        if (!"EXTH".equals(new String(rec0, exthOff, 4,
                StandardCharsets.ISO_8859_1))) return;
        int exthLen = (int) u32(rec0, exthOff + 4);
        int count = (int) u32(rec0, exthOff + 8);
        int pos = exthOff + 12;
        int end = Math.min(rec0.length, exthOff + Math.max(exthLen, 12));
        for (int i = 0; i < count && pos + 8 <= end; i++) {
            int recType = (int) u32(rec0, pos);
            int recLen = (int) u32(rec0, pos + 4);
            if (recLen < 8 || pos + recLen > end + 8) break;
            int dataOff = pos + 8;
            int dataLen = Math.min(recLen - 8, end - dataOff);
            if (dataLen >= 0) {
                switch (recType) {
                    case 122: // fixed-layout
                        p.fixedLayout = "true".equalsIgnoreCase(
                                new String(rec0, dataOff, dataLen,
                                        StandardCharsets.ISO_8859_1).trim());
                        break;
                    case 123: // book-type
                        p.bookType = new String(rec0, dataOff, dataLen,
                                StandardCharsets.ISO_8859_1).trim();
                        break;
                    case 201: // cover offset from firstImageIndex
                        if (dataLen >= 4) p.coverOffset = (int) u32(rec0, dataOff);
                        break;
                    default: break;
                }
            }
            pos += recLen;
        }
    }

    /**
     * Image-dominant book: read it page by page in the comic
     * reader instead of reflowing near-empty HTML. Fixed-layout /
     * book-type=comic metadata wins; otherwise many images with
     * very little HTML per image (a comic page is one &lt;img&gt;
     * tag, a novel chapter is kilobytes of text) counts.
     */
    public static boolean isImageBook(Probe p) {
        int images = p.imageRecords.size();
        if (images < 8) return false;
        if (p.fixedLayout || "comic".equalsIgnoreCase(p.bookType))
            return true;
        return p.textLength < images * 2000L;
    }

    /**
     * Stream image records to dir as page-0000.&lt;ext&gt; ... plus a
     * pages.txt manifest, the ComicArchive.extract contract, so the
     * comic reader (spread split, zoom, page progress) reuses it
     * unchanged. One record in RAM at a time.
     */
    public static List<String> extractImages(FileChannel ch, File dir,
            ComicArchive.Progress progress) throws Exception {
        return extractImages(channelAccess(ch), dir, progress);
    }

    static List<String> extractImages(Access a, File dir,
            ComicArchive.Progress progress) throws Exception {
        Probe p = probe(a);
        checkReadable(p);
        if (p.imageRecords.isEmpty())
            throw new TextBookParser.UnsupportedBookException(
                    "這本 MOBI 裡找不到圖片頁，無法當漫畫開啟。");
        if (!dir.exists()) dir.mkdirs();
        List<String> pageFiles = new ArrayList<>();
        for (int i = 0; i < p.imageRecords.size(); i++) {
            int rec = p.imageRecords.get(i);
            byte[] head = a.read(p.offsets[rec], 16);
            String pageName = String.format(Locale.ROOT,
                    "page-%04d.%s", i, imageExt(head));
            File dest = new File(dir, pageName);
            try (OutputStream os = new BufferedOutputStream(
                    new FileOutputStream(dest))) {
                long pos = p.offsets[rec];
                long end = p.offsets[rec + 1];
                while (pos < end) {
                    int chunk = (int) Math.min(65536, end - pos);
                    byte[] buf = a.read(pos, chunk);
                    if (buf.length == 0) break;
                    os.write(buf);
                    pos += buf.length;
                }
            }
            pageFiles.add(pageName);
            if (progress != null)
                progress.onPage(i + 1, p.imageRecords.size());
        }
        try (OutputStream os = new FileOutputStream(
                new File(dir, "pages.txt"))) {
            for (String page : pageFiles)
                os.write((page + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return pageFiles;
    }

    /** Cover image bytes (EXTH cover, else first image), or null.
     *  Reads one record only — safe on huge comic MOBIs. */
    public static byte[] coverBytes(FileChannel ch) {
        try {
            Access a = channelAccess(ch);
            Probe p = probe(a);
            if (p.imageRecords.isEmpty()) return null;
            int rec = p.imageRecords.get(0);
            if (p.coverOffset >= 0 && p.firstImageIndex > 0) {
                int coverRec = p.firstImageIndex + p.coverOffset;
                if (p.imageRecords.contains(coverRec)) rec = coverRec;
            }
            return readRecord(a, p, rec, 32 * 1024 * 1024);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Text-book parse, streaming: text records decompressed one by
     * one, only HTML-referenced images loaded (capped), the rest
     * of the file never enters RAM.
     */
    public static TextBookParser.Result parseText(FileChannel ch)
            throws Exception {
        return parseText(channelAccess(ch));
    }

    static TextBookParser.Result parseText(Access a) throws Exception {
        Probe p = probe(a);
        checkReadable(p);
        if (p.textLength > 64L * 1024 * 1024)
            throw new TextBookParser.UnsupportedBookException(
                    "這本 MOBI 文字量過大，無法開啟。");
        Charset textCharset = p.encoding == 65001
                ? StandardCharsets.UTF_8 : Charset.forName("windows-1252");
        ByteArrayOutputStream htmlBytes = new ByteArrayOutputStream(
                (int) Math.min(Math.max(p.textLength, 8192), 1 << 24));
        int lastText = Math.min(p.textRecordCount, p.recordCount - 1);
        for (int i = 1; i <= lastText; i++) {
            byte[] rec = readRecord(a, p, i, 4 * 1024 * 1024);
            rec = TextBookParser.stripMobiExtraData(rec, p.extraDataFlags);
            htmlBytes.write(p.compression == 1
                    ? rec : palmdocDecompress(rec));
        }
        String html = new String(htmlBytes.toByteArray(), textCharset);
        if (html.trim().isEmpty())
            throw new TextBookParser.UnsupportedBookException(
                    "MOBI 解析不到文字內容");

        // Image references: old MOBI recindex="n" (1-based into the
        // image pool) and KF8 kindle:embed:XXXX (base32, 1-based).
        Map<String, Integer> wanted = new LinkedHashMap<>(); // id -> pool idx
        Matcher im = Pattern.compile(
                "(?i)<img[^>]*recindex\\s*=\\s*\"?0*(\\d+)\"?[^>]*>")
                .matcher(html);
        StringBuffer buf = new StringBuffer();
        while (im.find()) {
            int idx = Integer.parseInt(im.group(1));
            String id = "mobi-" + idx;
            if (idx >= 1) wanted.put(id, idx);
            im.appendReplacement(buf, Matcher.quoteReplacement(
                    "\n[[IMG:" + id + "]]\n"));
        }
        im.appendTail(buf);
        html = buf.toString();
        Matcher km = Pattern.compile(
                "(?i)<img[^>]*src\\s*=\\s*\"kindle:embed:([0-9A-Za-z]+)\""
                        + "[^>]*>").matcher(html);
        buf = new StringBuffer();
        while (km.find()) {
            int idx = 0;
            try { idx = Integer.parseInt(km.group(1), 32); }
            catch (NumberFormatException ignored) {}
            if (idx < 1) idx = 1;
            String id = "mobi-" + idx;
            wanted.put(id, idx);
            km.appendReplacement(buf, Matcher.quoteReplacement(
                    "\n[[IMG:" + id + "]]\n"));
        }
        km.appendTail(buf);
        html = buf.toString();

        TextBookParser.Result r = new TextBookParser.Result();
        r.title = p.title;
        long imageBudget = 128L * 1024 * 1024;
        for (Map.Entry<String, Integer> e : wanted.entrySet()) {
            int poolIdx = e.getValue() - 1;
            if (poolIdx < 0 || poolIdx >= p.imageRecords.size()) continue;
            int rec = p.imageRecords.get(poolIdx);
            long recLen = p.offsets[rec + 1] - p.offsets[rec];
            if (recLen <= 0 || recLen > imageBudget) continue;
            byte[] img = readRecord(a, p, rec, (int) recLen);
            if (looksLikeImage(img)) {
                r.images.put(e.getKey(), img);
                imageBudget -= img.length;
            }
        }
        // Markers whose image was not loaded become [圖片].
        Matcher mm = Pattern.compile("\\[\\[IMG:([^]]+)]]").matcher(html);
        buf = new StringBuffer();
        while (mm.find()) {
            mm.appendReplacement(buf, Matcher.quoteReplacement(
                    r.images.containsKey(mm.group(1))
                            ? mm.group(0) : "[圖片]"));
        }
        mm.appendTail(buf);

        String text = EpubParser.htmlToText(buf.toString());
        StringBuilder sb = new StringBuilder();
        if (!p.title.isEmpty()) sb.append(p.title).append("\n\n");
        sb.append(text);
        r.text = TextBookParser.normalizeParagraphs(sb.toString());
        if (r.text.trim().isEmpty())
            throw new TextBookParser.UnsupportedBookException(
                    "MOBI 解析不到文字內容");
        return r;
    }

    private static void checkReadable(Probe p)
            throws TextBookParser.UnsupportedBookException {
        if (p.encryption != 0)
            throw new TextBookParser.UnsupportedBookException(
                    "這本 MOBI/AZW3 有 DRM 加密，無法開啟。\n\n"
                    + "請改用無加密的 EPUB/PDF 版本。");
        if (p.compression == 17480)
            throw new TextBookParser.UnsupportedBookException(
                    "此 MOBI 使用 HUFF/CDIC 壓縮，目前尚未支援，無法開啟。\n\n"
                    + "請先用 Calibre 轉成 EPUB 或無壓縮/PalmDOC 壓縮的 MOBI 再開啟。");
        if (p.compression != 1 && p.compression != 2)
            throw new TextBookParser.UnsupportedBookException(
                    "此 MOBI 壓縮格式（" + p.compression + "）尚未支援");
    }

    private static byte[] readRecord(Access a, Probe p, int rec, int cap)
            throws IOException {
        long len = p.offsets[rec + 1] - p.offsets[rec];
        if (len < 0) len = 0;
        if (len > cap) len = cap;
        return a.read(p.offsets[rec], (int) len);
    }

    static boolean looksLikeImage(byte[] b) {
        if (b == null || b.length < 4) return false;
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return true;
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N') return true;
        if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return true;
        if (b[0] == 'B' && b[1] == 'M') return true;
        return b.length > 12 && b[0] == 'R' && b[1] == 'I'
                && b[8] == 'W' && b[9] == 'E';
    }

    private static String imageExt(byte[] h) {
        if (h.length >= 2 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8)
            return "jpg";
        if (h.length >= 3 && (h[0] & 0xFF) == 0x89 && h[1] == 'P')
            return "png";
        if (h.length >= 3 && h[0] == 'G' && h[1] == 'I') return "gif";
        if (h.length >= 2 && h[0] == 'B' && h[1] == 'M') return "bmp";
        return "webp";
    }

    /** PalmDOC LZ77 decompression (linear; the old version copied
     *  the whole output per back-reference byte). */
    static byte[] palmdocDecompress(byte[] in) {
        byte[] out = new byte[Math.max(64, in.length * 2)];
        int outLen = 0;
        int i = 0;
        while (i < in.length) {
            int c = in[i++] & 0xFF;
            if (c == 0) {
                out = ensure(out, outLen + 1);
                out[outLen++] = 0;
            } else if (c >= 1 && c <= 8) {
                int n = Math.min(c, in.length - i);
                out = ensure(out, outLen + n);
                System.arraycopy(in, i, out, outLen, n);
                i += n;
                outLen += n;
            } else if (c <= 0x7F) {
                out = ensure(out, outLen + 1);
                out[outLen++] = (byte) c;
            } else if (c <= 0xBF) {
                if (i >= in.length) break;
                int c2 = in[i++] & 0xFF;
                int distance = ((c << 8) | c2) >> 3 & 0x7FF;
                int length = (c2 & 0x07) + 3;
                if (distance == 0 || distance > outLen) continue;
                out = ensure(out, outLen + length);
                for (int j = 0; j < length; j++) {
                    out[outLen] = out[outLen - distance];
                    outLen++;
                }
            } else {
                out = ensure(out, outLen + 2);
                out[outLen++] = ' ';
                out[outLen++] = (byte) (c ^ 0x80);
            }
        }
        return Arrays.copyOf(out, outLen);
    }

    private static byte[] ensure(byte[] buf, int need) {
        if (need <= buf.length) return buf;
        return Arrays.copyOf(buf, Math.max(need, buf.length * 2));
    }

    private static int u16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static long u32(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }
}
