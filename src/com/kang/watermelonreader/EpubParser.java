package com.kang.watermelonreader;

import java.io.*;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;
import javax.xml.parsers.*;
import org.w3c.dom.*;

/**
 * Pure-Java EPUB parser (no Android dependencies) so it can be unit-tested on a JVM.
 * Supports unencrypted EPUB 2/3: container.xml -> OPF -> manifest/spine -> XHTML to text.
 * Images are replaced by a placeholder; DRM-protected books are not supported.
 */
public class EpubParser {
    public static class Result {
        public String title = "";
        public String text = "";
        public int chapters = 0;
        /** TOC from EPUB3 nav / EPUB2 NCX; spine first-lines as
         *  fallback. Offsets are into {@link #text}. */
        public List<Annotations.TocEntry> toc = new ArrayList<>();
    }

    public static Result parse(InputStream in) throws Exception {
        Map<String, byte[]> entries = new HashMap<>();
        ZipInputStream zis = new ZipInputStream(new BufferedInputStream(in));
        ZipEntry e;
        byte[] buf = new byte[8192];
        while ((e = zis.getNextEntry()) != null) {
            if (e.isDirectory()) continue;
            String name = normalize(e.getName());
            // Never retain image entries: an image EPUB comic is
            // hundreds of MB of pages and holding them all OOMs
            // (Kang 龍狼傳). Text conversion only needs the
            // small XML/XHTML entries; EpubBook streams pages.
            String lower = name.toLowerCase(Locale.ROOT);
            if (!(lower.endsWith(".xml") || lower.endsWith(".opf")
                    || lower.endsWith(".xhtml")
                    || lower.endsWith(".html")
                    || lower.endsWith(".htm")
                    || lower.endsWith(".ncx")))
                continue;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            int n;
            while ((n = zis.read(buf)) > 0) bos.write(buf, 0, n);
            entries.put(name, bos.toByteArray());
        }
        zis.close();
        return parseEntries(entries);
    }

    /** Parse from already-collected small entries (EpubBook
     *  channel reads). Image entries are neither needed nor
     *  expected here. */
    public static Result parseEntries(Map<String, byte[]> entries)
            throws Exception {
        if (entries.containsKey("META-INF/encryption.xml")) {
            // May still be font obfuscation only; we try anyway and fail later if unreadable.
        }
        byte[] container = entries.get("META-INF/container.xml");
        if (container == null) throw new IOException("不是有效的 EPUB：缺少 META-INF/container.xml");
        String containerXml = new String(container, StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("full-path\\s*=\\s*\"([^\"]+)\"").matcher(containerXml);
        if (!m.find()) throw new IOException("EPUB container.xml 找不到 OPF 路徑");
        String opfPath = normalize(m.group(1));
        byte[] opfBytes = entries.get(opfPath);
        if (opfBytes == null) throw new IOException("EPUB 缺少 OPF 檔案：" + opfPath);
        String opfDir = opfPath.contains("/") ? opfPath.substring(0, opfPath.lastIndexOf('/') + 1) : "";

        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        Document doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(opfBytes));

        Result r = new Result();
        NodeList titles = doc.getElementsByTagNameNS("*", "title");
        if (titles.getLength() > 0) r.title = titles.item(0).getTextContent().trim();

        Map<String, String> manifest = new HashMap<>();
        Map<String, String> manifestProps = new HashMap<>();
        NodeList items = doc.getElementsByTagNameNS("*", "item");
        for (int i = 0; i < items.getLength(); i++) {
            Element el = (Element) items.item(i);
            manifest.put(el.getAttribute("id"), el.getAttribute("href"));
            manifestProps.put(el.getAttribute("id"),
                    el.getAttribute("properties"));
        }
        List<String> spine = new ArrayList<>();
        String ncxId = "";
        NodeList spines = doc.getElementsByTagNameNS("*", "spine");
        if (spines.getLength() > 0)
            ncxId = ((Element) spines.item(0)).getAttribute("toc");
        NodeList refs = doc.getElementsByTagNameNS("*", "itemref");
        for (int i = 0; i < refs.getLength(); i++) {
            spine.add(((Element) refs.item(i)).getAttribute("idref"));
        }
        if (spine.isEmpty()) throw new IOException("EPUB OPF 沒有 spine（閱讀順序）");

        StringBuilder sb = new StringBuilder();
        if (!r.title.isEmpty()) sb.append(r.title).append("\n\n");
        // Spine path -> char offset / raw html / converted text,
        // for mapping nav/NCX hrefs (+fragments) into the text.
        Map<String, Integer> spineOffsets = new LinkedHashMap<>();
        Map<String, String> spineHtml = new HashMap<>();
        List<Annotations.TocEntry> fallbackToc = new ArrayList<>();
        for (String idref : spine) {
            String href = manifest.get(idref);
            if (href == null) continue;
            String path = resolve(opfDir, href);
            byte[] data = entries.get(path);
            if (data == null) continue;
            String html = new String(data, StandardCharsets.UTF_8);
            String text = htmlToText(html);
            if (text.trim().isEmpty()) continue;
            r.chapters++;
            int start = sb.length();
            spineOffsets.put(path, start);
            spineHtml.put(path, html);
            String firstLine = text.trim().split("\n")[0].trim();
            if (firstLine.length() >= 1 && firstLine.length() <= 60)
                fallbackToc.add(new Annotations.TocEntry(
                        firstLine, 0, start, -1));
            sb.append(text.trim()).append("\n\n");
        }
        r.text = sb.toString().trim() + "\n";
        r.toc = parseToc(entries, opfDir, manifest, manifestProps,
                ncxId, spineOffsets, spineHtml, r.text);
        if (r.toc.isEmpty()) r.toc = fallbackToc;
        r.toc = Annotations.dedupeToc(r.toc);
        if (r.text.trim().isEmpty() || r.chapters == 0)
            throw new IOException("EPUB 解析不到文字內容（可能是 DRM 保護或格式不支援）");
        return r;
    }

    static String normalize(String p) {
        return p.replace('\\', '/').replaceAll("^/+", "");
    }

    static String resolve(String dir, String href) throws Exception {
        String h = href.split("#")[0];
        try { h = URLDecoder.decode(h, "UTF-8"); } catch (Exception ignored) {}
        String joined = normalize(dir + h);
        // Resolve ../ and ./
        Deque<String> parts = new ArrayDeque<>();
        for (String part : joined.split("/")) {
            if (part.equals(".") || part.isEmpty()) continue;
            if (part.equals("..")) { if (!parts.isEmpty()) parts.pollLast(); }
            else parts.addLast(part);
        }
        StringBuilder sb = new StringBuilder();
        for (String part : parts) { if (sb.length() > 0) sb.append('/'); sb.append(part); }
        return sb.toString();
    }

    public static String htmlToText(String html) {
        String s = html;
        s = Pattern.compile("(?is)<script.*?</script>").matcher(s).replaceAll("");
        s = Pattern.compile("(?is)<style.*?</style>").matcher(s).replaceAll("");
        s = Pattern.compile("(?is)<head.*?</head>").matcher(s).replaceAll("");
        s = Pattern.compile("(?i)<br\\s*/?>").matcher(s).replaceAll("\n");
        s = Pattern.compile("(?i)<img[^>]*>").matcher(s).replaceAll("\n[圖片]\n");
        s = Pattern.compile("(?i)</(p|div|h[1-6]|li|tr|blockquote|section|article|chapter)>")
                .matcher(s).replaceAll("\n\n");
        s = Pattern.compile("(?i)<(p|div|h[1-6]|li|blockquote)[^>]*>").matcher(s).replaceAll("\n");
        s = s.replaceAll("<[^>]+>", "");
        s = decodeEntities(s);
        // Collapse whitespace: trim each line, max one blank line.
        String[] lines = s.split("\n");
        StringBuilder out = new StringBuilder();
        int blank = 0;
        for (String line : lines) {
            String t = line.replaceAll("[ \\t\\u00A0\\u3000]+", " ").trim();
            if (t.isEmpty()) {
                if (++blank <= 1 && out.length() > 0) out.append("\n");
            } else {
                blank = 0;
                out.append(t).append("\n");
            }
        }
        return out.toString();
    }

    static String decodeEntities(String s) {
        s = s.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
             .replace("&quot;", "\"").replace("&apos;", "'")
             .replace("&mdash;", "—").replace("&ndash;", "–")
             .replace("&hellip;", "…").replace("&ldquo;", "“").replace("&rdquo;", "”")
             .replace("&lsquo;", "‘").replace("&rsquo;", "’");
        Matcher m = Pattern.compile("&#(x[0-9a-fA-F]+|\\d+);").matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String g = m.group(1);
            int code = g.startsWith("x") ? Integer.parseInt(g.substring(1), 16) : Integer.parseInt(g);
            m.appendReplacement(sb, Matcher.quoteReplacement(String.valueOf((char) code)));
        }
        m.appendTail(sb);
        return sb.toString().replace("&amp;", "&");
    }

    // ---------- TOC: EPUB3 nav, EPUB2 NCX ----------
    private static List<Annotations.TocEntry> parseToc(
            Map<String, byte[]> entries, String opfDir,
            Map<String, String> manifest,
            Map<String, String> manifestProps, String ncxId,
            Map<String, Integer> spineOffsets,
            Map<String, String> spineHtml, String fullText) {
        // EPUB3 navigation document first.
        for (Map.Entry<String, String> e : manifestProps.entrySet()) {
            String props = e.getValue() == null ? "" : e.getValue();
            if (!Arrays.asList(props.split("\\s+")).contains("nav"))
                continue;
            String href = manifest.get(e.getKey());
            if (href == null) continue;
            try {
                String path = resolve(opfDir, href);
                byte[] data = entries.get(path);
                if (data == null) continue;
                List<Annotations.TocEntry> toc = parseNav(
                        new String(data, StandardCharsets.UTF_8),
                        dirOf(path), spineOffsets, spineHtml, fullText);
                if (!toc.isEmpty()) return toc;
            } catch (Exception ignored) {}
        }
        // EPUB2 NCX (spine toc attribute, or any .ncx in manifest).
        List<String> ncxHrefs = new ArrayList<>();
        if (ncxId != null && manifest.containsKey(ncxId))
            ncxHrefs.add(manifest.get(ncxId));
        for (String href : manifest.values())
            if (href != null && href.toLowerCase(Locale.ROOT)
                    .endsWith(".ncx") && !ncxHrefs.contains(href))
                ncxHrefs.add(href);
        for (String href : ncxHrefs) {
            try {
                String path = resolve(opfDir, href);
                byte[] data = entries.get(path);
                if (data == null) continue;
                List<Annotations.TocEntry> toc = parseNcx(data,
                        dirOf(path), spineOffsets, spineHtml, fullText);
                if (!toc.isEmpty()) return toc;
            } catch (Exception ignored) {}
        }
        return new ArrayList<>();
    }

    private static String dirOf(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? "" : path.substring(0, i + 1);
    }

    /** Map a nav/NCX href (+ optional #fragment) to a char offset. */
    private static int hrefOffset(String baseDir, String href,
            Map<String, Integer> spineOffsets,
            Map<String, String> spineHtml, String fullText)
            throws Exception {
        if (href == null || href.isEmpty()) return -1;
        String frag = "";
        int hash = href.indexOf('#');
        if (hash >= 0) {
            frag = href.substring(hash + 1);
            href = href.substring(0, hash);
        }
        if (href.isEmpty()) return -1;
        String path = resolve(baseDir, href);
        Integer start = spineOffsets.get(path);
        if (start == null) {
            // Some books reference paths the spine resolved
            // differently (encoding); match by file name.
            String name = path.substring(path.lastIndexOf('/') + 1);
            for (Map.Entry<String, Integer> e : spineOffsets.entrySet())
                if (e.getKey().endsWith("/" + name)
                        || e.getKey().equals(name)) {
                    start = e.getValue();
                    path = e.getKey();
                    break;
                }
        }
        if (start == null) return -1;
        if (!frag.isEmpty()) {
            String html = spineHtml.get(path);
            if (html != null) {
                int anchor = anchorIndex(html, frag);
                if (anchor >= 0) {
                    // First visible line after the anchor, located
                    // in the converted text after the spine start.
                    String after = htmlToText(html.substring(anchor));
                    for (String line : after.split("\n")) {
                        String t = line.trim();
                        if (t.length() < 2) continue;
                        int at = fullText.indexOf(t, start);
                        if (at >= 0) return at;
                        break;
                    }
                }
            }
        }
        return start;
    }

    private static int anchorIndex(String html, String frag) {
        String[] needles = {"id=\"" + frag + "\"", "id='" + frag + "'",
                "name=\"" + frag + "\"", "name='" + frag + "'"};
        for (String n : needles) {
            int i = html.indexOf(n);
            if (i >= 0) return Math.max(0, html.lastIndexOf('<', i));
        }
        return -1;
    }

    /** EPUB3 nav: nested ol/li/a. Regex walk tracking ol depth;
     *  XHTML in the wild is not always XML-well-formed. */
    private static List<Annotations.TocEntry> parseNav(String html,
            String baseDir, Map<String, Integer> spineOffsets,
            Map<String, String> spineHtml, String fullText)
            throws Exception {
        // Prefer the toc nav element when several navs exist.
        String scope = html;
        Matcher navM = Pattern.compile(
                "(?is)<nav[^>]*(?:epub:type|type)\\s*=\\s*\"[^\"]*toc[^\"]*\"[^>]*>(.*?)</nav>")
                .matcher(html);
        if (navM.find()) scope = navM.group(1);
        List<Annotations.TocEntry> out = new ArrayList<>();
        Matcher m = Pattern.compile(
                "(?is)<(/?)(ol|a)\\b([^>]*)>(?:([^<]*)</a>)?")
                .matcher(scope);
        int depth = 0;
        while (m.find()) {
            String tag = m.group(2).toLowerCase(Locale.ROOT);
            boolean close = "/".equals(m.group(1));
            if (tag.equals("ol")) {
                depth += close ? -1 : 1;
                if (depth < 0) depth = 0;
                continue;
            }
            if (close) continue;
            String attrs = m.group(3) == null ? "" : m.group(3);
            Matcher hm = Pattern.compile(
                    "href\\s*=\\s*\"([^\"]+)\"|href\\s*=\\s*'([^']+)'")
                    .matcher(attrs);
            if (!hm.find()) continue;
            String href = hm.group(1) != null ? hm.group(1) : hm.group(2);
            String label = m.group(4) == null ? "" : m.group(4);
            label = decodeEntities(label.replaceAll("<[^>]+>", ""))
                    .replaceAll("\\s+", " ").trim();
            if (label.isEmpty()) continue;
            int off = hrefOffset(baseDir, href, spineOffsets,
                    spineHtml, fullText);
            if (off < 0) continue;
            out.add(new Annotations.TocEntry(label,
                    Math.max(0, depth - 1), off, -1));
        }
        return out;
    }

    /** EPUB2 NCX navMap, nested navPoint elements. */
    private static List<Annotations.TocEntry> parseNcx(byte[] data,
            String baseDir, Map<String, Integer> spineOffsets,
            Map<String, String> spineHtml, String fullText)
            throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        Document doc = f.newDocumentBuilder()
                .parse(new ByteArrayInputStream(data));
        List<Annotations.TocEntry> out = new ArrayList<>();
        NodeList maps = doc.getElementsByTagNameNS("*", "navMap");
        if (maps.getLength() == 0) return out;
        walkNavPoints(maps.item(0), 0, baseDir, spineOffsets,
                spineHtml, fullText, out);
        return out;
    }

    private static void walkNavPoints(Node parent, int level,
            String baseDir, Map<String, Integer> spineOffsets,
            Map<String, String> spineHtml, String fullText,
            List<Annotations.TocEntry> out) throws Exception {
        NodeList kids = parent.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            Node n = kids.item(i);
            if (n.getNodeType() != Node.ELEMENT_NODE) continue;
            String name = n.getLocalName() == null
                    ? n.getNodeName() : n.getLocalName();
            if (!"navPoint".equals(name)) continue;
            String label = "", src = "";
            NodeList sub = n.getChildNodes();
            for (int j = 0; j < sub.getLength(); j++) {
                Node c = sub.item(j);
                if (c.getNodeType() != Node.ELEMENT_NODE) continue;
                String cn = c.getLocalName() == null
                        ? c.getNodeName() : c.getLocalName();
                if ("navLabel".equals(cn))
                    label = c.getTextContent()
                            .replaceAll("\\s+", " ").trim();
                else if ("content".equals(cn))
                    src = ((Element) c).getAttribute("src");
            }
            if (!label.isEmpty() && !src.isEmpty()) {
                int off = hrefOffset(baseDir, src, spineOffsets,
                        spineHtml, fullText);
                if (off >= 0)
                    out.add(new Annotations.TocEntry(label, level, off, -1));
            }
            walkNavPoints(n, level + 1, baseDir, spineOffsets,
                    spineHtml, fullText, out);
        }
    }
}
