package com.kang.watermelonreader;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
* Comic bookshelf series grouping (Kang's rule: everything in
* the same folder is one series): the comic shelf is two
* levels — series first, then episodes. A book scanned from
* a subfolder takes that folder's name as its series name,
* whatever its file name says (Comics/JOJO/第1部01卷.zip ->
* series JOJO; 魁男塾/第18卷 -> 魁男塾). The folder name is
* recorded at scan time (Book.sourceFolder, synced), so a
* downloaded copy on another device groups the same way.
* Only loose files sitting directly in an added root folder
* (sourceFolder empty — the scan records no folder for them,
* so a Comics root never becomes one giant series) group by
* file name: title minus a trailing episode marker (第01集,
* 第2卷, 第3話, vol.2, ep5, #3, (4), [5], - 07, _08,
* 上/中/下 …). Loose titles whose marker cannot be
* recognised stay their own single-book series — never
* merged on a guess.
* Pure Java, JVM-testable (tests/ComicSeriesTest).
*/
public final class ComicSeries {
private ComicSeries() {}

public static class Series {
public String key = ""; // normalised grouping key
public String name = ""; // display name
public boolean fromFolder = false; // name is the subfolder name
public final List<BookStore.Book> books = new ArrayList<>();
public BookStore.Book coverBook() {
return books.isEmpty()? null: books.get(0);
}
}

// Part+episode marker: 第1部01卷 / 第2部 第03話 / 第3部-4集.
// Group 1 = part, group 2 = episode. Must precede the plain
// 第X卷 marker, and ordering must compare part before episode
// (第1部02卷 < 第3部01卷 even though 2 > 1).
private static final Pattern PART_EPISODE = Pattern.compile(
"[\\s\\-_·・:：]*第\\s*(\\d{1,3})\\s*部[\\s\\-_·・:：]*"
+ "(?:第\\s*)?(\\d{1,4})\\s*[集卷話回冊册期章]?\\s*$");
// Part only: 第1部 / 作品 第2部. Group 1 = part.
private static final Pattern PART_ONLY = Pattern.compile(
"[\\s\\-_·・:：]*第\\s*(\\d{1,3})\\s*部\\s*$");

// Trailing episode markers, most specific first. Group 1 =
// episode number when numeric (PART_EPISODE: group 2).
// Applied repeatedly so "作品 第01集 (全)"-style tails still
// resolve.
private static final Pattern[] MARKERS = {
PART_EPISODE,
PART_ONLY,
// 第01集 / 第 2 卷 / 第3話 / 第4回 / 第5冊 / 第6期 / 第7章
Pattern.compile("[\\s\\-_·・:：]*第\\s*(\\d{1,4})\\s*[集卷話回冊册期章]\\s*$"),
// vol.2 / Vol 3 / volume 4 / v5 (v only with separator/dot)
Pattern.compile("[\\s\\-_·・:：]*(?:vol(?:ume)?\\.?|ep(?:isode)?\\.?|chapter|ch\\.)\\s*(\\d{1,4})\\s*$",
Pattern.CASE_INSENSITIVE),
Pattern.compile("[\\s\\-_]+v(\\d{1,4})\\s*$",
Pattern.CASE_INSENSITIVE),
// #3
Pattern.compile("[\\s\\-_]*#(\\d{1,4})\\s*$"),
// (4) [5] （7）
        Pattern.compile("[\\s\\-_]*[\\(\\[\u3010\uff08](\\d{1,4})[\\)\\]\u3011\uff09]\\s*$"),
// （上） (中)
        Pattern.compile("[\\s\\-_]*[\\(\\[\u3010\uff08](\u4e0a|\u4e2d|\u4e0b)[\\)\\]\u3011\uff09]\\s*$"),
// - 07 / _08 / space 9 (1-3 digits only, so years and
// model numbers are not treated as episodes)
Pattern.compile("[\\s\\-_]+(\\d{1,3})\\s*$"),
// 作品07 (digits glued to a CJK title, 1-3 digits)
Pattern.compile("(?<=[\\u4e00-\\u9fff\\u3040-\\u30ff])(\\d{1,3})\\s*$"),
// Bare episode only, no series name in the title at all:
// 18卷 / 3話 (the 第X卷 form is the first pattern above)
Pattern.compile("^\\s*(\\d{1,4})\\s*[集卷話回冊册期章]\\s*$"),
// Bare number only: 01 / 7 (1-3 digits; a 4-digit year stays
// a title of its own)
Pattern.compile("^\\s*(\\d{1,3})\\s*$"),
};

// Edition descriptors after the episode marker, e.g.
// 第1部04卷全彩（90P） / 第3部02卷全彩（94P） (Kang's JOJO
// cbz): without stripping these first, the part/episode
// marker is not at the end, the volume sorts last, and a
// loose file forms its own series. Bracketed tails count
// only when they carry a letter or 頁 (page counts like
// 94P) — pure-number （4） and （上） stay episode markers.
private static final Pattern DESCRIPTOR_TAIL = Pattern.compile(
"[\\s\\-_·・:：]*(?:[（(\\[【][^）)\\]】]*[A-Za-z頁]"
+ "[^）)\\]】]*[）)\\]】]"
+ "|全彩版|全彩|彩色版|完全版|典藏版|新裝版)\\s*$");

private static String stripDescriptors(String s) {
String t = s.trim();
for (int i = 0; i < 4; i++) {
Matcher m = DESCRIPTOR_TAIL.matcher(t);
if (!m.find() || m.start() == 0) break;
t = trimTail(t.substring(0, m.start()));
if (t.isEmpty()) break;
}
return t;
}

/** Series base name: title minus trailing episode markers.
* Empty when the title is only an episode marker (第18卷) —
* the caller then falls back to the parent folder name. */
public static String baseName(String title) {
if (title == null) return "";
String s = stripDescriptors(title);
for (int round = 0; round < 3; round++) {
boolean stripped = false;
for (Pattern p: MARKERS) {
Matcher m = p.matcher(s);
if (m.find()) {
String base = trimTail(s.substring(0, m.start()));
// A marker covering the whole title leaves no series
// name: return "" so grouping can use the folder name.
if (base.isEmpty()) return "";
s = base;
stripped = true;
break;
}
}
if (!stripped) break;
}
return trimTail(s);
}

/** Episode number, or -1 when none recognised. 上/中/下 map
* to 1/2/3. 第1部01卷 gives 1 (the volume); use
* episodeOrderOf for ordering, which weighs the part first. */
public static int episodeOf(String title) {
if (title == null) return -1;
String s = stripDescriptors(title);
for (Pattern p: MARKERS) {
Matcher m = p.matcher(s);
if (m.find()) {
String g = m.groupCount() >= 2 && m.group(2) != null
? m.group(2) : m.group(1);
if ("上".equals(g)) return 1;
if ("中".equals(g)) return 2;
if ("下".equals(g)) return 3;
try { return Integer.parseInt(g);}
catch (NumberFormatException ignored) { return -1;}
}
}
return -1;
}

/** Ordering key inside a series, or -1 when no episode is
* recognised. Part+episode titles sort by part first, then
* episode (第1部01卷 < 第1部02卷 < 第3部01卷); a part-only
* title (第2部) sorts at the head of its part. Titles with
* no part count as part 0, i.e. before any 第X部 volume. */
public static long episodeOrderOf(String title) {
if (title == null) return -1;
String s = stripDescriptors(title);
Matcher m = PART_EPISODE.matcher(s);
if (m.find()) {
try {
return Long.parseLong(m.group(1)) * 10000L
+ Long.parseLong(m.group(2));
} catch (NumberFormatException ignored) { return -1; }
}
m = PART_ONLY.matcher(s);
if (m.find()) {
try { return Long.parseLong(m.group(1)) * 10000L; }
catch (NumberFormatException ignored) { return -1; }
}
return episodeOf(s);
}

private static String trimTail(String s) {
String t = s.trim();
while (!t.isEmpty()
&& "-_·・:：~～ ".indexOf(t.charAt(t.length() - 1)) >= 0)
t = t.substring(0, t.length() - 1).trim();
return t;
}

// Container folders that say nothing about the series: files
// sitting directly in one of these must not merge into a
// series literally called "Books" / 「漫畫」.
private static final java.util.Set<String> GENERIC_FOLDERS =
new java.util.HashSet<>(java.util.Arrays.asList(
"books", "book", "comics", "comic", "manga", "ebook",
"ebooks", "download", "downloads", "documents",
"document", "書籍", "漫畫", "電子書", "下載", "文件",
"書庫", "library"));

/** Parent folder name usable as a series name, or "" when it
* is blank or a generic container folder. */
public static String usableFolderName(String folder) {
if (folder == null) return "";
String f = folder.trim();
if (f.isEmpty()
|| GENERIC_FOLDERS.contains(f.toLowerCase(Locale.ROOT)))
return "";
return f;
}

private static String keyOf(String base) {
return base.toLowerCase(Locale.ROOT)
.replaceAll("\\s+", " ").trim();
}

/**
* Group comic-shelf books into series. Series are ordered by
* natural name order; episodes inside a series by episode
* order (part first, then 1,2,…,10 — never lexicographic),
* then natural title order. A one-book series displays the
* book's full original title, unless it came from a folder,
* in which case the folder (series) name stands.
*/
public static List<Series> group(List<BookStore.Book> books) {
Map<String, Series> byKey = new LinkedHashMap<>();
int anonymous = 0;
for (BookStore.Book b: books) {
// Folder first (Kang: same folder = same series): a book
// from a subfolder groups under the folder name regardless
// of its file name. Loose root files have no recorded
// folder and group by title instead.
String folder = usableFolderName(b.sourceFolder);
String base = !folder.isEmpty()? folder: baseName(b.title);
String key;
if (!base.isEmpty()) {
key = keyOf(base);
} else {
// No series name anywhere: never merge on a guess —
// two unrelated 「第1卷」 must stay two series.
key = "single:" + (!b.id.isEmpty()? b.id
: b.title + "|" + b.size + "|" + (anonymous++));
}
Series s = byKey.get(key);
if (s == null) {
s = new Series();
s.key = key;
s.name = base.isEmpty()? b.title: base;
byKey.put(key, s);
}
if (!folder.isEmpty()) s.fromFolder = true;
s.books.add(b);
}
List<Series> out = new ArrayList<>(byKey.values());
for (Series s: out) {
s.books.sort((a, b) -> {
long ea = episodeOrderOf(a.title);
long eb = episodeOrderOf(b.title);
if (ea >= 0 && eb >= 0 && ea!= eb)
return Long.compare(ea, eb);
if ((ea >= 0)!= (eb >= 0)) return ea >= 0? -1: 1;
return BookFormats.NATURAL_ORDER.compare(a.title, b.title);
});
if (s.books.size() == 1 && !s.fromFolder)
s.name = s.books.get(0).title;
}
out.sort((a, b) ->
BookFormats.NATURAL_ORDER.compare(a.name, b.name));
return out;
}
}
