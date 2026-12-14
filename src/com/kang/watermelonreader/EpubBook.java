package com.kang.watermelonreader;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import javax.xml.parsers.*;
import org.w3c.dom.*;

/**
 * Streaming EPUB reader (v1.29 fix, same class of bug as the
 * image-MOBI OOM).
 *
 * Kang's 龍狼傳 EPUB comic: cover stuck on 載入中 and opening
 * stuck on 載入中 第1/1頁. Root cause: EpubParser.parse read
 * EVERY zip entry (all page images) into a HashMap in RAM, and
 * CoverExtractor likewise read the whole file plus every image
 * entry just to find the cover. A several-hundred-MB image EPUB
 * OOMs / thrashes the cover queue (471-book shelf), and the
 * load thread dies or crawls.
 *
 * This class reads the ZIP central directory through a
 * FileChannel (positional reads; works for file:// and SAF fds,
 * no temp copy of the book) and then touches only the entries
 * it needs: container/OPF/spine XHTML for probe/text, the
 * cover entry alone for the library thumbnail, and one page
 * image at a time streamed to disk for image-dominant books
 * (comics / fixed layout), which switch to the comic reader
 * exactly like image MOBI. Pure Java, JVM-testable.
 */
public final class EpubBook {
    private EpubBook() {}

    private static final int MAX_SMALL_ENTRY = 8 * 1024 * 1024;
    private static final int MAX_COVER_BYTES = 48 * 1024 * 1024;

    // ---------- ZIP central directory over a channel ----------

    static class Entry {
        String name;
        int method;          // 0 stored, 8 deflate
        int flags;
        long compSize;
        long size;
        long localOffset;
    }

    static class Zip {
        final FileChannel ch;
        final long fileSize;
        final Map<String, Entry> entries = new LinkedHashMap<>();

        Zip(FileChannel ch) throws Exception {
            this.ch = ch;
            this.fileSize = ch.size();
            parseCentralDirectory();
        }

        private byte[] readAt(long off, int len) throws IOException {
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

        private void parseCentralDirectory() throws Exception {
            if (fileSize < 22)
                throw new IOException("不是有效的 EPUB（檔案太小）");
            int tailLen = (int) Math.min(fileSize, 22 + 65536);
            byte[] tail = readAt(fileSize - tailLen, tailLen);
            int eocd = -1;
            for (int i = tailLen - 22; i >= 0; i--) {
                if (u32(tail, i) == 0x06054b50L
                        && i + 22 + u16(tail, i + 20) == tailLen) {
                    eocd = i;
                    break;
                }
            }
            if (eocd < 0)
                throw new IOException("不是有效的 EPUB（找不到 ZIP 目錄）");
            long count = u16(tail, eocd + 10);
            long cdSize = u32(tail, eocd + 12);
            long cdOffset = u32(tail, eocd + 16);
            if (count == 0xFFFF || cdSize == 0xFFFFFFFFL
                    || cdOffset == 0xFFFFFFFFL) {
                // ZIP64: locator sits right before the EOCD.
                int loc = eocd - 20;
                if (loc < 0 || u32(tail, loc) != 0x07064b50L)
                    throw new IOException("EPUB ZIP64 目錄損壞");
                long eocd64Off = u64(tail, loc + 8);
                byte[] rec = readAt(eocd64Off, 56);
                if (rec.length < 56 || u32(rec, 0) != 0x06064b50L)
                    throw new IOException("EPUB ZIP64 目錄損壞");
                count = u64(rec, 32);
                cdSize = u64(rec, 40);
                cdOffset = u64(rec, 48);
            }
            if (count > 200000 || cdOffset < 0
                    || cdOffset + cdSize > fileSize)
                throw new IOException("EPUB ZIP 目錄損壞");
            // Central directory itself is small (names only);
            // read it in chunks so a huge entry count still
            // cannot balloon memory beyond the directory size.
            byte[] cd = readAt(cdOffset, (int) Math.min(cdSize,
                    64L * 1024 * 1024));
            int pos = 0;
            for (long i = 0; i < count; i++) {
                if (pos + 46 > cd.length
                        || u32(cd, pos) != 0x02014b50L)
                    throw new IOException("EPUB ZIP 目錄損壞");
                Entry e = new Entry();
                e.flags = u16(cd, pos + 8);
                e.method = u16(cd, pos + 10);
                e.compSize = u32(cd, pos + 20);
                e.size = u32(cd, pos + 24);
                int nameLen = u16(cd, pos + 28);
                int extraLen = u16(cd, pos + 30);
                int commentLen = u16(cd, pos + 32);
                e.localOffset = u32(cd, pos + 42);
                int nameAt = pos + 46;
                if (nameAt + nameLen + extraLen + commentLen
                        > cd.length)
                    throw new IOException("EPUB ZIP 目錄損壞");
                e.name = EpubParser.normalize(new String(cd, nameAt,
                        nameLen, StandardCharsets.UTF_8));
                // ZIP64 extra field: values in order size,
                // compSize, localOffset for fields left at max.
                int extraAt = nameAt + nameLen;
                int extraEnd = extraAt + extraLen;
                while (extraAt + 4 <= extraEnd) {
                    int tag = u16(cd, extraAt);
                    int len = u16(cd, extraAt + 2);
                    if (tag == 0x0001) {
                        int p = extraAt + 4;
                        if (e.size == 0xFFFFFFFFL) {
                            e.size = u64(cd, p); p += 8;
                        }
                        if (e.compSize == 0xFFFFFFFFL) {
                            e.compSize = u64(cd, p); p += 8;
                        }
                        if (e.localOffset == 0xFFFFFFFFL)
                            e.localOffset = u64(cd, p);
                    }
                    extraAt += 4 + len;
                }
                if (!e.name.endsWith("/"))
                    entries.put(e.name, e);
                pos = nameAt + nameLen + extraLen + commentLen;
            }
        }

        /** Stream one entry's decompressed bytes to out. */
        void copyEntry(Entry e, OutputStream out) throws Exception {
            if ((e.flags & 1) != 0)
                throw new TextBookParser.UnsupportedBookException(
                        "這本 EPUB 有 DRM／密碼保護，無法開啟。");
            byte[] head = readAt(e.localOffset, 30);
            if (head.length < 30 || u32(head, 0) != 0x04034b50L)
                throw new IOException("EPUB 檔案損壞（" + e.name + "）");
            long dataAt = e.localOffset + 30
                    + u16(head, 26) + u16(head, 28);
            InputStream raw = new ChannelSlice(ch, dataAt, e.compSize);
            InputStream in;
            if (e.method == 0) {
                in = raw;
            } else if (e.method == 8) {
                in = new InflaterInputStream(raw,
                        new Inflater(true), 65536);
            } else {
                throw new TextBookParser.UnsupportedBookException(
                        "EPUB 壓縮方式不支援（" + e.name + "）");
            }
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
        }

        /** Entry bytes, refusing anything over cap (never the
         *  whole book). Returns null when absent/oversized. */
        byte[] readEntry(String name, int cap) throws Exception {
            Entry e = entries.get(name);
            if (e == null || e.size > cap) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream(
                    (int) Math.max(0, Math.min(e.size, cap)));
            copyEntry(e, bos);
            return bos.toByteArray();
        }
    }

    /** Bounded positional-read stream over a channel slice. */
    private static class ChannelSlice extends InputStream {
        private final FileChannel ch;
        private long pos;
        private long remaining;
        ChannelSlice(FileChannel ch, long start, long length) {
            this.ch = ch;
            this.pos = start;
            this.remaining = length;
        }
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }
        @Override public int read(byte[] b, int off, int len)
                throws IOException {
            if (remaining <= 0) return -1;
            int want = (int) Math.min(len, remaining);
            ByteBuffer buf = ByteBuffer.wrap(b, off, want);
            int n = ch.read(buf, pos);
            if (n < 0) { remaining = 0; return -1; }
            pos += n;
            remaining -= n;
            return n;
        }
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }
    private static long u32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16)
                | ((b[off + 3] & 0xFFL) << 24);
    }
    private static long u64(byte[] b, int off) {
        return u32(b, off) | (u32(b, off + 4) << 32);
    }

    // ---------- probe ----------

    public static class Probe {
        public String title = "";
        public boolean fixedLayout;
        /** Image entries in the whole package. */
        public int imageCount;
        /** Spine documents. */
        public int spineCount;
        /** Visible text characters across spine documents. */
        public long textChars;
        /** Page images in spine reading order (resolved paths,
         *  cover page first when the spine includes it). */
        public final List<String> pageImages = new ArrayList<>();
        /** Cover entry path, or null. */
        public String coverPath;
        Zip zip;
        String opfDir = "";
        final Map<String, String> manifest = new HashMap<>();
        final Map<String, String> manifestType = new HashMap<>();
        final List<String> spinePaths = new ArrayList<>();
    }

    public static Probe probe(FileChannel ch) throws Exception {
        Zip zip = new Zip(ch);
        Probe p = new Probe();
        p.zip = zip;
        byte[] container = zip.readEntry(
                "META-INF/container.xml", MAX_SMALL_ENTRY);
        if (container == null)
            throw new IOException("不是有效的 EPUB：缺少 META-INF/container.xml");
        Matcher m = Pattern.compile("full-path\\s*=\\s*\"([^\"]+)\"")
                .matcher(new String(container, StandardCharsets.UTF_8));
        if (!m.find())
            throw new IOException("EPUB container.xml 找不到 OPF 路徑");
        String opfPath = EpubParser.normalize(m.group(1));
        byte[] opfBytes = zip.readEntry(opfPath, MAX_SMALL_ENTRY);
        if (opfBytes == null)
            throw new IOException("EPUB 缺少 OPF 檔案：" + opfPath);
        p.opfDir = opfPath.contains("/")
                ? opfPath.substring(0, opfPath.lastIndexOf('/') + 1)
                : "";
        Document doc = parseXml(opfBytes);
        NodeList titles = doc.getElementsByTagNameNS("*", "title");
        if (titles.getLength() > 0)
            p.title = titles.item(0).getTextContent().trim();

        Map<String, String> props = new HashMap<>();
        NodeList items = doc.getElementsByTagNameNS("*", "item");
        for (int i = 0; i < items.getLength(); i++) {
            Element el = (Element) items.item(i);
            p.manifest.put(el.getAttribute("id"),
                    el.getAttribute("href"));
            p.manifestType.put(el.getAttribute("id"),
                    el.getAttribute("media-type"));
            props.put(el.getAttribute("id"),
                    el.getAttribute("properties"));
        }
        // Fixed-layout declarations (EPUB3 rendition / EPUB2
        // fixed-layout meta) mark image-page books.
        NodeList metas = doc.getElementsByTagNameNS("*", "meta");
        String coverId = null;
        for (int i = 0; i < metas.getLength(); i++) {
            Element el = (Element) metas.item(i);
            String property = el.getAttribute("property");
            String name = el.getAttribute("name");
            String content = el.getAttribute("content");
            String text = el.getTextContent() == null ? ""
                    : el.getTextContent().trim();
            if (("rendition:layout".equals(property)
                    && "pre-paginated".equals(text))
                    || ("fixed-layout".equalsIgnoreCase(name)
                    && "true".equalsIgnoreCase(content)))
                p.fixedLayout = true;
            if ("cover".equalsIgnoreCase(name)) coverId = content;
        }
        for (String name : zip.entries.keySet())
            if (BookFormats.isImageName(name)) p.imageCount++;

        List<String> spineIds = new ArrayList<>();
        NodeList refs = doc.getElementsByTagNameNS("*", "itemref");
        for (int i = 0; i < refs.getLength(); i++)
            spineIds.add(((Element) refs.item(i))
                    .getAttribute("idref"));
        if (spineIds.isEmpty())
            throw new IOException("EPUB OPF 沒有 spine（閱讀順序）");
        p.spineCount = spineIds.size();

        for (String idref : spineIds) {
            String href = p.manifest.get(idref);
            if (href == null) continue;
            String path = EpubParser.resolve(p.opfDir, href);
            p.spinePaths.add(path);
            String type = p.manifestType.get(idref);
            if (type != null && type.startsWith("image/")) {
                if (zip.entries.containsKey(path))
                    p.pageImages.add(path);
                continue;
            }
            byte[] data = zip.readEntry(path, MAX_SMALL_ENTRY);
            if (data == null) continue;
            String html = new String(data, StandardCharsets.UTF_8);
            p.textChars += EpubParser.htmlToText(html)
                    .replace("[圖片]", "").trim().length();
            for (String img : imgRefs(html)) {
                String imgPath = resolveImg(zip, path, img);
                if (imgPath != null) p.pageImages.add(imgPath);
            }
        }
        p.coverPath = findCover(p, props, coverId, doc);
        return p;
    }

    /** Image-dominant: fixed layout, or many page images with
     *  almost no text per page (comic EPUBs wrap one image per
     *  spine document). A text book with illustrations keeps
     *  hundreds/thousands of characters per image and stays in
     *  the text reader. */
    public static boolean isImageBook(Probe p) {
        if (p.pageImages.size() < 4) return false;
        if (p.fixedLayout) return true;
        return p.pageImages.size() >= 8
                && p.textChars / Math.max(1, p.pageImages.size()) < 300;
    }

    private static List<String> imgRefs(String html) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile(
                "(?is)<(?:img|image)\\b[^>]*?\\b(?:src|href|xlink:href)"
                + "\\s*=\\s*[\"']([^\"']+)[\"']").matcher(html);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    /** Resolve an <img> reference; an SVG wrapper resolves to
     *  the raster image inside it. Null when not a real image
     *  entry (external/data URI, missing, vector-only). */
    private static String resolveImg(Zip zip, String docPath,
                                     String ref) throws Exception {
        if (ref == null) return null;
        String r = ref.trim();
        if (r.startsWith("data:") || r.contains("://")) return null;
        String dir = docPath.contains("/")
                ? docPath.substring(0, docPath.lastIndexOf('/') + 1)
                : "";
        String path = EpubParser.resolve(dir, r);
        if (BookFormats.isImageName(path)
                && zip.entries.containsKey(path))
            return path;
        if (path.toLowerCase(Locale.ROOT).endsWith(".svg")) {
            byte[] svg = zip.readEntry(path, MAX_SMALL_ENTRY);
            if (svg != null) {
                for (String inner : imgRefs(
                        new String(svg, StandardCharsets.UTF_8))) {
                    String innerPath = resolveImg(zip, path, inner);
                    if (innerPath != null) return innerPath;
                }
            }
        }
        return null;
    }

    private static String findCover(Probe p,
            Map<String, String> props, String coverId,
            Document doc) throws Exception {
        Zip zip = p.zip;
        // EPUB3 properties="cover-image".
        for (Map.Entry<String, String> e : props.entrySet()) {
            String v = e.getValue();
            if (v != null && Arrays.asList(v.split("\\s+"))
                    .contains("cover-image")) {
                String path = imagePath(p, e.getKey());
                if (path != null) return path;
            }
        }
        // EPUB2 <meta name="cover" content="item-id"/>.
        String path = imagePath(p, coverId);
        if (path != null) return path;
        // Guide reference type="cover" (image or XHTML wrapper).
        NodeList refs = doc.getElementsByTagNameNS("*", "reference");
        for (int i = 0; i < refs.getLength(); i++) {
            Element el = (Element) refs.item(i);
            if (!"cover".equalsIgnoreCase(el.getAttribute("type")))
                continue;
            String target = EpubParser.resolve(p.opfDir,
                    el.getAttribute("href"));
            if (BookFormats.isImageName(target)
                    && zip.entries.containsKey(target))
                return target;
            byte[] xhtml = zip.readEntry(target, MAX_SMALL_ENTRY);
            if (xhtml != null) {
                for (String img : imgRefs(new String(xhtml,
                        StandardCharsets.UTF_8))) {
                    String imgPath = resolveImg(zip, target, img);
                    if (imgPath != null) return imgPath;
                }
            }
        }
        // Manifest image named cover, else first spine page,
        // else first image entry in natural order.
        for (Map.Entry<String, String> e : p.manifest.entrySet()) {
            String type = p.manifestType.get(e.getKey());
            if (type != null && type.startsWith("image/")
                    && (e.getKey().toLowerCase(Locale.ROOT)
                            .contains("cover")
                    || e.getValue().toLowerCase(Locale.ROOT)
                            .contains("cover"))) {
                path = imagePath(p, e.getKey());
                if (path != null) return path;
            }
        }
        if (!p.pageImages.isEmpty()) return p.pageImages.get(0);
        List<String> images = new ArrayList<>();
        for (String name : zip.entries.keySet())
            if (BookFormats.isImageName(name)) images.add(name);
        images.sort(BookFormats.NATURAL_ORDER);
        return images.isEmpty() ? null : images.get(0);
    }

    private static String imagePath(Probe p, String id)
            throws Exception {
        if (id == null || id.isEmpty()) return null;
        String href = p.manifest.get(id);
        if (href == null) return null;
        String path = EpubParser.resolve(p.opfDir, href);
        return BookFormats.isImageName(path)
                && p.zip.entries.containsKey(path) ? path : null;
    }

    private static Document parseXml(byte[] data) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        try {
            f.setFeature("http://xml.org/sax/features/"
                    + "external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/"
                    + "external-parameter-entities", false);
        } catch (Exception ignored) {}
        return f.newDocumentBuilder()
                .parse(new ByteArrayInputStream(data));
    }

    // ---------- cover / pages / text ----------

    /** Cover image bytes reading only the cover entry (plus the
     *  small OPF/spine documents probe touches). Null = no
     *  usable cover (text cover in the library). */
    public static byte[] coverBytes(FileChannel ch) {
        try {
            Probe p = probe(ch);
            if (p.coverPath == null) return null;
            byte[] bytes = p.zip.readEntry(p.coverPath,
                    MAX_COVER_BYTES);
            return CoverExtractor.looksLikeImage(bytes) ? bytes : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Stream page images to dir as page-0000.&lt;ext&gt; ... plus a
     * pages.txt manifest (ComicArchive format, so spread
     * splitting / zoom / progress reuse unchanged). Spine order
     * is reading order; consecutive duplicates (a cover repeated
     * as page 1) collapse to one.
     */
    public static List<String> extractImages(FileChannel ch, File dir,
            ComicArchive.Progress progress) throws Exception {
        Probe p = probe(ch);
        List<String> pages = new ArrayList<>();
        for (String path : p.pageImages) {
            if (!pages.isEmpty()
                    && pages.get(pages.size() - 1).equals(path))
                continue;
            pages.add(path);
        }
        if (pages.isEmpty()) {
            // Spine carried no image refs: fall back to every
            // image entry in natural order.
            for (String name : p.zip.entries.keySet())
                if (BookFormats.isImageName(name)
                        && !BookFormats.isJunkEntry(name))
                    pages.add(name);
            pages.sort(BookFormats.NATURAL_ORDER);
        }
        if (pages.isEmpty())
            throw new TextBookParser.UnsupportedBookException(
                    "這本 EPUB 裡找不到圖片頁，無法當漫畫開啟。");
        if (!dir.exists()) dir.mkdirs();
        List<String> pageFiles = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            String entry = pages.get(i);
            String pageName = String.format(Locale.ROOT,
                    "page-%04d.%s", i, BookFormats.imageExt(entry));
            try (OutputStream os = new BufferedOutputStream(
                    new FileOutputStream(new File(dir, pageName)))) {
                p.zip.copyEntry(p.zip.entries.get(entry), os);
            }
            pageFiles.add(pageName);
            if (progress != null)
                progress.onPage(i + 1, pages.size());
        }
        try (OutputStream os = new FileOutputStream(
                new File(dir, "pages.txt"))) {
            for (String page : pageFiles)
                os.write((page + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return pageFiles;
    }

    /** Text EPUB parse touching only small entries (container /
     *  OPF / spine XHTML / nav / NCX) — page images are never
     *  read, so an illustrated book cannot OOM the text reader. */
    public static EpubParser.Result parseText(FileChannel ch)
            throws Exception {
        Zip zip = new Zip(ch);
        Map<String, byte[]> entries = new HashMap<>();
        for (Entry e : zip.entries.values()) {
            String lower = e.name.toLowerCase(Locale.ROOT);
            if (!(lower.endsWith(".xml") || lower.endsWith(".opf")
                    || lower.endsWith(".xhtml")
                    || lower.endsWith(".html")
                    || lower.endsWith(".htm")
                    || lower.endsWith(".ncx")))
                continue;
            byte[] data = zip.readEntry(e.name, MAX_SMALL_ENTRY);
            if (data != null) entries.put(e.name, data);
        }
        return EpubParser.parseEntries(entries);
    }
}
