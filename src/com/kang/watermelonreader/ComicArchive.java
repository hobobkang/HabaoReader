package com.kang.watermelonreader;

import com.github.junrar.Archive;
import com.github.junrar.ArchiveOptions;
import com.github.junrar.rarfile.FileHeader;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import java.io.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Comic archive reading (v1.7): CBZ/ZIP via java.util.zip, CBR/RAR via
 * junrar 8.1.2 (UnRar License; RAR 1.5-4.x and RAR5, encrypted
 * archives fail with a clear message), CB7/7z via Apache Commons
 * Compress + XZ (Apache-2.0 / public domain). No Android
 * dependencies, so listing/ordering is JVM-testable.
 *
 * Pages are image entries (subfolders included) in natural path order,
 * junk entries skipped. Extraction writes page files plus a manifest
 * so reopening a comic does not re-extract.
 */
public class ComicArchive {
    public interface Progress {
        void onPage(int done, int total);
    }

    public static class Listing {
        public final List<String> pages = new ArrayList<>();      // image paths, reading order
        public final List<String> innerBooks = new ArrayList<>(); // ebook files inside
    }

    private interface EntrySource extends Closeable {
        List<String> names() throws Exception;
        InputStream open(String name) throws Exception;
    }

    private static EntrySource openSource(String format, File file)
            throws Exception {
        switch (format) {
            case "cbz": case "zip":
                try { return new ZipSource(file); }
                catch (Exception e) {
                    // Some device ZipFile implementations reject
                    // archives desktop Java accepts (Kang CBZ
                    // reported unopenable while listing fine on
                    // desktop): fall back to sequential streaming,
                    // which only needs local headers.
                    return new ZipStreamSource(file);
                }
            case "cbr": case "rar": return new RarSource(file);
            case "cb7": case "7z": return new SevenZSource(file);
            default:
                throw new TextBookParser.UnsupportedBookException(
                        "不支援的漫畫壓縮格式：" + format);
        }
    }

    /** List pages / inner books without extracting. */
    public static Listing list(String format, File file) throws Exception {
        try (EntrySource src = openSource(format, file)) {
            return classify(src.names());
        }
    }

    /** First page image bytes (library cover, v1.10), or null when
     *  the archive holds no image. Does not extract the archive. */
    public static byte[] firstPageBytes(String format, File file)
            throws Exception {
        try (EntrySource src = openSource(format, file)) {
            Listing listing = classify(src.names());
            if (listing.pages.isEmpty()) return null;
            try (InputStream is = src.open(listing.pages.get(0))) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                return bos.toByteArray();
            }
        }
    }

    static Listing classify(List<String> names) {
        Listing listing = new Listing();
        for (String name : names) {
            if (name == null || name.endsWith("/") || name.endsWith("\\"))
                continue;
            if (BookFormats.isJunkEntry(name)) continue;
            if (BookFormats.isImageName(name)) {
                listing.pages.add(name);
            } else {
                String inner = BookFormats.fromName(
                        name.substring(name.lastIndexOf('/') + 1));
                if (!inner.isEmpty() && !BookFormats.isComic(inner))
                    listing.innerBooks.add(name);
            }
        }
        listing.pages.sort(BookFormats.NATURAL_ORDER);
        listing.innerBooks.sort(BookFormats.NATURAL_ORDER);
        return listing;
    }

    /**
     * Extract all pages into {@code dir} as page-0000.&lt;ext&gt; ... plus
     * a pages.txt manifest (one file name per line). Returns the page
     * file names in reading order. Throws UnsupportedBookException with
     * a user-facing message when the archive has no images.
     */
    public static List<String> extract(String format, File file, File dir,
                                       Progress progress) throws Exception {
        try (EntrySource src = openSource(format, file)) {
            Listing listing = classify(src.names());
            if (listing.pages.isEmpty()) {
                if (!listing.innerBooks.isEmpty()) {
                    StringBuilder sb = new StringBuilder(
                            "這個壓縮檔裡沒有圖片，裡面裝的是電子書：\n");
                    for (String inner : listing.innerBooks)
                        sb.append("・").append(inner).append("\n");
                    sb.append("\n請先解壓縮，再開啟裡面的電子書檔案。");
                    throw new TextBookParser.UnsupportedBookException(
                            sb.toString());
                }
                throw new TextBookParser.UnsupportedBookException(
                        "這個壓縮檔裡找不到圖片，無法當漫畫開啟。\n\n"
                        + "支援的漫畫圖片：JPG、PNG、GIF、WebP、BMP"
                        + "（AVIF/HEIC 依裝置解碼能力，TIFF 不支援）。");
            }
            if (!dir.exists()) dir.mkdirs();
            List<String> pageFiles = new ArrayList<>();
            byte[] buf = new byte[65536];
            for (int i = 0; i < listing.pages.size(); i++) {
                String entry = listing.pages.get(i);
                String ext = BookFormats.imageExt(entry);
                String pageName = String.format(Locale.ROOT,
                        "page-%04d.%s", i, ext);
                File dest = new File(dir, pageName);
                try (InputStream is = src.open(entry);
                     OutputStream os = new BufferedOutputStream(
                             new FileOutputStream(dest))) {
                    int n;
                    while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                }
                pageFiles.add(pageName);
                if (progress != null)
                    progress.onPage(i + 1, listing.pages.size());
            }
            try (OutputStream os = new FileOutputStream(
                    new File(dir, "pages.txt"))) {
                for (String page : pageFiles)
                    os.write((page + "\n").getBytes("UTF-8"));
            }
            return pageFiles;
        }
    }

    /** Read a previously extracted manifest; null when absent/stale. */
    public static List<String> readManifest(File dir) {
        File manifest = new File(dir, "pages.txt");
        if (!manifest.isFile()) return null;
        try {
            List<String> pages = new ArrayList<>();
            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(manifest), "UTF-8"));
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                if (!new File(dir, line).isFile()) {
                    reader.close();
                    return null;
                }
                pages.add(line);
            }
            reader.close();
            return pages.isEmpty() ? null : pages;
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- ZIP / CBZ ----------

    private static class ZipSource implements EntrySource {
        private final ZipFile zip;
        ZipSource(File file) throws Exception {
            zip = openZip(file);
        }

        /** Open a ZIP/CBZ, tolerating legacy entry-name encodings.
         *  Older Taiwanese archives store Big5 names without the
         *  UTF-8 flag (Kang's 第1部01卷.zip: entry
         *  第1部01卷/001.jpg in Big5); ZipFile's UTF-8 default
         *  then throws "invalid CEN header (bad entry name or
         *  comment)" and the comic will not open at all. Try
         *  UTF-8 first (flagged archives decode correctly under
         *  any charset), then Big5, then GB18030, enumerating
         *  the entries each time to force the central directory
         *  to parse. */
        private static ZipFile openZip(File file) throws Exception {
            String[] charsets = {"UTF-8", "Big5", "GB18030"};
            Exception firstError = null;
            for (String name : charsets) {
                ZipFile candidate = null;
                try {
                    Charset cs = "UTF-8".equals(name)
                            ? StandardCharsets.UTF_8
                            : Charset.forName(name);
                    candidate = new ZipFile(file, cs);
                    Enumeration<? extends ZipEntry> en =
                            candidate.entries();
                    while (en.hasMoreElements())
                        en.nextElement().getName();
                    return candidate;
                } catch (Exception e) {
                    if (firstError == null) firstError = e;
                    if (candidate != null)
                        try { candidate.close(); }
                        catch (Exception ignored) {}
                }
            }
            throw new TextBookParser.UnsupportedBookException(
                    "ZIP/CBZ 檔案無法開啟（可能損壞或有密碼保護）："
                    + (firstError == null ? ""
                            : firstError.getMessage()));
        }
        public List<String> names() {
            List<String> names = new ArrayList<>();
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.isDirectory()) names.add(e.getName());
            }
            return names;
        }
        public InputStream open(String name) throws Exception {
            ZipEntry e = zip.getEntry(name);
            if (e == null) throw new IOException("找不到圖片：" + name);
            return zip.getInputStream(e);
        }
        public void close() throws IOException { zip.close(); }
    }

    /** Sequential ZIP reader fallback: list/open by scanning
     *  local headers with ZipInputStream (UTF-8 names; plain
     *  ASCII page names like 001.jpg are unaffected). */
    private static class ZipStreamSource implements EntrySource {
        private final File file;
        private final List<String> names = new ArrayList<>();
        ZipStreamSource(File file) throws Exception {
            this.file = file;
            try (ZipInputStream zis = new ZipInputStream(
                    new BufferedInputStream(new FileInputStream(file)),
                    StandardCharsets.UTF_8)) {
                ZipEntry e;
                while ((e = zis.getNextEntry()) != null) {
                    if (!e.isDirectory()) names.add(e.getName());
                    zis.closeEntry();
                }
            }
            if (names.isEmpty())
                throw new TextBookParser.UnsupportedBookException(
                        "ZIP/CBZ 檔案無法開啟（可能損壞或有密碼保護）");
        }
        public List<String> names() { return new ArrayList<>(names); }
        public InputStream open(String name) throws Exception {
            ZipInputStream zis = new ZipInputStream(
                    new BufferedInputStream(new FileInputStream(file)),
                    StandardCharsets.UTF_8);
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (name.equals(e.getName())) return zis;
                zis.closeEntry();
            }
            zis.close();
            throw new IOException("找不到圖片：" + name);
        }
        public void close() {}
    }

    // ---------- RAR / CBR (junrar 8.1.2, RAR4 + RAR5) ----------

    private static class RarSource implements EntrySource {
        private final Archive archive;
        private final Map<String, FileHeader> headers = new LinkedHashMap<>();
        RarSource(File file) throws Exception {
            Archive a;
            try {
                // Cap the RAR5 dictionary (junrar default 4 GiB,
                // window grows while unpacking): 256 MiB is far
                // above WinRAR's usual 32 MiB and safe on e-ink
                // memory; larger dictionaries fail with a message.
                a = new Archive(file, ArchiveOptions.builder()
                        .maxDictionarySize(256L * 1024 * 1024)
                        .build());
            } catch (Exception e) {
                throw rarError(e);
            }
            archive = a;
            try {
                if (archive.isEncrypted() || archive.isPasswordProtected())
                    throw new TextBookParser.UnsupportedBookException(
                            "這個 RAR/CBR 有密碼保護，無法開啟。");
                for (FileHeader h : archive.getFileHeaders()) {
                    if (h.isDirectory()) continue;
                    if (h.isEncrypted())
                        throw new TextBookParser.UnsupportedBookException(
                                "這個 RAR/CBR 有密碼保護，無法開啟。");
                    headers.put(h.getFileName().replace('\\', '/'), h);
                }
            } catch (TextBookParser.UnsupportedBookException e) {
                try { archive.close(); } catch (Exception ignored) {}
                throw e;
            } catch (Exception e) {
                try { archive.close(); } catch (Exception ignored) {}
                throw rarError(e);
            }
        }
        private static Exception rarError(Exception e) {
            String msg = String.valueOf(e.getMessage());
            String lower = msg.toLowerCase(Locale.ROOT);
            String hint;
            if (lower.contains("password") || lower.contains("encrypt"))
                hint = "這個 RAR/CBR 有密碼保護，無法開啟。";
            else if (lower.contains("dictionary"))
                hint = "這個 RAR/CBR 的字典過大，裝置記憶體不足以開啟，"
                        + "請先轉成 CBZ/ZIP 再開啟。";
            else
                hint = "RAR/CBR 無法開啟：" + msg + "\n\n"
                        + "支援 RAR4 與 RAR5；加密的 RAR 無法開啟，"
                        + "檔案可能損壞時請先轉成 CBZ/ZIP 再開啟。";
            return new TextBookParser.UnsupportedBookException(hint);
        }
        public List<String> names() {
            return new ArrayList<>(headers.keySet());
        }
        public InputStream open(String name) throws Exception {
            FileHeader h = headers.get(name);
            if (h == null) throw new IOException("找不到圖片：" + name);
            try {
                return archive.getInputStream(h);
            } catch (Exception e) {
                throw rarError(e);
            }
        }
        public void close() throws IOException { archive.close(); }
    }

    // ---------- 7z / CB7 (commons-compress 1.21 + XZ; sequential API,
    // no commons-io dependency, safe on minSdk 24) ----------

    private static class SevenZSource implements EntrySource {
        private final File file;
        private final List<String> names = new ArrayList<>();
        SevenZSource(File file) throws Exception {
            this.file = file;
            try (SevenZFile sevenZ = new SevenZFile(file)) {
                SevenZArchiveEntry e;
                while ((e = sevenZ.getNextEntry()) != null) {
                    if (!e.isDirectory())
                        names.add(e.getName().replace('\\', '/'));
                }
            } catch (Exception e) {
                throw sevenZError(e);
            }
        }
        private static Exception sevenZError(Exception e) {
            String msg = String.valueOf(e.getMessage());
            String hint = msg.toLowerCase(Locale.ROOT).contains("password")
                    ? "這個 7z/CB7 有密碼保護，無法開啟。"
                    : "7z/CB7 無法開啟：" + msg;
            return new TextBookParser.UnsupportedBookException(hint);
        }
        public List<String> names() {
            return new ArrayList<>(names);
        }
        public InputStream open(String name) throws Exception {
            // Sequential format: reopen and walk to the entry. The
            // returned stream keeps its SevenZFile open until closed.
            final SevenZFile sevenZ;
            try {
                sevenZ = new SevenZFile(file);
                SevenZArchiveEntry e;
                while ((e = sevenZ.getNextEntry()) != null) {
                    if (!e.isDirectory()
                            && name.equals(e.getName().replace('\\', '/'))) {
                        return new FilterInputStream(
                                sevenZ.getInputStream(e)) {
                            @Override public void close() throws IOException {
                                try { super.close(); }
                                finally { sevenZ.close(); }
                            }
                        };
                    }
                }
                sevenZ.close();
            } catch (Exception e) {
                throw sevenZError(e);
            }
            throw new IOException("找不到圖片：" + name);
        }
        public void close() {}
    }
}
