package com.kang.watermelonreader;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;
import javax.xml.parsers.*;
import org.w3c.dom.*;

/**
 * Pure-Java cover extraction (v1.10) for the library cover view.
 * Returns raw image bytes (JPEG/PNG/GIF/WebP/BMP) or null when the
 * book has no embedded cover; the caller then draws a text cover.
 * PDF covers are rendered by the Android layer (PdfRenderer first
 * page) and comic covers come from ComicArchive.firstPageBytes, so
 * this class covers EPUB / MOBI / AZW3 / FB2 / DOCX. Never throws
 * for a malformed book: any failure is a null (text cover) so the
 * library cannot crash on a bad file. JVM-testable
 * (tests/CoverExtractorTest.java).
 */
public final class CoverExtractor {
    private CoverExtractor() {}

    /** Stable thumbnail cache key: content hash when known, else a
     *  title+size+format digest. Never derived from a device path. */
    public static String cacheKey(String hash, String title,
                                  long size, String format) {
        if (hash != null && SyncCore.isHashId(hash)) return hash;
        String seed = (title == null ? "" : title) + "|" + size
                + "|" + (format == null ? "" : format);
        return SyncCore.sha256Hex(seed.getBytes(StandardCharsets.UTF_8));
    }

    /** Cover bytes for a whole book file, or null (text cover). */
    public static byte[] extract(String format, byte[] data) {
        if (format == null || data == null || data.length == 0)
            return null;
        try {
            switch (format) {
                case "epub": return epubCover(data);
                case "fb2": return fb2Cover(data);
                case "docx": return docxCover(data);
                case "mobi": case "azw": case "azw3":
                    return mobiCover(data);
                default:
                    // txt/html/md/rtf/pdf/comics: no embedded cover
                    // here (PDF/comic handled by the Android layer).
                    return null;
            }
        } catch (Exception e) {
            return null;
        }
    }

    public static byte[] extract(String format, InputStream in)
            throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return extract(format, bos.toByteArray());
    }

    static boolean looksLikeImage(byte[] b) {
        if (b == null || b.length < 4) return false;
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return true;
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N')
            return true;
        if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return true;
        if (b[0] == 'B' && b[1] == 'M') return true;
        return b.length > 12 && b[0] == 'R' && b[1] == 'I'
                && b[8] == 'W' && b[9] == 'E';
    }

    private static Map<String, byte[]> unzip(byte[] data) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        ZipInputStream zis = new ZipInputStream(
                new BufferedInputStream(new ByteArrayInputStream(data)));
        ZipEntry e;
        byte[] buf = new byte[8192];
        while ((e = zis.getNextEntry()) != null) {
            if (e.isDirectory()) continue;
            String name = EpubParser.normalize(e.getName());
            String lower = name.toLowerCase(Locale.ROOT);
            // Only container/opf/xhtml/image/fb2 entries can hold
            // a cover; skip chapter bodies instead of inflating
            // the whole book into memory per cover.
            boolean keep = lower.endsWith(".xml")
                    || lower.endsWith(".opf")
                    || lower.endsWith(".xhtml")
                    || lower.endsWith(".html")
                    || lower.endsWith(".fb2")
                    || BookFormats.isImageName(name);
            if (!keep) continue;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            int n;
            while ((n = zis.read(buf)) > 0) bos.write(buf, 0, n);
            entries.put(name, bos.toByteArray());
        }
        zis.close();
        return entries;
    }

    private static Document parseXml(byte[] data) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        try {
            f.setFeature(
                    "http://xml.org/sax/features/external-general-entities",
                    false);
            f.setFeature(
                    "http://xml.org/sax/features/external-parameter-entities",
                    false);
        } catch (Exception ignored) {}
        return f.newDocumentBuilder()
                .parse(new ByteArrayInputStream(data));
    }

    // ---------- EPUB ----------

    private static byte[] epubCover(byte[] data) throws Exception {
        Map<String, byte[]> entries = unzip(data);
        byte[] container = entries.get("META-INF/container.xml");
        if (container == null) return firstImageEntry(entries);
        Matcher m = Pattern.compile("full-path\\s*=\\s*\"([^\"]+)\"")
                .matcher(new String(container, StandardCharsets.UTF_8));
        if (!m.find()) return firstImageEntry(entries);
        String opfPath = EpubParser.normalize(m.group(1));
        byte[] opfBytes = entries.get(opfPath);
        if (opfBytes == null) return firstImageEntry(entries);
        String opfDir = opfPath.contains("/")
                ? opfPath.substring(0, opfPath.lastIndexOf('/') + 1) : "";
        Document doc = parseXml(opfBytes);

        Map<String, String> manifest = new HashMap<>();   // id -> href
        Map<String, String> mediaType = new HashMap<>();
        String coverImageId = null;
        NodeList items = doc.getElementsByTagNameNS("*", "item");
        for (int i = 0; i < items.getLength(); i++) {
            Element el = (Element) items.item(i);
            manifest.put(el.getAttribute("id"), el.getAttribute("href"));
            mediaType.put(el.getAttribute("id"),
                    el.getAttribute("media-type"));
            String props = el.getAttribute("properties");
            if (props != null && props.contains("cover-image"))
                coverImageId = el.getAttribute("id");
        }
        // EPUB 3: properties="cover-image".
        byte[] img = imageById(entries, opfDir, manifest, coverImageId);
        if (img != null) return img;
        // EPUB 2: <meta name="cover" content="item-id"/>.
        NodeList metas = doc.getElementsByTagNameNS("*", "meta");
        for (int i = 0; i < metas.getLength(); i++) {
            Element el = (Element) metas.item(i);
            if ("cover".equalsIgnoreCase(el.getAttribute("name"))) {
                img = imageById(entries, opfDir, manifest,
                        el.getAttribute("content"));
                if (img != null) return img;
            }
        }
        // Guide: <reference type="cover" href="..."/> (image or XHTML
        // page wrapping an <img>).
        NodeList refs = doc.getElementsByTagNameNS("*", "reference");
        for (int i = 0; i < refs.getLength(); i++) {
            Element el = (Element) refs.item(i);
            if (!"cover".equalsIgnoreCase(el.getAttribute("type")))
                continue;
            String path = EpubParser.resolve(opfDir,
                    el.getAttribute("href"));
            byte[] target = entries.get(path);
            if (target == null) continue;
            if (looksLikeImage(target)) return target;
            img = firstImgInXhtml(entries, path, target);
            if (img != null) return img;
        }
        // Fallbacks: manifest image whose id/href says "cover", then
        // the first image in the manifest, then any image entry.
        for (Map.Entry<String, String> e : manifest.entrySet()) {
            String mt = mediaType.get(e.getKey());
            if (mt != null && mt.startsWith("image/")
                    && (e.getKey().toLowerCase(Locale.ROOT).contains("cover")
                    || e.getValue().toLowerCase(Locale.ROOT)
                            .contains("cover"))) {
                img = imageById(entries, opfDir, manifest, e.getKey());
                if (img != null) return img;
            }
        }
        for (Map.Entry<String, String> e : manifest.entrySet()) {
            String mt = mediaType.get(e.getKey());
            if (mt != null && mt.startsWith("image/")) {
                img = imageById(entries, opfDir, manifest, e.getKey());
                if (img != null) return img;
            }
        }
        return firstImageEntry(entries);
    }

    private static byte[] imageById(Map<String, byte[]> entries,
                                    String opfDir,
                                    Map<String, String> manifest,
                                    String id) throws Exception {
        if (id == null || id.isEmpty()) return null;
        String href = manifest.get(id);
        if (href == null) return null;
        byte[] img = entries.get(EpubParser.resolve(opfDir, href));
        return looksLikeImage(img) ? img : null;
    }

    private static byte[] firstImgInXhtml(Map<String, byte[]> entries,
                                          String xhtmlPath, byte[] xhtml)
            throws Exception {
        String html = new String(xhtml, StandardCharsets.UTF_8);
        Matcher m = Pattern.compile(
                "(?i)<img[^>]*\\bsrc\\s*=\\s*[\"']([^\"']+)[\"']")
                .matcher(html);
        if (!m.find()) {
            m = Pattern.compile(
                    "(?i)<image[^>]*\\bhref\\s*=\\s*[\"']([^\"']+)[\"']")
                    .matcher(html);
            if (!m.find()) return null;
        }
        String dir = xhtmlPath.contains("/")
                ? xhtmlPath.substring(0, xhtmlPath.lastIndexOf('/') + 1)
                : "";
        byte[] img = entries.get(EpubParser.resolve(dir, m.group(1)));
        return looksLikeImage(img) ? img : null;
    }

    private static byte[] firstImageEntry(Map<String, byte[]> entries) {
        byte[] first = null;
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!BookFormats.isImageName(e.getKey())) continue;
            if (!looksLikeImage(e.getValue())) continue;
            if (e.getKey().toLowerCase(Locale.ROOT).contains("cover"))
                return e.getValue();
            if (first == null) first = e.getValue();
        }
        return first;
    }

    // ---------- FB2 ----------

    private static byte[] fb2Cover(byte[] data) throws Exception {
        if (data.length > 4 && data[0] == 'P' && data[1] == 'K') {
            for (Map.Entry<String, byte[]> e : unzip(data).entrySet()) {
                if (e.getKey().toLowerCase(Locale.ROOT).endsWith(".fb2")) {
                    data = e.getValue();
                    break;
                }
            }
        }
        Document doc = parseXml(data);
        Map<String, byte[]> binaries = new LinkedHashMap<>();
        NodeList bins = doc.getElementsByTagNameNS("*", "binary");
        for (int i = 0; i < bins.getLength(); i++) {
            Element el = (Element) bins.item(i);
            String id = el.getAttribute("id");
            if (id.isEmpty()) continue;
            try {
                byte[] img = TextBookParser.base64Decode(
                        el.getTextContent());
                if (looksLikeImage(img)) binaries.put(id, img);
            } catch (Exception ignored) {}
        }
        if (binaries.isEmpty()) return null;
        // <description><title-info><coverpage><image l:href="#id"/>
        NodeList covers = doc.getElementsByTagNameNS("*", "coverpage");
        for (int i = 0; i < covers.getLength(); i++) {
            NodeList imgs = ((Element) covers.item(i))
                    .getElementsByTagNameNS("*", "image");
            for (int j = 0; j < imgs.getLength(); j++) {
                String href = fb2Href((Element) imgs.item(j));
                byte[] img = binaries.get(href);
                if (img != null) return img;
            }
        }
        for (Map.Entry<String, byte[]> e : binaries.entrySet())
            if (e.getKey().toLowerCase(Locale.ROOT).contains("cover"))
                return e.getValue();
        return binaries.values().iterator().next();
    }

    private static String fb2Href(Element el) {
        String href = el.getAttributeNS(
                "http://www.w3.org/1999/xlink", "href");
        if (href == null || href.isEmpty()) href = el.getAttribute("l:href");
        if (href == null || href.isEmpty()) href = el.getAttribute("href");
        if (href != null && href.startsWith("#")) href = href.substring(1);
        return href == null ? "" : href;
    }

    // ---------- DOCX ----------

    private static byte[] docxCover(byte[] data) throws Exception {
        Map<String, byte[]> entries = unzip(data);
        List<String> media = new ArrayList<>();
        for (String name : entries.keySet())
            if (name.startsWith("word/media/")
                    && BookFormats.isImageName(name)
                    && looksLikeImage(entries.get(name)))
                media.add(name);
        if (media.isEmpty()) return null;
        media.sort(BookFormats.NATURAL_ORDER);
        for (String name : media)
            if (name.toLowerCase(Locale.ROOT).contains("cover"))
                return entries.get(name);
        return entries.get(media.get(0));
    }

    // ---------- MOBI / AZW3 ----------

    private static byte[] mobiCover(byte[] data) {
        if (data.length < 78) return null;
        int recordCount = u16(data, 76);
        if (recordCount <= 0 || 78 + recordCount * 8 > data.length)
            return null;
        int[] offsets = new int[recordCount + 1];
        for (int i = 0; i < recordCount; i++)
            offsets[i] = (int) u32(data, 78 + i * 8);
        offsets[recordCount] = data.length;
        byte[] rec0 = slice(data, offsets[0], offsets[1]);
        if (rec0.length < 0x70 || !"MOBI".equals(
                new String(rec0, 16, 4, StandardCharsets.ISO_8859_1)))
            return null;
        int headerLen = (int) u32(rec0, 20);
        int firstImageIndex = (int) u32(rec0, 0x6C);
        if (firstImageIndex <= 0 || firstImageIndex >= recordCount)
            return null;
        // EXTH header follows the MOBI header in record 0. Record
        // type 201 = cover offset, 202 = thumbnail offset, both
        // relative to firstImageIndex.
        int coverOffset = -1, thumbOffset = -1;
        int exthStart = 16 + headerLen;
        if (rec0.length >= 0x84 && (u32(rec0, 0x80) & 0x40) != 0
                && exthStart + 12 <= rec0.length
                && "EXTH".equals(new String(rec0, exthStart, 4,
                        StandardCharsets.ISO_8859_1))) {
            int count = (int) u32(rec0, exthStart + 8);
            int pos = exthStart + 12;
            for (int i = 0; i < count && pos + 8 <= rec0.length; i++) {
                int type = (int) u32(rec0, pos);
                int len = (int) u32(rec0, pos + 4);
                if (len < 8 || pos + len > rec0.length) break;
                if (len >= 12 && type == 201)
                    coverOffset = (int) u32(rec0, pos + 8);
                if (len >= 12 && type == 202)
                    thumbOffset = (int) u32(rec0, pos + 8);
                pos += len;
            }
        }
        for (int off : new int[]{coverOffset, thumbOffset}) {
            if (off < 0) continue;
            int idx = firstImageIndex + off;
            if (idx < recordCount) {
                byte[] rec = slice(data, offsets[idx], offsets[idx + 1]);
                if (looksLikeImage(rec)) return rec;
            }
        }
        // Fallback: first image record.
        for (int i = firstImageIndex; i < recordCount; i++) {
            byte[] rec = slice(data, offsets[i], offsets[i + 1]);
            if (looksLikeImage(rec)) return rec;
        }
        return null;
    }

    private static int u16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static long u32(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24)
                | ((long) (b[off + 1] & 0xFF) << 16)
                | ((long) (b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static byte[] slice(byte[] data, int from, int to) {
        from = Math.max(0, Math.min(from, data.length));
        to = Math.max(from, Math.min(to, data.length));
        return Arrays.copyOfRange(data, from, to);
    }
}
