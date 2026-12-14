package com.kang.watermelonreader;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Table of contents entries, bookmarks and highlights (v1.21).
 * Pure logic, no Android dependencies, JVM-testable.
 *
 * Identity: an annotation carries the book's content hash plus
 * legacy id / title / format / size evidence, so it still matches
 * the same book on another device (or before hashing finished).
 * Merge is by annotation UUID; the newest updatedAt/deletedAt
 * wins and deletion tombstones are retained, so a deleted
 * bookmark/highlight cannot be resurrected by a stale device —
 * same principle as book deletion tombstones (v1.19).
 *
 * Highlight colours (Kang): light yellow / blue / pink only
 * (orange removed 2026-12-13; no green), for both the colour
 * wash and the underline style. Legacy orange highlights keep
 * their stored colour and still render/label as 淺橘 — only the
 * picker (COLORS) no longer offers orange.
 * (color + style are stored separately; legacy underlines carry
 * color=yellow). On colour e-ink they stay distinguishable; on
 * monochrome panels washes render as a light grey. Underline
 * placement: below the glyphs in horizontal text, on the LEFT
 * side of the column in vertical text (Kang, 2026-12-13).
 */
public class Annotations {
    public static final String KIND_BOOKMARK = "bookmark";
    public static final String KIND_HIGHLIGHT = "highlight";

    public static final String COLOR_YELLOW = "yellow";
    public static final String COLOR_ORANGE = "orange";
    public static final String COLOR_BLUE = "blue";
    public static final String COLOR_PINK = "pink";
    public static final String STYLE_UNDERLINE = "underline";
    /** Selectable colours (picker order). COLOR_ORANGE is kept
     *  for legacy entries only and is not offered any more. */
    public static final String[] COLORS = {
            COLOR_YELLOW, COLOR_BLUE, COLOR_PINK};

    /** Opaque ARGB for a highlight colour name (light pastels). */
    public static int colorArgb(String color) {
        if (COLOR_ORANGE.equals(color)) return 0xFFFFD8A8;
        if (COLOR_BLUE.equals(color)) return 0xFFBDE0FE;
        if (COLOR_PINK.equals(color)) return 0xFFFFC8DD;
        return 0xFFFFF3B0; // light yellow default
    }

    /** Saturated counterpart of a pastel colour for underline
     *  strokes: a light-yellow line would be nearly invisible,
     *  so the line uses the same hue at readable strength. */
    public static int underlineArgb(String color) {
        if (COLOR_ORANGE.equals(color)) return 0xFFF08C00;
        if (COLOR_BLUE.equals(color)) return 0xFF3B8FD9;
        if (COLOR_PINK.equals(color)) return 0xFFE5639A;
        return 0xFFD9A400; // yellow (incl. legacy underlines)
    }

    /** Display label, e.g. 淺藍 / 淺藍底線. */
    public static String styleLabel(String color, String style) {
        return colorLabel(color)
                + (STYLE_UNDERLINE.equals(style) ? "底線" : "");
    }

    public static String colorLabel(String color) {
        if (COLOR_ORANGE.equals(color)) return "淺橘";
        if (COLOR_BLUE.equals(color)) return "淺藍";
        if (COLOR_PINK.equals(color)) return "淺粉";
        if (STYLE_UNDERLINE.equals(color)) return "底線";
        return "淺黃";
    }

    /** One TOC entry. offset = char offset in extracted text
     *  (-1 unknown); pdfPage = 0-based PDF/comic page (-1 unknown). */
    public static class TocEntry {
        public String title = "";
        public int level = 0;
        public int offset = -1;
        public int pdfPage = -1;
        public TocEntry() {}
        public TocEntry(String title, int level, int offset, int pdfPage) {
            this.title = title == null ? "" : title;
            this.level = level;
            this.offset = offset;
            this.pdfPage = pdfPage;
        }
    }

    /** Bookmark or highlight. Highlights store the character
     *  offset range plus the quoted text; bookmarks store the
     *  offset (text) and/or pdfPage (PDF original / comic). */
    public static class Entry {
        public String id = "";
        public String kind = KIND_BOOKMARK;
        // Book identity evidence (any subset may be present).
        public String hash = "";
        public String legacyId = "";
        public String title = "";
        public String format = "";
        public long size = 0;
        // Manual shelf of the book when annotated ("" = auto by
        // format); lets 漫畫完全不同步 exclude comic bookmarks/
        // highlights too. Legacy entries fall back to matching.
        public String shelf = "";
        // Book sat under a comic/manga/漫畫 folder (auto comic
        // shelf even for MOBI/PDF); manual shelf still wins.
        public boolean comicFolder = false;
        // Position.
        public int offset = 0;
        public int endOffset = 0;   // highlight end (exclusive)
        public int pdfPage = -1;
        public int pdfTotal = 0;
        public int textLen = 0;
        public String quote = "";   // highlighted text / bookmark snippet
        public String color = COLOR_YELLOW;
        public String style = "";   // "" = colour wash, "underline"
        public long createdAt = 0;
        public long updatedAt = 0;
        public long deletedAt = 0;  // tombstone when > updatedAt

        public boolean isDeleted() { return deletedAt > 0 && deletedAt >= updatedAt; }
        public boolean isHighlight() { return KIND_HIGHLIGHT.equals(kind); }
        long stamp() { return Math.max(updatedAt, deletedAt); }

        public Entry copy() {
            Entry e = new Entry();
            e.id = id; e.kind = kind; e.hash = hash; e.legacyId = legacyId;
            e.title = title; e.format = format; e.size = size;
            e.shelf = shelf; e.comicFolder = comicFolder;
            e.offset = offset; e.endOffset = endOffset;
            e.pdfPage = pdfPage; e.pdfTotal = pdfTotal; e.textLen = textLen;
            e.quote = quote; e.color = color; e.style = style;
            e.createdAt = createdAt; e.updatedAt = updatedAt;
            e.deletedAt = deletedAt;
            return e;
        }
    }

    /**
     * Merge annotation lists by id. Newest stamp wins; on a tie a
     * tombstone beats a live copy. Tombstones are kept in the
     * result so deletions keep propagating.
     */
    public static List<Entry> merge(List<Entry> all) {
        Map<String, Entry> byId = new LinkedHashMap<>();
        if (all != null) for (Entry e : all) {
            if (e == null || e.id == null || e.id.isEmpty()) continue;
            Entry cur = byId.get(e.id);
            if (cur == null || e.stamp() > cur.stamp()
                    || (e.stamp() == cur.stamp() && e.isDeleted()
                            && !cur.isDeleted())) {
                byId.put(e.id, e.copy());
            } else {
                // Fill missing identity evidence from the loser so
                // matching keeps working after merges.
                if (cur.hash.isEmpty()) cur.hash = e.hash;
                if (cur.legacyId.isEmpty()) cur.legacyId = e.legacyId;
                if (cur.quote.isEmpty()) cur.quote = e.quote;
            }
        }
        List<Entry> out = new ArrayList<>(byId.values());
        out.sort((a, b) -> Long.compare(a.createdAt, b.createdAt));
        return out;
    }

    /** Does this annotation belong to the given book? Hash is
     *  authoritative when both sides have one; otherwise legacy
     *  id, otherwise title+format+size evidence. */
    public static boolean matchesBook(Entry e, String hash,
            String legacyId, String title, String format, long size) {
        if (e == null) return false;
        if (!e.hash.isEmpty() && hash != null && !hash.isEmpty())
            return e.hash.equals(hash);
        if (!e.legacyId.isEmpty() && legacyId != null
                && !legacyId.isEmpty())
            return e.legacyId.equals(legacyId);
        if (!e.hash.isEmpty() || (hash != null && !hash.isEmpty())) {
            // One side hashed, the other not: fall through to
            // title evidence rather than dropping the annotation.
        }
        return !e.title.isEmpty() && e.title.equals(title)
                && (e.format.isEmpty() || e.format.equals(format))
                && (e.size == 0 || size == 0 || e.size == size);
    }

    /** Live (non-deleted) annotations of one kind for a book,
     *  sorted by position. kind null = both kinds. */
    public static List<Entry> forBook(List<Entry> all, String kind,
            String hash, String legacyId, String title,
            String format, long size) {
        List<Entry> out = new ArrayList<>();
        if (all != null) for (Entry e : all) {
            if (e.isDeleted()) continue;
            if (kind != null && !kind.equals(e.kind)) continue;
            if (!matchesBook(e, hash, legacyId, title, format, size))
                continue;
            out.add(e);
        }
        out.sort((a, b) -> {
            int pa = a.pdfPage >= 0 && a.offset == 0 ? a.pdfPage : a.offset;
            int pb = b.pdfPage >= 0 && b.offset == 0 ? b.pdfPage : b.offset;
            if (pa != pb) return Integer.compare(pa, pb);
            return Long.compare(a.createdAt, b.createdAt);
        });
        return out;
    }

    /** Index of the TOC entry the reader is currently in: the
     *  last entry at or before the current position. Paged mode
     *  (PDF original/comic) compares pdfPage when entries carry
     *  one; text mode compares char offset. -1 when before the
     *  first entry / empty. */
    public static int currentTocIndex(List<TocEntry> toc,
            int offset, int pdfPage, boolean paged) {
        if (toc == null || toc.isEmpty()) return -1;
        int ans = -1;
        for (int i = 0; i < toc.size(); i++) {
            TocEntry t = toc.get(i);
            boolean reached;
            if (paged && t.pdfPage >= 0) reached = t.pdfPage <= pdfPage;
            else if (!paged && t.offset >= 0) reached = t.offset <= offset;
            else if (t.offset >= 0) reached = t.offset <= offset;
            else if (t.pdfPage >= 0) reached = t.pdfPage <= pdfPage;
            else continue;
            if (reached) ans = i;
        }
        return ans;
    }

    private static final Pattern CHAPTER_LINE = Pattern.compile(
            "^(第\\s*[0-9０-９一二三四五六七八九十百千零〇兩两]+\\s*"
            + "[章節回卷篇部集幕話话].{0,40}"
            + "|[卷][0-9一二三四五六七八九十百]+.{0,40}"
            + "|[上中下]卷.{0,30}"
            + "|(序章|序言|前言|楔子|引言|尾聲|尾声|後記|后记|附錄|附录"
            + "|番外.{0,20}|終章|终章|大結局|大结局|幕間|幕间).{0,30}"
            + "|(?i:chapter|part|prologue|epilogue)\\s*[0-9ivx]*.{0,40}"
            + "|#{1,3}\\s+.{1,50})$");

    /**
     * Chapter detection for formats without a TOC (TXT/MOBI/FB2/
     * DOCX/HTML/MD/RTF and EPUB/PDF fallbacks): a short line that
     * looks like a chapter heading. Conservative on purpose —
     * a missed chapter is better than body text in the TOC.
     */
    public static List<TocEntry> detectChapters(String text) {
        List<TocEntry> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        int pos = 0, len = text.length();
        int lastOffset = -100000;
        while (pos < len && out.size() < 800) {
            int nl = text.indexOf('\n', pos);
            int end = nl < 0 ? len : nl;
            String line = text.substring(pos, end).trim();
            if (line.length() >= 2 && line.length() <= 60
                    && pos - lastOffset > 40
                    && CHAPTER_LINE.matcher(line).matches()) {
                String title = line.replaceFirst("^#{1,3}\\s+", "");
                out.add(new TocEntry(title, 0, pos, -1));
                lastOffset = pos;
            }
            if (nl < 0) break;
            pos = nl + 1;
        }
        return out;
    }

    private static final Pattern PAGE_MARKER = Pattern.compile(
            "—— 第 (\\d+) / (\\d+) 頁 ——");

    /** Page number (1-based) -> char offset of its separator in
     *  PDF-reflow text, so a PDF outline page can be mapped to a
     *  reflow offset even when the text came from cache. */
    public static Map<Integer, Integer> pageOffsetsFromReflowText(
            String text) {
        Map<Integer, Integer> map = new LinkedHashMap<>();
        if (text == null) return map;
        Matcher m = PAGE_MARKER.matcher(text);
        while (m.find()) {
            try {
                map.put(Integer.parseInt(m.group(1)), m.start());
            } catch (NumberFormatException ignored) {}
        }
        return map;
    }

    /** Fill TocEntry.offset from pdfPage via page offsets
     *  (1-based page -> offset). Entries keep pdfPage for
     *  original-mode jumps. */
    public static void fillOffsetsFromPages(List<TocEntry> toc,
            Map<Integer, Integer> pageOffsets) {
        if (toc == null || pageOffsets == null) return;
        List<Integer> pages = new ArrayList<>(pageOffsets.keySet());
        Collections.sort(pages);
        for (TocEntry t : toc) {
            if (t.pdfPage < 0) continue;
            Integer off = pageOffsets.get(t.pdfPage + 1);
            if (off == null) {
                // Nearest earlier page separator.
                for (int p : pages)
                    if (p <= t.pdfPage + 1) off = pageOffsets.get(p);
            }
            if (off != null) t.offset = off;
        }
    }

    /** Whole live highlights overlapping [start,end). Deleting
     *  via a selection removes each overlapped highlight ENTIRELY
     *  (its full stored range), never just the touched characters
     *  (Kang, 2026-12-13) — no trimming or splitting. */
    public static List<Entry> overlappingHighlights(
            List<Entry> highlights, int start, int end) {
        List<Entry> out = new ArrayList<>();
        if (highlights != null) for (Entry e : highlights)
            if (e != null && e.isHighlight() && !e.isDeleted()
                    && e.offset < end && start < e.endOffset)
                out.add(e);
        return out;
    }

    /** Deletion tombstone for the WHOLE annotation: same id and
     *  full range, only deletedAt moves, so sync propagates the
     *  whole-highlight deletion and stale copies cannot revive
     *  part of it. */
    public static Entry tombstoneWhole(Entry e, long now) {
        Entry tomb = e.copy();
        tomb.deletedAt = now;
        return tomb;
    }

    /** Is a bookmark on the current text page [pageStart,pageEnd)?
     *  A bookmark exactly at pageEnd belongs to the next page,
     *  except at the very end of the text (last page). Bookmarks
     *  made in PDF-original mode carry only pdfPage; in reflow
     *  text their page-separator offset (pageOffsets, 1-based page
     *  -> offset) stands in for the position. */
    public static boolean bookmarkOnTextPage(Entry e, int pageStart,
            int pageEnd, int textLen,
            Map<Integer, Integer> pageOffsets) {
        if (e == null || e.isDeleted() || e.isHighlight())
            return false;
        int pos = e.offset;
        if (pos == 0 && e.pdfPage >= 0 && pageOffsets != null) {
            Integer off = pageOffsets.get(e.pdfPage + 1);
            if (off != null) pos = off;
            else if (e.pdfPage > 0) return false;
        }
        if (pos < pageStart) return false;
        if (pos < pageEnd) return true;
        return pos == pageEnd && pageEnd >= textLen;
    }

    /** 0-based PDF page containing a reflow char offset, from the
     *  page-separator offsets; -1 when unknown. Lets a bookmark
     *  made in PDF reflow mode also show in original mode. */
    public static int pdfPageForOffset(
            Map<Integer, Integer> pageOffsets, int offset) {
        if (pageOffsets == null || pageOffsets.isEmpty()) return -1;
        int ans = -1, best = -1;
        for (Map.Entry<Integer, Integer> en : pageOffsets.entrySet()) {
            int off = en.getValue();
            if (off <= offset && off >= best) {
                best = off;
                ans = en.getKey() - 1;
            }
        }
        return ans;
    }

    /** Short single-line snippet for lists. */
    public static String snippet(String text, int start, int end,
            int maxChars) {
        if (text == null) return "";
        int s = Math.max(0, Math.min(start, text.length()));
        int e = Math.max(s, Math.min(end, text.length()));
        String q = text.substring(s, e)
                .replaceAll("\\[\\[IMG:[^]]*]]", " ")
                .replaceAll("\\s+", " ").trim();
        if (q.length() > maxChars)
            q = q.substring(0, Math.max(0, maxChars - 1)) + "…";
        return q;
    }

    /** Remove consecutive duplicate TOC entries (same title and
     *  same position) that nav/NCX + fallback can produce. */
    public static List<TocEntry> dedupeToc(List<TocEntry> toc) {
        List<TocEntry> out = new ArrayList<>();
        if (toc == null) return out;
        for (TocEntry t : toc) {
            if (t == null || t.title == null
                    || t.title.trim().isEmpty()) continue;
            t.title = t.title.replaceAll("\\s+", " ").trim();
            if (!out.isEmpty()) {
                TocEntry last = out.get(out.size() - 1);
                if (last.title.equals(t.title)
                        && last.offset == t.offset
                        && last.pdfPage == t.pdfPage) continue;
            }
            out.add(t);
        }
        return out;
    }
}
