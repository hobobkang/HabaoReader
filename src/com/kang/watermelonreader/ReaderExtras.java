package com.kang.watermelonreader;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
* Reader extras (Kang picks 1/2/3/4/6): in-book search,
* comic next-episode, library search matching, TTS chunking
* and bookmark/highlight notes export. Pure Java, no Android
* dependencies, JVM-testable (tests/ReaderExtrasTest).
*/
public final class ReaderExtras {
private ReaderExtras() {}

// ---------- TTS speed (Kang 2027-01-01) ----------

/** Selectable speech rates; index 0 is normal speed. */
public static final float[] TTS_RATES =
{1.0f, 1.25f, 1.5f, 2.0f};
public static final String[] TTS_RATE_LABELS =
{"1x", "1.25x", "1.5x", "2x"};

public static int clampTtsRateIndex(int i) {
return Math.max(0, Math.min(TTS_RATES.length - 1, i));
}

/** Old five-step index (with 1.15x) -> new four-step:
* 1.15x maps to nearest remaining step, 1.25x. */
public static int migrateOldTtsRateIndex(int old) {
if (old <= 0) return 0;
if (old == 1 || old == 2) return 1;
if (old == 3) return 2;
return 3;
}

public static float ttsRate(int i) {
return TTS_RATES[clampTtsRateIndex(i)];
}

// ---------- search ----------

/** Lowercase + drop whitespace, so "One Piece" matches
* "onepiece" / "ONE PIECE" and CJK queries match titles
* with spaces between characters. */
public static String normalize(String s) {
if (s == null) return "";
return s.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
}

/** Library search: query (normalised) inside the book's
* title + source folder, so a series-folder name finds
* every episode. Empty query matches everything. */
public static boolean libraryMatches(String title,
String sourceFolder, String query) {
String q = normalize(query);
if (q.isEmpty()) return true;
return normalize(title).contains(q)
|| normalize(sourceFolder).contains(q);
}

/** One in-book search hit: char offset + readable snippet. */
public static class Hit {
public int offset;
public String snippet = "";
}

/**
* All occurrences of query in text (case-insensitive for
* Latin, exact for CJK), capped at limit. Image markers
* ([[IMG:...]]) are skipped as hit positions. Offsets are
* into the original text, ready for jumpToOffset.
*/
public static List<Hit> searchInText(String text,
String query, int limit) {
List<Hit> out = new ArrayList<>();
if (text == null || query == null) return out;
String q = query.trim();
if (q.isEmpty()) return out;
String hay = text.toLowerCase(Locale.ROOT);
String needle = q.toLowerCase(Locale.ROOT);
int from = 0;
while (out.size() < Math.max(1, limit)) {
int at = hay.indexOf(needle, from);
if (at < 0) break;
// Not inside an image marker.
int marker = text.lastIndexOf("[[IMG:", at);
boolean inMarker = marker >= 0
&& text.indexOf("]]", marker) > at;
if (!inMarker) {
Hit h = new Hit();
h.offset = at;
h.snippet = snippet(text, at, q.length());
out.add(h);
}
from = at + Math.max(1, needle.length());
}
return out;
}

/** Context around a hit, whitespace collapsed, markers cut. */
public static String snippet(String text, int at, int len) {
int start = Math.max(0, at - 24);
int end = Math.min(text.length(), at + len + 36);
String s = text.substring(start, end)
.replaceAll("\\[\\[IMG:[^\\]]*\\]\\]", " ")
.replaceAll("\\s+", " ").trim();
return (start > 0? "…": "") + s
+ (end < text.length()? "…": "");
}

// ---------- comic next episode ----------

private static boolean sameBook(BookStore.Book a,
BookStore.Book b) {
if (a == null || b == null) return false;
if (!a.hash.isEmpty() && a.hash.equals(b.hash)) return true;
if (!a.id.isEmpty() && a.id.equals(b.id)) return true;
if (!a.legacyId.isEmpty()
&& a.legacyId.equals(b.legacyId)) return true;
return a.title.equals(b.title) && a.size == b.size
&& a.size > 0;
}

/**
* Next episode after current within its comic series
* (ComicSeries grouping/order: same folder = same series,
* episodes in part/volume order). Only comic-shelf books
* take part; null when current is the last episode, not
* in a series, or not found.
*/
public static BookStore.Book nextEpisode(
List<BookStore.Book> all, BookStore.Book current) {
if (all == null || current == null) return null;
List<BookStore.Book> comics = new ArrayList<>();
for (BookStore.Book b: all) {
if (BookFormats.SHELF_COMIC.equals(
BookFormats.shelfOf(b.format, b.shelf, b.comicFolder)))
comics.add(b);
}
for (ComicSeries.Series s: ComicSeries.group(comics)) {
for (int i = 0; i < s.books.size(); i++) {
if (sameBook(s.books.get(i), current))
return i + 1 < s.books.size()
? s.books.get(i + 1): null;
}
}
return null;
}

// ---------- TTS ----------

/** One speakable chunk with its char range in the book. */
public static class Chunk {
public String text = "";
public int start;
public int end;
}

/** Strip image markers / markdown noise for speech. */
public static String cleanForTts(String s) {
if (s == null) return "";
return s.replaceAll("\\[\\[IMG:[^\\]]*\\]\\]", " ")
.replaceAll("(?m)^\\s{0,3}#{1,6}\\s*", "")
.replace("*", "").replace("`", "")
.replaceAll("[ \\t]+", " ")
.trim();
}

/**
* Split text from startOffset into speakable chunks of at
* most maxChars, breaking at sentence ends (。！？… or
* newline) when possible. Chunks whose cleaned text is
* empty are dropped; start/end keep book offsets so the
* reader can follow along / save progress.
*/
public static List<Chunk> ttsChunks(String text,
int startOffset, int maxChars) {
List<Chunk> out = new ArrayList<>();
if (text == null) return out;
int max = Math.max(50, maxChars);
int i = Math.max(0, Math.min(startOffset, text.length()));
while (i < text.length()) {
int hardEnd = Math.min(text.length(), i + max);
int end = hardEnd;
if (hardEnd < text.length()) {
int best = -1;
for (int k = i + max / 3; k < hardEnd; k++) {
char c = text.charAt(k);
if ("。！？…\n".indexOf(c) >= 0) best = k + 1;
}
if (best > i) end = best;
}
String cleaned = cleanForTts(text.substring(i, end));
if (!cleaned.isEmpty()) {
Chunk c = new Chunk();
c.text = cleaned;
c.start = i;
c.end = end;
out.add(c);
}
i = end;
}
return out;
}

// ---------- notes export ----------

private static String positionOf(Annotations.Entry e) {
if (e.pdfPage >= 0 && e.offset == 0)
return "第 " + (e.pdfPage + 1) + " 頁";
if (e.textLen > 0)
return String.format(Locale.TAIWAN, "%.0f%%",
e.offset * 100.0 / e.textLen);
if (e.pdfPage >= 0) return "第 " + (e.pdfPage + 1) + " 頁";
return "";
}

private static String dateOf(long ms) {
if (ms <= 0) return "";
java.text.SimpleDateFormat f =
new java.text.SimpleDateFormat(
"yyyy-MM-dd HH:mm", Locale.TAIWAN);
return f.format(new java.util.Date(ms));
}

/**
* Plain-text notes export for one book: bookmarks then
* highlights, each with position, quote, style and date.
* Deleted entries are excluded. exportDate is supplied by
* the caller (keeps this pure/testable).
*/
public static String notesExport(String bookTitle,
List<Annotations.Entry> bookmarks,
List<Annotations.Entry> highlights,
String exportDate) {
StringBuilder sb = new StringBuilder();
sb.append("哈寶寶閱讀器 筆記匯出\n");
sb.append("書名：").append(bookTitle == null
? "": bookTitle).append('\n');
if (exportDate!= null &&!exportDate.isEmpty())
sb.append("匯出時間：").append(exportDate).append('\n');
int bm = 0, hl = 0;
if (bookmarks!= null) for (Annotations.Entry e: bookmarks)
if (!e.isDeleted()) bm++;
if (highlights!= null) for (Annotations.Entry e: highlights)
if (!e.isDeleted()) hl++;
sb.append("書籤 ").append(bm).append(" 條、畫線 ")
.append(hl).append(" 條\n");
sb.append("\n\u3010\u66f8\u7c64\u3011\n");
if (bm == 0) sb.append("（無）\n");
if (bookmarks!= null) for (Annotations.Entry e: bookmarks) {
if (e.isDeleted()) continue;
sb.append("- ");
String pos = positionOf(e);
if (!pos.isEmpty()) sb.append('[').append(pos).append("] ");
if (!e.quote.isEmpty()) sb.append(e.quote);
String d = dateOf(e.createdAt);
if (!d.isEmpty()) sb.append("（").append(d).append('）');
sb.append('\n');
}
sb.append("\n\u3010\u756b\u7dda\u3011\n");
if (hl == 0) sb.append("（無）\n");
if (highlights!= null) for (Annotations.Entry e: highlights) {
if (e.isDeleted()) continue;
sb.append("- ");
String pos = positionOf(e);
if (!pos.isEmpty()) sb.append('[').append(pos).append("] ");
            sb.append("\u3010")
                    .append(Annotations.styleLabel(e.color, e.style))
                    .append("\u3011");
if (!e.quote.isEmpty()) sb.append(e.quote);
String d = dateOf(e.createdAt);
if (!d.isEmpty()) sb.append("（").append(d).append('）');
sb.append('\n');
}
return sb.toString();
}

/** Safe export file name from a book title. */
public static String notesFileName(String bookTitle) {
String t = bookTitle == null? "": bookTitle.trim()
.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
if (t.isEmpty()) t = "未命名";
if (t.length() > 60) t = t.substring(0, 60);
return t + "-筆記.txt";
}
}
