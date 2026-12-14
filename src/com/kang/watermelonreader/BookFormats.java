package com.kang.watermelonreader;

import java.util.Comparator;
import java.util.Locale;

/**
 * Supported book formats (v1.7). Pure Java so it is JVM-testable.
 *
 * Text formats share the paged text reader; comic archives
 * (cbz/cbr/cb7/zip/rar/7z) use the image-page reader. "doc" is
 * recognised only so the user gets a clear unsupported message.
 */
public class BookFormats {
    public static final String[] ALL = {
            "epub", "pdf", "txt", "mobi", "azw3", "azw", "fb2",
            "cbz", "cbr", "cb7", "zip", "rar", "7z",
            "docx", "doc", "html", "htm", "md", "markdown", "rtf"};

    // ---------- bookshelves (書櫃分類) ----------
    public static final String SHELF_BOOK = "book";
    public static final String SHELF_COMIC = "comic";

    /** Automatic shelf by format: comic archives (cbz/cbr/cb7/
     *  zip/rar/7z) go to the comic shelf, everything else
     *  (including PDF, which may be either) to the book shelf. */
    public static String autoShelf(String format) {
        return isComic(format) ? SHELF_COMIC : SHELF_BOOK;
    }

    /** Effective shelf: a manual reclassification (long-press
     *  移到書籍櫃/漫畫櫃) wins over the automatic format rule. */
    public static String shelfOf(String format, String manualShelf) {
        if (SHELF_BOOK.equals(manualShelf)
                || SHELF_COMIC.equals(manualShelf))
            return manualShelf;
        return autoShelf(format);
    }

    public static boolean isComic(String format) {
        return "cbz".equals(format) || "cbr".equals(format)
                || "cb7".equals(format) || "zip".equals(format)
                || "rar".equals(format) || "7z".equals(format);
    }

    /** Formats rendered as reflowed text (everything except PDF original
     *  mode and comics). */
    public static boolean isText(String format) {
        return format != null && !format.isEmpty()
                && !"pdf".equals(format) && !isComic(format)
                && !"doc".equals(format);
    }

    public static boolean isSupported(String format) {
        if (format == null) return false;
        for (String f : ALL) if (f.equals(format)) return true;
        return false;
    }

    /** Format from a file name, "" when unknown. ".fb2.zip" counts as fb2. */
    public static String fromName(String name) {
        if (name == null) return "";
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".fb2.zip")) return "fb2";
        int dot = lower.lastIndexOf('.');
        if (dot < 0 || dot == lower.length() - 1) return "";
        String ext = lower.substring(dot + 1);
        return isSupported(ext) ? ext : "";
    }

    public static String fromMime(String mime) {
        if (mime == null) return "";
        switch (mime) {
            case "application/epub+zip": return "epub";
            case "application/pdf": return "pdf";
            case "text/plain": return "txt";
            case "application/x-mobipocket-ebook": return "mobi";
            case "application/vnd.amazon.ebook": return "azw3";
            case "application/x-fictionbook+xml": return "fb2";
            case "application/vnd.comicbook+zip": return "cbz";
            case "application/vnd.comicbook-rar": return "cbr";
            case "application/zip": return "zip";
            case "application/x-rar-compressed":
            case "application/vnd.rar": return "rar";
            case "application/x-7z-compressed": return "7z";
            case "application/vnd.openxmlformats-officedocument"
                    + ".wordprocessingml.document": return "docx";
            case "application/msword": return "doc";
            case "text/html": return "html";
            case "text/markdown": return "md";
            case "application/rtf":
            case "text/rtf": return "rtf";
            default: return "";
        }
    }

    public static String mimeOf(String format) {
        if (format == null) return "application/octet-stream";
        switch (format) {
            case "epub": return "application/epub+zip";
            case "pdf": return "application/pdf";
            case "txt": return "text/plain";
            case "mobi": case "azw": return "application/x-mobipocket-ebook";
            case "azw3": return "application/vnd.amazon.ebook";
            case "fb2": return "application/x-fictionbook+xml";
            case "cbz": return "application/vnd.comicbook+zip";
            case "cbr": return "application/vnd.comicbook-rar";
            case "cb7": case "7z": return "application/x-7z-compressed";
            case "zip": return "application/zip";
            case "rar": return "application/vnd.rar";
            case "docx": return "application/vnd.openxmlformats-officedocument"
                    + ".wordprocessingml.document";
            case "doc": return "application/msword";
            case "html": case "htm": return "text/html";
            case "md": case "markdown": return "text/markdown";
            case "rtf": return "application/rtf";
            default: return "application/octet-stream";
        }
    }

    /** File name without its book extension (for the display title). */
    public static String stripExtension(String name) {
        if (name == null) return "";
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".fb2.zip"))
            return name.substring(0, name.length() - 8);
        String format = fromName(name);
        if (!format.isEmpty())
            return name.substring(0, name.length() - format.length() - 1);
        return name;
    }

    /** Library label, e.g. "EPUB" or "CBZ 漫畫". */
    public static String label(String format) {
        if (format == null || format.isEmpty()) return "";
        String up = format.toUpperCase(Locale.ROOT);
        return isComic(format) ? up + " 漫畫" : up;
    }

    // ---------- comic page images ----------

    private static final String[] IMAGE_EXTS = {
            "jpg", "jpeg", "png", "gif", "webp", "bmp",
            "avif", "heic", "heif", "tif", "tiff"};

    public static boolean isImageName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        if (dot < 0) return false;
        String ext = lower.substring(dot + 1);
        for (String e : IMAGE_EXTS) if (e.equals(ext)) return true;
        return false;
    }

    public static String imageExt(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        return dot < 0 ? "" : lower.substring(dot + 1);
    }

    /** Archive junk that is never a comic page. */
    public static boolean isJunkEntry(String path) {
        if (path == null) return true;
        String p = path.replace('\\', '/');
        String lower = p.toLowerCase(Locale.ROOT);
        String base = lower.substring(lower.lastIndexOf('/') + 1);
        return lower.startsWith("__macosx/")
                || lower.contains("/__macosx/")
                || base.equals(".ds_store")
                || base.equals("thumbs.db")
                || base.equals("desktop.ini")
                || base.startsWith("._");
    }

    /**
     * Natural (number-aware) ordering for comic page paths:
     * "page2.jpg" before "page10.jpg", folders compared segment by
     * segment so subfolder chapters stay in order.
     */
    public static final Comparator<String> NATURAL_ORDER = (a, b) -> {
        // Null titles from corrupt records sort first, never NPE
        // the shelf build.
        if (a == null) a = "";
        if (b == null) b = "";
        String[] as = a.replace('\\', '/').split("/");
        String[] bs = b.replace('\\', '/').split("/");
        int n = Math.min(as.length, bs.length);
        for (int i = 0; i < n; i++) {
            int c = compareNatural(as[i], bs[i]);
            if (c != 0) return c;
        }
        return Integer.compare(as.length, bs.length);
    };

    static int compareNatural(String a, String b) {
        int ia = 0, ib = 0;
        while (ia < a.length() && ib < b.length()) {
            char ca = a.charAt(ia), cb = b.charAt(ib);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int ja = ia, jb = ib;
                while (ja < a.length() && Character.isDigit(a.charAt(ja))) ja++;
                while (jb < b.length() && Character.isDigit(b.charAt(jb))) jb++;
                String na = stripLeadingZeros(a.substring(ia, ja));
                String nb = stripLeadingZeros(b.substring(ib, jb));
                if (na.length() != nb.length())
                    return Integer.compare(na.length(), nb.length());
                int c = na.compareTo(nb);
                if (c != 0) return c;
                ia = ja; ib = jb;
            } else {
                int c = Character.toLowerCase(ca) - Character.toLowerCase(cb);
                if (c != 0) return c;
                ia++; ib++;
            }
        }
        return Integer.compare(a.length() - ia, b.length() - ib);
    }

    private static String stripLeadingZeros(String s) {
        int i = 0;
        while (i < s.length() - 1 && s.charAt(i) == '0') i++;
        return s.substring(i);
    }
}
