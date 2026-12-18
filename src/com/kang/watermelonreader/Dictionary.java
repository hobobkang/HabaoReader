package com.kang.watermelonreader;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.StringReader;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.HttpsURLConnection;
import org.tukaani.xz.XZInputStream;

/**
* 查字典 (v2.2): long-press selected text lookup, online or
* offline, user chooses. Pure Java (JVM-testable) except the
* XZ stream from the already-bundled xz jar (CB7 support).
*
* Online (only the selected word is sent, nothing else — no
* book title, progress, or device info; HTTPS, no keys):
* - Chinese: 萌典 uni JSON (教育部《重編國語辭典修訂本》
* data, CC BY-ND 3.0 TW; entries shown unmodified with
* source attribution).
* - English: Wiktionary REST definition endpoint (official
* Wikimedia interface, no key, CC BY-SA, English
* definitions; User-Agent names the app).
* Responses are size-capped, parsed by the capped pull parser
* below, and reduced to plain text (HTML stripped) — nothing
* returned by a server is ever executed or rendered as markup.
*
* Offline (downloaded only when the user picks 離線查, never
* bundled in the APK): the same MoE dictionary data
* (g0v/moedict-data dict-revised.json.xz, pinned commit) plus
* ECDICT English-Chinese (skywind3000/ECDICT ecdict.csv,
* pinned commit, MIT; simplified-Chinese glosses are
* converted to traditional at display time by the caller).
* Downloads are HTTPS to an allowlisted host with size caps;
* the XZ is a single decompressed stream (no archive entries,
* so no path traversal), decompressed size is capped, entry
* counts and headers are validated, SHA-256 of both sources
* and of every converted shard is recorded in a manifest, and
* shard sizes are re-checked before each lookup. Converted
* shards use fixed file names generated from an integer.
*/
public final class Dictionary {
private Dictionary() {}

public static final String MOEDICT_ONLINE_BASE =
"https://www.moedict.tw/uni/";
public static final String WIKTIONARY_BASE =
"https://en.wiktionary.org/api/rest_v1"
+ "/page/definition/";
// Pinned upstream commits (verified 2026-12-18): the pack
// content cannot silently change under the same URL.
public static final String MOEDICT_DATA_URL =
"https://raw.githubusercontent.com/g0v/moedict-data/"
+ "a6dc997417507eb510fc29822bc514de2c92728c/"
+ "dict-revised.json.xz";
public static final String ECDICT_URL =
"https://raw.githubusercontent.com/skywind3000/"
+ "ECDICT/39cfb9672c0906b63569e0453c2e6abfb9ab182a/"
+ "ecdict.csv";

private static final String USER_AGENT =
"HabaoReader/2.2 (dictionary lookup)";
private static final int ONLINE_CAP_BYTES = 2 * 1024 * 1024;
private static final long MOEDICT_XZ_CAP = 64L * 1024 * 1024;
private static final long MOEDICT_JSON_CAP =
320L * 1024 * 1024;
private static final long ECDICT_CAP = 128L * 1024 * 1024;
private static final int SHARDS = 64;
private static final String MANIFEST = "manifest.txt";

public static final class Result {
public String title = "";
public String body = "";
/** Attribution line shown under the entry. */
public String source = "";
/** The term actually found (prefix fallback). */
public String foundTerm = "";
}

public static class NotFound extends Exception {
public NotFound(String term) { super(term);}
}

public interface Progress {
void onProgress(String stage, int percent);
}

// ---------- selection cleaning / language ----------

/** Trim a raw selection down to a lookup term: collapse
* whitespace, strip surrounding punctuation/quotes.
* Returns "" when nothing lookup-able remains. */
public static String cleanSelection(String raw) {
if (raw == null) return "";
String s = raw.replaceAll("\\s+", " ").trim();
int a = 0, b = s.length();
while (a < b && isStripChar(s.charAt(a))) a++;
while (b > a && isStripChar(s.charAt(b - 1))) b--;
return s.substring(a, b).trim();
}

private static boolean isStripChar(char c) {
return "，。、；：？！·…—「」『』《》〈〉（）()[]{}"
.indexOf(c) >= 0
|| c == '"' || c == '\'' || c == '“' || c == '”'
|| c == '‘' || c == '’' || c == ',' || c == '.'
|| c == ';' || c == ':' || c == '?' || c == '!'
|| c == ' ' || c == '　';
}

/** Mostly ASCII letters (English word/phrase) vs CJK. */
public static boolean isEnglishTerm(String term) {
int letters = 0, cjk = 0;
for (int i = 0; i < term.length(); i++) {
char c = term.charAt(i);
if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))
letters++;
else if (c >= 0x2E80) cjk++;
}
return letters > 0 && cjk == 0;
}

/** Lookup candidates for an English term: as-is, lower
* case, then simple inflection stripping (plural, -ed,
* -ing with doubled-letter and silent-e variants). The
* offline pack has no lemma table, and Wiktionary 404s
* on some inflected forms, so both paths try these. */
public static List<String> englishCandidates(String term) {
List<String> out = new ArrayList<>();
String t = term.trim();
addCandidate(out, t);
String lower = t.toLowerCase(Locale.ROOT);
addCandidate(out, lower);
if (lower.indexOf(' ') >= 0) return out;
if (lower.endsWith("'s") && lower.length() > 2)
addCandidate(out, lower.substring(0,
lower.length() - 2));
if (lower.endsWith("ies") && lower.length() > 4)
addCandidate(out, lower.substring(0,
lower.length() - 3) + "y");
if (lower.endsWith("es") && lower.length() > 3)
addCandidate(out, lower.substring(0,
lower.length() - 2));
if (lower.endsWith("s") &&!lower.endsWith("ss")
&& lower.length() > 2)
addCandidate(out, lower.substring(0,
lower.length() - 1));
if (lower.endsWith("ied") && lower.length() > 4)
addCandidate(out, lower.substring(0,
lower.length() - 3) + "y");
if (lower.endsWith("ed") && lower.length() > 3) {
String stem = lower.substring(0, lower.length() - 2);
addCandidate(out, stem);
addCandidate(out, stem + "e");
if (stem.length() > 2
&& stem.charAt(stem.length() - 1)
== stem.charAt(stem.length() - 2))
addCandidate(out, stem.substring(0,
stem.length() - 1));
}
if (lower.endsWith("ing") && lower.length() > 4) {
String stem = lower.substring(0, lower.length() - 3);
addCandidate(out, stem);
addCandidate(out, stem + "e");
if (stem.length() > 2
&& stem.charAt(stem.length() - 1)
== stem.charAt(stem.length() - 2))
addCandidate(out, stem.substring(0,
stem.length() - 1));
}
return out;
}

private static void addCandidate(List<String> out, String s) {
if (s!= null &&!s.isEmpty() &&!out.contains(s))
out.add(s);
}

// ---------- plain-text reduction ----------

/** Strip HTML tags/entities from a Wiktionary definition.
* The result is only ever shown as plain text. */
public static String stripHtml(String html) {
if (html == null) return "";
String s = html.replaceAll("(?is)<[^>]*>", "");
s = s.replace("&nbsp;", " ")
.replace("&amp;", "&")
.replace("&lt;", "<")
.replace("&gt;", ">")
.replace("&quot;", "\"")
.replace("&#39;", "'")
.replace("&apos;", "'");
return s.replaceAll("\\s+", " ").trim();
}

/** MoE data markup: `詞~ is a cross-reference link to 詞,
* and &2510e_.png; is a rare character given by code
* point. Render both as the plain characters. */
public static String cleanMoedictMarkup(String s) {
if (s == null) return "";
StringBuilder out = new StringBuilder(s.length());
for (int i = 0; i < s.length(); i++) {
char c = s.charAt(i);
if (c == '`' || c == '~') continue;
if (c == '&') {
int semi = s.indexOf(';', i);
if (semi > i && semi - i <= 12) {
String ent = s.substring(i + 1, semi);
if (ent.endsWith("_.png"))
ent = ent.substring(0, ent.length() - 5);
try {
int cp = Integer.parseInt(ent, 16);
if (cp >= 0x2E80 && cp <= 0x2FFFF) {
out.appendCodePoint(cp);
i = semi;
continue;
}
} catch (NumberFormatException ignored) {}
}
}
out.append(c);
}
return out.toString().trim();
}

/** dict-revised single-character titles may be a hex code
* point ("96fb") instead of the character itself. */
static String decodeMoedictTitle(String title) {
if (title!= null && title.matches("[0-9a-f]{4,6}")) {
try {
int cp = Integer.parseInt(title, 16);
if (cp >= 0x2E80 && cp <= 0x2FFFF)
return new String(Character.toChars(cp));
} catch (NumberFormatException ignored) {}
}
return title == null? "": title;
}

// ---------- capped JSON pull parser ----------

/** Minimal streaming JSON reader with depth and string
* caps, so a hostile or broken response cannot exhaust
* memory. Tokens: {} [] name string number literal. */
static final class JsonPull {
private final Reader in;
private int pushed = -2;
private long charsRead = 0;
private final long charCap;
String value = "";

JsonPull(Reader in, long charCap) {
this.in = in;
this.charCap = charCap;
}

private int read() throws IOException {
int c;
if (pushed!= -2) {
c = pushed;
pushed = -2;
} else {
c = in.read();
}
if (c >= 0 && ++charsRead > charCap)
throw new IOException("JSON too large");
return c;
}

private int peek() throws IOException {
if (pushed == -2) pushed = in.read();
return pushed;
}

private void skipWs() throws IOException {
int c;
while ((c = peek()) == ' ' || c == '\t'
|| c == '\n' || c == '\r' || c == 0xFEFF)
read();
}

/** Next token char: one of {}[],: or 'S' string
* (value set), 'L' literal (value set), -1 EOF. */
int next() throws IOException {
skipWs();
int c = read();
if (c < 0) return -1;
if ("{}[],:".indexOf(c) >= 0) return c;
if (c == '"') {
value = readString();
return 'S';
}
// number / true / false / null
StringBuilder sb = new StringBuilder();
sb.append((char) c);
while (true) {
int p = peek();
if (p < 0 || ",}] \t\n\r".indexOf(p) >= 0) break;
sb.append((char) read());
if (sb.length() > 64)
throw new IOException("JSON literal too long");
}
value = sb.toString();
return 'L';
}

private String readString() throws IOException {
StringBuilder sb = new StringBuilder();
while (true) {
int c = read();
if (c < 0) throw new IOException("unterminated string");
if (c == '"') break;
if (c == '\\') {
int e = read();
switch (e) {
case 'n': sb.append('\n'); break;
case 'r': sb.append('\r'); break;
case 't': sb.append('\t'); break;
case 'b': sb.append('\b'); break;
case 'f': sb.append('\f'); break;
case 'u': {
int cp = 0;
for (int i = 0; i < 4; i++) {
int h = Character.digit(read(), 16);
if (h < 0) throw new IOException(
"bad unicode escape");
cp = cp * 16 + h;
}
sb.append((char) cp);
break;
}
default: sb.append((char) e); break;
}
} else {
sb.append((char) c);
}
if (sb.length() > 200_000)
throw new IOException("JSON string too long");
}
return sb.toString();
}

/** Skip one value whose first token is {@code tok}. */
void skipValue(int tok) throws IOException {
skipValue(tok, 0);
}

private void skipValue(int tok, int depth)
throws IOException {
if (depth > 32)
throw new IOException("JSON nested too deep");
if (tok == '{') {
int t = next();
if (t == '}') return;
while (true) {
if (t!= 'S')
throw new IOException("expected name");
expect(':');
skipValue(next(), depth + 1);
t = next();
if (t == '}') return;
if (t!= ',')
throw new IOException("expected, or}");
t = next();
}
} else if (tok == '[') {
int t = next();
if (t == ']') return;
while (true) {
skipValue(t, depth + 1);
t = next();
if (t == ']') return;
if (t!= ',')
throw new IOException("expected, or]");
t = next();
}
}
// 'S' / 'L' are already consumed.
}

void expect(int tok) throws IOException {
int t = next();
if (t!= tok)
throw new IOException("expected " + (char) tok
+ " got " + (t < 0? "EOF"
: String.valueOf((char) t)));
}
}

// ---------- MoE entry parsing (online + offline) ----------

/** Parse one MoE entry object (the uni endpoint shape, and
* each element of dict-revised.json). The opening '{' must
* already be consumed. Returns {title, body}. */
static String[] parseMoedictEntry(JsonPull p,
boolean includeQuotes) throws IOException {
String title = "";
StringBuilder body = new StringBuilder();
int t = p.next();
if (t == '}') return new String[]{title, ""};
while (true) {
if (t!= 'S') throw new IOException("expected name");
String name = p.value;
p.expect(':');
if ("title".equals(name)) {
int v = p.next();
if (v == 'S') title = decodeMoedictTitle(p.value);
else p.skipValue(v);
} else if ("heteronyms".equals(name)) {
parseHeteronyms(p, body, includeQuotes);
} else {
p.skipValue(p.next());
}
t = p.next();
if (t == '}') break;
if (t!= ',') throw new IOException("expected, or}");
t = p.next();
}
return new String[]{title, body.toString().trim()};
}

private static void parseHeteronyms(JsonPull p,
StringBuilder body, boolean includeQuotes)
throws IOException {
int t = p.next();
if (t!= '[') {
p.skipValue(t);
return;
}
t = p.next();
if (t == ']') return;
boolean firstHet = true;
while (true) {
if (t!= '{') throw new IOException("expected {");
String bopomofo = "", pinyin = "";
StringBuilder defs = new StringBuilder();
int n = 0;
int u = p.next();
if (u!= '}') {
while (true) {
if (u!= 'S')
throw new IOException("expected name");
String name = p.value;
p.expect(':');
if ("bopomofo".equals(name)
|| "pinyin".equals(name)) {
int v = p.next();
if (v == 'S') {
if ("bopomofo".equals(name))
bopomofo = p.value;
else pinyin = p.value;
} else p.skipValue(v);
} else if ("definitions".equals(name)) {
n = parseDefinitions(p, defs, n,
includeQuotes);
} else {
p.skipValue(p.next());
}
u = p.next();
if (u == '}') break;
if (u!= ',')
throw new IOException("expected, or}");
u = p.next();
}
}
if (!firstHet) body.append("\n\n");
firstHet = false;
if (!bopomofo.isEmpty() ||!pinyin.isEmpty()) {
body.append(bopomofo);
if (!pinyin.isEmpty())
body.append("（").append(pinyin).append("）");
body.append("\n");
}
body.append(defs.toString().trim());
t = p.next();
if (t == ']') break;
if (t!= ',') throw new IOException("expected, or]");
t = p.next();
}
}

private static int parseDefinitions(JsonPull p,
StringBuilder defs, int n, boolean includeQuotes)
throws IOException {
int t = p.next();
if (t!= '[') {
p.skipValue(t);
return n;
}
t = p.next();
if (t == ']') return n;
while (true) {
if (t!= '{') throw new IOException("expected {");
String type = "", def = "";
List<String> examples = new ArrayList<>();
List<String> quotes = new ArrayList<>();
int u = p.next();
if (u!= '}') {
while (true) {
if (u!= 'S')
throw new IOException("expected name");
String name = p.value;
p.expect(':');
if ("type".equals(name) || "def".equals(name)) {
int v = p.next();
if (v == 'S') {
if ("type".equals(name)) type = p.value;
else def = p.value;
} else p.skipValue(v);
} else if ("example".equals(name)
|| "quote".equals(name)) {
List<String> sink = "example".equals(name)
? examples: quotes;
int v = p.next();
if (v == '[') {
int w = p.next();
if (w!= ']') {
while (true) {
if (w == 'S') sink.add(p.value);
else p.skipValue(w);
w = p.next();
if (w == ']') break;
if (w!= ',') throw new IOException(
"expected, or]");
w = p.next();
}
}
} else if (v == 'S') {
sink.add(p.value);
} else {
p.skipValue(v);
}
} else {
p.skipValue(p.next());
}
u = p.next();
if (u == '}') break;
if (u!= ',')
throw new IOException("expected, or}");
u = p.next();
}
}
String cleanDef = cleanMoedictMarkup(def);
if (!cleanDef.isEmpty()) {
n++;
defs.append(n).append(". ");
if (!type.isEmpty())
defs.append("");
defs.append(cleanDef).append("\n");
for (String ex: examples) {
String c = cleanMoedictMarkup(ex);
if (!c.isEmpty())
defs.append("　例：").append(c)
.append("\n");
}
if (includeQuotes) {
for (String q: quotes) {
String c = cleanMoedictMarkup(q);
if (!c.isEmpty())
defs.append("　引：").append(c)
.append("\n");
}
}
}
t = p.next();
if (t == ']') break;
if (t!= ',') throw new IOException("expected, or]");
t = p.next();
}
return n;
}

/** Wiktionary definition JSON -> plain-text body (English
* section only). */
static String parseWiktionary(Reader reader)
throws IOException {
JsonPull p = new JsonPull(reader, ONLINE_CAP_BYTES);
StringBuilder body = new StringBuilder();
int t = p.next();
if (t!= '{') throw new IOException("expected {");
t = p.next();
if (t == '}') return "";
while (true) {
if (t!= 'S') throw new IOException("expected name");
String lang = p.value;
p.expect(':');
if ("en".equals(lang)) {
parseWiktionaryLang(p, body);
} else {
p.skipValue(p.next());
}
t = p.next();
if (t == '}') break;
if (t!= ',') throw new IOException("expected, or}");
t = p.next();
}
return body.toString().trim();
}

private static void parseWiktionaryLang(JsonPull p,
StringBuilder body) throws IOException {
int t = p.next();
if (t!= '[') {
p.skipValue(t);
return;
}
t = p.next();
if (t == ']') return;
while (true) {
if (t!= '{') throw new IOException("expected {");
String pos = "";
StringBuilder defs = new StringBuilder();
int n = 0;
int u = p.next();
if (u!= '}') {
while (true) {
if (u!= 'S')
throw new IOException("expected name");
String name = p.value;
p.expect(':');
if ("partOfSpeech".equals(name)) {
int v = p.next();
if (v == 'S') pos = p.value;
else p.skipValue(v);
} else if ("definitions".equals(name)) {
int v = p.next();
if (v == '[') {
int w = p.next();
if (w!= ']') {
while (true) {
if (w!= '{')
throw new IOException(
"expected {");
String def = "";
List<String> examples =
new ArrayList<>();
int x = p.next();
if (x!= '}') {
while (true) {
if (x!= 'S')
throw new IOException(
"expected name");
String dn = p.value;
p.expect(':');
if ("definition"
.equals(dn)) {
int y = p.next();
if (y == 'S')
def = p.value;
else p.skipValue(y);
} else if ("examples"
.equals(dn)) {
int y = p.next();
if (y == '[') {
int z = p.next();
if (z!= ']') {
while (true) {
if (z == 'S')
examples.add(p.value);
else
p.skipValue(z);
z = p.next();
if (z == ']')
break;
if (z!= ',')
throw new IOException("expected, or]");
z = p.next();
}
}
} else {
p.skipValue(y);
}
} else {
p.skipValue(p.next());
}
x = p.next();
if (x == '}') break;
if (x!= ',')
throw new IOException(
"expected, or}");
x = p.next();
}
}
String clean = stripHtml(def);
if (!clean.isEmpty()) {
n++;
defs.append(n).append(". ")
.append(clean)
.append("\n");
for (String ex: examples) {
String c = stripHtml(ex);
if (!c.isEmpty())
defs.append("　例：")
.append(c)
.append("\n");
}
}
w = p.next();
if (w == ']') break;
if (w!= ',')
throw new IOException(
"expected, or]");
w = p.next();
}
}
} else {
p.skipValue(v);
}
} else {
p.skipValue(p.next());
}
u = p.next();
if (u == '}') break;
if (u!= ',')
throw new IOException("expected, or}");
u = p.next();
}
}
if (defs.length() > 0) {
if (body.length() > 0) body.append("\n");
if (!pos.isEmpty())
body.append(pos).append("\n");
body.append(defs.toString().trim()).append("\n");
}
t = p.next();
if (t == ']') break;
if (t!= ',') throw new IOException("expected, or]");
t = p.next();
}
}

// ---------- HTTPS (allowlist, caps, no cookies) ----------

private static HttpsURLConnection openHttps(String url,
String... allowedHosts) throws IOException {
String current = url;
for (int hop = 0; hop <= 3; hop++) {
URL u = new URL(current);
if (!"https".equals(u.getProtocol()))
throw new IOException("not https: " + current);
boolean ok = false;
for (String h: allowedHosts)
if (h.equals(u.getHost())) ok = true;
if (!ok)
throw new IOException("host not allowed: "
+ u.getHost());
HttpsURLConnection conn =
(HttpsURLConnection) u.openConnection();
conn.setInstanceFollowRedirects(false);
conn.setConnectTimeout(15000);
conn.setReadTimeout(30000);
conn.setUseCaches(false);
conn.setRequestProperty("User-Agent", USER_AGENT);
conn.setRequestProperty("Accept",
"application/json, text/plain, */*");
int code = conn.getResponseCode();
if (code >= 300 && code < 400) {
String loc = conn.getHeaderField("Location");
conn.disconnect();
if (loc == null)
throw new IOException("redirect without location");
current = new URL(u, loc).toString();
continue;
}
return conn;
}
throw new IOException("too many redirects");
}

private static String readCapped(InputStream in, int cap)
throws IOException {
java.io.ByteArrayOutputStream out =
new java.io.ByteArrayOutputStream();
byte[] buf = new byte[8192];
int n;
while ((n = in.read(buf)) > 0) {
if (out.size() + n > cap)
throw new IOException("response too large");
out.write(buf, 0, n);
}
return new String(out.toByteArray(),
StandardCharsets.UTF_8);
}

private static String encodePathSegment(String term)
throws IOException {
return URLEncoder.encode(term, "UTF-8")
.replace("+", "%20");
}

/** Online lookup. Sends only the term (and, on a miss,
* shorter prefixes / inflection variants of it). */
public static Result onlineLookup(String term)
throws IOException, NotFound {
return onlineLookup(term, null);
}

/** @param cancelled optional flag checked between
* candidate requests (dialog closed = stop sending). */
public static Result onlineLookup(String term,
java.util.concurrent.atomic.AtomicBoolean cancelled)
throws IOException, NotFound {
if (isEnglishTerm(term)) {
for (String cand: englishCandidates(term)) {
if (cancelled!= null && cancelled.get())
throw new IOException("已取消查詢");
HttpsURLConnection conn = openHttps(
WIKTIONARY_BASE + encodePathSegment(cand),
"en.wiktionary.org");
try {
int code = conn.getResponseCode();
if (code == 404) continue;
if (code!= 200)
throw new IOException("Wiktionary HTTP "
+ code);
String json;
try (InputStream in = conn.getInputStream()) {
json = readCapped(in, ONLINE_CAP_BYTES);
}
String body = parseWiktionary(
new StringReader(json));
if (body.isEmpty()) continue;
Result r = new Result();
r.title = cand;
r.foundTerm = cand;
r.body = body;
r.source = "來源：Wiktionary（英文釋義，"
+ "CC BY-SA）";
return r;
} finally {
conn.disconnect();
}
}
throw new NotFound(term);
}
// Chinese: exact, then longest prefix that is an entry.
for (int len = term.length(); len >= 1; len--) {
if (cancelled!= null && cancelled.get())
throw new IOException("已取消查詢");
String cand = term.substring(0, len);
HttpsURLConnection conn = openHttps(
MOEDICT_ONLINE_BASE + encodePathSegment(cand),
"www.moedict.tw", "moedict.tw");
try {
int code = conn.getResponseCode();
if (code == 404) continue;
if (code!= 200)
throw new IOException("萌典 HTTP " + code);
String json;
try (InputStream in = conn.getInputStream()) {
json = readCapped(in, ONLINE_CAP_BYTES);
}
JsonPull p = new JsonPull(
new StringReader(json), ONLINE_CAP_BYTES);
if (p.next()!= '{')
throw new IOException("萌典回傳格式不符");
String[] entry = parseMoedictEntry(p, true);
if (entry[1].isEmpty()) continue;
Result r = new Result();
r.title = entry[0].isEmpty()? cand: entry[0];
r.foundTerm = cand;
r.body = entry[1];
r.source = "來源：萌典（教育部《重編國語辭典"
+ "修訂本》，CC BY-ND 3.0 TW）";
return r;
} finally {
conn.disconnect();
}
}
throw new NotFound(term);
}

// ---------- offline pack ----------

static int shardOf(String key) {
return (key.hashCode() & 0x7fffffff) % SHARDS;
}

private static String shardName(String prefix, int shard) {
return prefix + "-" + (shard < 10? "0": "") + shard
+ ".tsv";
}

static String escapeField(String s) {
return s.replace("\\", "\\\\")
.replace("\t", "\\t")
.replace("\n", "\\n")
.replace("\r", "\\r");
}

static String unescapeField(String s) {
StringBuilder out = new StringBuilder(s.length());
for (int i = 0; i < s.length(); i++) {
char c = s.charAt(i);
if (c == '\\' && i + 1 < s.length()) {
char e = s.charAt(++i);
if (e == 'n') out.append('\n');
else if (e == 't') out.append('\t');
else if (e == 'r') out.append('\r');
else out.append(e);
} else {
out.append(c);
}
}
return out.toString();
}

/** Streaming CSV record reader (quoted fields, embedded
* commas/newlines), with field/record caps. */
static final class CsvReader {
private final Reader in;
private int pushed = -2;

CsvReader(Reader in) { this.in = in;}

private int read() throws IOException {
if (pushed!= -2) {
int c = pushed;
pushed = -2;
return c;
}
return in.read();
}

private int peek() throws IOException {
if (pushed == -2) pushed = in.read();
return pushed;
}

/** Next record, or null at EOF. */
List<String> nextRecord() throws IOException {
if (peek() < 0) return null;
List<String> fields = new ArrayList<>();
StringBuilder field = new StringBuilder();
boolean quoted = false;
while (true) {
int c = read();
if (c < 0) {
fields.add(field.toString());
return fields;
}
if (quoted) {
if (c == '"') {
if (peek() == '"') {
read();
field.append('"');
} else {
quoted = false;
}
} else {
field.append((char) c);
}
} else if (c == '"' && field.length() == 0) {
quoted = true;
} else if (c == ',') {
fields.add(field.toString());
field.setLength(0);
if (fields.size() > 32)
throw new IOException("CSV too many fields");
} else if (c == '\n') {
fields.add(field.toString());
return fields;
} else if (c!= '\r') {
field.append((char) c);
}
if (field.length() > 100_000)
throw new IOException("CSV field too long");
}
}
}

private static String sha256Hex(File f) throws IOException {
try {
MessageDigest md = MessageDigest.getInstance("SHA-256");
try (InputStream in = new FileInputStream(f)) {
byte[] buf = new byte[65536];
int n;
while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
}
StringBuilder sb = new StringBuilder();
for (byte b: md.digest())
sb.append(String.format(Locale.ROOT, "%02x", b));
return sb.toString();
} catch (java.security.NoSuchAlgorithmException e) {
throw new IOException(e);
}
}

/** Download to a fixed temp file with a size cap; returns
* the SHA-256 of what was received. */
private static String downloadTo(String url, File dest,
long cap, String stage, Progress progress)
throws IOException {
HttpsURLConnection conn = openHttps(url,
"raw.githubusercontent.com");
try {
int code = conn.getResponseCode();
if (code!= 200)
throw new IOException(stage + "下載失敗 HTTP "
+ code);
long total = conn.getContentLengthLong();
MessageDigest md;
try {
md = MessageDigest.getInstance("SHA-256");
} catch (java.security.NoSuchAlgorithmException e) {
throw new IOException(e);
}
long done = 0;
int lastPct = -1;
try (InputStream in = conn.getInputStream();
FileOutputStream out =
new FileOutputStream(dest)) {
byte[] buf = new byte[65536];
int n;
while ((n = in.read(buf)) > 0) {
done += n;
if (done > cap)
throw new IOException(stage
+ "檔案超過大小上限，已中止");
md.update(buf, 0, n);
out.write(buf, 0, n);
if (progress!= null && total > 0) {
int pct = (int) (done * 100 / total);
if (pct!= lastPct) {
lastPct = pct;
progress.onProgress(stage, pct);
}
}
}
}
StringBuilder sb = new StringBuilder();
for (byte b: md.digest())
sb.append(String.format(Locale.ROOT, "%02x", b));
return sb.toString();
} finally {
conn.disconnect();
}
}

private static final class ShardWriters implements AutoCloseable {
final BufferedWriter[] writers = new BufferedWriter[SHARDS];

ShardWriters(File dir, String prefix) throws IOException {
for (int i = 0; i < SHARDS; i++) {
File f = new File(dir, shardName(prefix, i));
writers[i] = new BufferedWriter(
new OutputStreamWriter(
new FileOutputStream(f),
StandardCharsets.UTF_8), 32768);
}
}

void put(String key, String body) throws IOException {
BufferedWriter w = writers[shardOf(key)];
w.write(escapeField(key));
w.write('\t');
w.write(escapeField(body));
w.write('\n');
}

@Override public void close() throws IOException {
IOException first = null;
for (BufferedWriter w: writers) {
if (w == null) continue;
try { w.close();}
catch (IOException e) {
if (first == null) first = e;
}
}
if (first!= null) throw first;
}
}

/** Reader that aborts past a character cap (decompressed
* size guard for the XZ stream). */
private static final class CappedReader extends Reader {
private final Reader in;
private final long cap;
private long count = 0;

CappedReader(Reader in, long cap) {
this.in = in;
this.cap = cap;
}

@Override public int read(char[] buf, int off, int len)
throws IOException {
int n = in.read(buf, off, len);
if (n > 0) {
count += n;
if (count > cap)
throw new IOException(
"字典資料解壓後超過大小上限，已中止");
}
return n;
}

@Override public void close() throws IOException {
in.close();
}
}

/**
* Download both sources and build the offline pack in
* {@code packDir} (replacing any previous pack only after
* the new one is complete and validated). Blocking; call
* off the UI thread.
*/
public static void downloadPack(File packDir,
Progress progress) throws IOException {
File parent = packDir.getParentFile();
if (parent == null) parent = packDir;
File tmpDir = new File(parent, packDir.getName() + "-tmp");
deleteRecursive(tmpDir);
if (!tmpDir.mkdirs())
throw new IOException("無法建立字典暫存目錄");
try {
// --- Chinese: MoE revised dictionary (xz JSON) ---
File xzFile = new File(tmpDir, "moedict.json.xz");
String zhSourceSha = downloadTo(MOEDICT_DATA_URL,
xzFile, MOEDICT_XZ_CAP,
"下載中文辭典", progress);
if (progress!= null)
progress.onProgress("整理中文辭典", -1);
int zhCount = 0;
try (InputStream raw = new FileInputStream(xzFile);
XZInputStream xz = new XZInputStream(raw, 128 * 1024);
Reader reader = new CappedReader(
new BufferedReader(
new InputStreamReader(xz,
StandardCharsets.UTF_8),
65536),
MOEDICT_JSON_CAP);
ShardWriters shards =
new ShardWriters(tmpDir, "zh")) {
JsonPull p = new JsonPull(reader, MOEDICT_JSON_CAP);
if (p.next()!= '[')
throw new IOException("中文辭典格式不符");
int t = p.next();
if (t!= ']') {
while (true) {
if (t!= '{')
throw new IOException("中文辭典格式不符");
String[] entry =
parseMoedictEntry(p, false);
if (!entry[0].isEmpty()
&&!entry[1].isEmpty()) {
shards.put(entry[0], entry[1]);
zhCount++;
}
t = p.next();
if (t == ']') break;
if (t!= ',')
throw new IOException("中文辭典格式不符");
t = p.next();
}
}
}
xzFile.delete();
if (zhCount < 100_000)
throw new IOException("中文辭典條目數異常（"
+ zhCount + "），已中止，不使用這份資料");

// --- English: ECDICT ---
File csvFile = new File(tmpDir, "ecdict.csv");
String enSourceSha = downloadTo(ECDICT_URL, csvFile,
ECDICT_CAP, "下載英漢辭典", progress);
if (progress!= null)
progress.onProgress("整理英漢辭典", -1);
int enCount = 0;
try (Reader reader = new BufferedReader(
new InputStreamReader(
new FileInputStream(csvFile),
StandardCharsets.UTF_8), 65536);
ShardWriters shards =
new ShardWriters(tmpDir, "en")) {
CsvReader csv = new CsvReader(reader);
List<String> header = csv.nextRecord();
if (header == null || header.size() < 4
||!"word".equals(header.get(0).trim())
||!"phonetic".equals(header.get(1).trim())
||!"definition".equals(
header.get(2).trim())
||!"translation".equals(
header.get(3).trim()))
throw new IOException("英漢辭典格式不符");
List<String> row;
while ((row = csv.nextRecord())!= null) {
if (row.size() < 4) continue;
String word = row.get(0).trim()
.toLowerCase(Locale.ROOT);
if (word.isEmpty() || word.length() > 64)
continue;
String phonetic = row.get(1).trim();
String definition = row.get(2).trim();
String translation = row.get(3).trim();
if (translation.isEmpty()
&& definition.isEmpty())
continue;
StringBuilder body = new StringBuilder();
if (!phonetic.isEmpty())
body.append("/").append(phonetic)
.append("/\n");
if (!translation.isEmpty())
body.append(translation);
else
body.append(definition);
shards.put(word, body.toString());
enCount++;
}
}
csvFile.delete();
if (enCount < 500_000)
throw new IOException("英漢辭典條目數異常（"
+ enCount + "），已中止，不使用這份資料");

// --- manifest with integrity data ---
StringBuilder manifest = new StringBuilder();
manifest.append("version=1\n");
manifest.append("zhCount=").append(zhCount)
.append('\n');
manifest.append("enCount=").append(enCount)
.append('\n');
manifest.append("zhSourceSha256=").append(zhSourceSha)
.append('\n');
manifest.append("enSourceSha256=").append(enSourceSha)
.append('\n');
for (String prefix: new String[]{"zh", "en"}) {
for (int i = 0; i < SHARDS; i++) {
File f = new File(tmpDir,
shardName(prefix, i));
manifest.append(f.getName()).append('=')
.append(f.length()).append(':')
.append(sha256Hex(f)).append('\n');
}
}
try (BufferedWriter w = new BufferedWriter(
new OutputStreamWriter(new FileOutputStream(
new File(tmpDir, MANIFEST)),
StandardCharsets.UTF_8))) {
w.write(manifest.toString());
}
// Swap in only now that everything validated; the
// previous pack stays usable if anything above
// failed, and is restored if the swap itself fails.
File oldDir = new File(parent,
packDir.getName() + "-old");
deleteRecursive(oldDir);
boolean hadOld = packDir.exists()
&& packDir.renameTo(oldDir);
if (!tmpDir.renameTo(packDir)) {
if (hadOld) oldDir.renameTo(packDir);
throw new IOException("字典包安裝失敗");
}
deleteRecursive(oldDir);
if (progress!= null)
progress.onProgress("完成", 100);
} catch (IOException | RuntimeException e) {
deleteRecursive(tmpDir);
throw e;
}
}

private static Map<String, String> readManifest(File packDir) {
Map<String, String> map = new HashMap<>();
File f = new File(packDir, MANIFEST);
if (!f.isFile()) return map;
try (BufferedReader r = new BufferedReader(
new InputStreamReader(new FileInputStream(f),
StandardCharsets.UTF_8))) {
String line;
while ((line = r.readLine())!= null) {
int eq = line.indexOf('=');
if (eq > 0)
map.put(line.substring(0, eq),
line.substring(eq + 1));
}
} catch (IOException ignored) {}
return map;
}

/** Pack present and every shard matches the manifest size
* (cheap check for the settings screen; each shard's
* SHA-256 is verified again before a lookup reads it). */
public static boolean isPackReady(File packDir) {
// A swap interrupted by process death can leave the
// previous pack as "<name>-old" with no pack in place;
// restore it instead of forcing a re-download.
if (!packDir.exists()) {
File parent = packDir.getParentFile();
if (parent!= null) {
File old = new File(parent,
packDir.getName() + "-old");
if (old.isDirectory()) old.renameTo(packDir);
}
}
Map<String, String> m = readManifest(packDir);
if (!"1".equals(m.get("version"))) return false;
for (String prefix: new String[]{"zh", "en"}) {
for (int i = 0; i < SHARDS; i++) {
String name = shardName(prefix, i);
String spec = m.get(name);
if (spec == null) return false;
int colon = spec.indexOf(':');
if (colon <= 0) return false;
long size;
try {
size = Long.parseLong(
spec.substring(0, colon));
} catch (NumberFormatException e) {
return false;
}
File f = new File(packDir, name);
if (!f.isFile() || f.length()!= size)
return false;
}
}
return true;
}

/** "中文 16 萬條・英漢 76 萬條・共約 XX MB" or "". */
public static String packInfo(File packDir) {
Map<String, String> m = readManifest(packDir);
if (m.isEmpty()) return "";
long bytes = 0;
File[] files = packDir.listFiles();
if (files!= null)
for (File f: files) bytes += f.length();
return "中文 " + m.getOrDefault("zhCount", "?")
+ " 條・英漢 " + m.getOrDefault("enCount", "?")
+ " 條・共約 "
+ Math.max(1, Math.round(bytes / 1048576.0))
+ " MB";
}

public static void deletePack(File packDir) {
deleteRecursive(packDir);
}

private static void deleteRecursive(File f) {
if (f == null ||!f.exists()) return;
File[] children = f.listFiles();
if (children!= null)
for (File c: children) deleteRecursive(c);
f.delete();
}

private static String scanShard(File packDir, String prefix,
String key, Map<String, String> manifest)
throws IOException {
String name = shardName(prefix, shardOf(key));
String spec = manifest.get(name);
File f = new File(packDir, name);
if (spec!= null) {
int colon = spec.indexOf(':');
long size;
try {
size = colon > 0
? Long.parseLong(spec.substring(0, colon))
: -1;
} catch (NumberFormatException e) {
throw new IOException(
"離線字典包損壞，請重新下載");
}
if (!f.isFile() || f.length()!= size
|| colon <= 0 || colon + 1 >= spec.length())
throw new IOException(
"離線字典包損壞，請重新下載");
// Verify the shard hash recorded at build time
// before trusting its contents.
if (!sha256Hex(f).equals(spec.substring(colon + 1)))
throw new IOException(
"離線字典包損壞，請重新下載");
}
if (!f.isFile()) return null;
String escapedKey = escapeField(key);
try (BufferedReader r = new BufferedReader(
new InputStreamReader(new FileInputStream(f),
StandardCharsets.UTF_8), 65536)) {
String line;
while ((line = r.readLine())!= null) {
int tab = line.indexOf('\t');
if (tab <= 0) continue;
if (line.substring(0, tab).equals(escapedKey))
return unescapeField(line.substring(tab + 1));
}
}
return null;
}

/** Offline lookup; null when the term is not in the pack. */
public static Result offlineLookup(File packDir, String term)
throws IOException {
Map<String, String> manifest = readManifest(packDir);
if (isEnglishTerm(term)) {
for (String cand: englishCandidates(term)) {
String body = scanShard(packDir, "en",
cand.toLowerCase(Locale.ROOT), manifest);
if (body!= null) {
Result r = new Result();
r.title = cand;
r.foundTerm = cand;
r.body = body;
r.source = "來源：ECDICT 英漢辭典（MIT，"
+ "離線字典包）";
return r;
}
}
return null;
}
for (int len = term.length(); len >= 1; len--) {
String cand = term.substring(0, len);
String body = scanShard(packDir, "zh", cand,
manifest);
if (body!= null) {
Result r = new Result();
r.title = cand;
r.foundTerm = cand;
r.body = body;
r.source = "來源：教育部《重編國語辭典修訂本》"
+ "（CC BY-ND 3.0 TW，離線字典包）";
return r;
}
}
return null;
}
}
