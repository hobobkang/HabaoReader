package com.kang.watermelonreader;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure-Java update-check logic (JVM-testable): parse the
 *  GitHub "latest release" JSON and decide whether it is
 *  newer than the installed version. Network + UI live in
 *  MainActivity. No forced update: the home screen shows
 *  "有新版 X，查看更新"; tapping first shows that
 *  release's notes (the GitHub Release body, which must
 *  contain the version changelog), then the user chooses
 *  下載更新 or 稍後. */
public final class UpdateCheck {
    private UpdateCheck() {}

    public static final String LATEST_RELEASE_API =
            "https://api.github.com/repos/hobobkang/"
            + "HabaoReader/releases/latest";
    public static final String RELEASES_PAGE =
            "https://github.com/hobobkang/HabaoReader/releases";
    /** At most one network check per day. */
    public static final long CHECK_INTERVAL_MS =
            24L * 60 * 60 * 1000;

    public static final class Release {
        public String version = "";   // tag without leading v
        public String downloadUrl = ""; // APK asset, else page
        public String notes = ""; // Release body = changelog
    }

    private static final Pattern TAG = Pattern.compile(
            "\"tag_name\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern HTML_URL = Pattern.compile(
            "\"html_url\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern DOWNLOAD_URL = Pattern.compile(
            "\"browser_download_url\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern BODY = Pattern.compile(
            "\"body\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");

    /** Parse latest-release JSON; null if no usable tag. */
    public static Release parseLatest(String json) {
        if (json == null) return null;
        Matcher tag = TAG.matcher(json);
        if (!tag.find()) return null;
        Release r = new Release();
        r.version = normalize(tag.group(1));
        if (r.version.isEmpty()) return null;
        // Prefer a direct .apk asset download.
        Matcher dl = DOWNLOAD_URL.matcher(json);
        while (dl.find()) {
            String url = unescape(dl.group(1));
            if (url.toLowerCase().endsWith(".apk")) {
                r.downloadUrl = url;
                break;
            }
        }
        if (r.downloadUrl.isEmpty()) {
            Matcher html = HTML_URL.matcher(json);
            r.downloadUrl = html.find()
                    ? unescape(html.group(1)) : RELEASES_PAGE;
        }
        Matcher body = BODY.matcher(json);
        if (body.find()) r.notes = unescapeJson(body.group(1)).trim();
        return r;
    }

    private static String unescape(String s) {
        return s.replace("\\/", "/");
    }

    /** JSON string unescape for the release body
     *  (newline, quote, backslash, slash, unicode). */
    static String unescapeJson(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                out.append(c);
                continue;
            }
            char e = s.charAt(++i);
            switch (e) {
                case 'n': out.append('\n'); break;
                case 'r': out.append('\r'); break;
                case 't': out.append('\t'); break;
                case 'b': out.append('\b'); break;
                case 'f': out.append('\f'); break;
                case 'u':
                    if (i + 4 < s.length()) {
                        try {
                            out.append((char) Integer.parseInt(
                                    s.substring(i + 1, i + 5), 16));
                            i += 4;
                        } catch (NumberFormatException ex) {
                            out.append('u');
                        }
                    } else out.append('u');
                    break;
                default: out.append(e); break; // \" \\ \/ ...
            }
        }
        return out.toString();
    }

    /** "v1.29" / " V1.29 " -> "1.29"; junk -> "". */
    public static String normalize(String version) {
        if (version == null) return "";
        String v = version.trim();
        if (v.startsWith("v") || v.startsWith("V"))
            v = v.substring(1).trim();
        // Keep the leading dotted-number part only.
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (Character.isDigit(c) || c == '.') out.append(c);
            else break;
        }
        String s = out.toString();
        while (s.startsWith(".")) s = s.substring(1);
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s;
    }

    /** Numeric dotted compare: 1.29 > 1.28 > 1.27,
     *  1.28.1 > 1.28, 1.10 > 1.9. Unparseable = not newer. */
    public static int compare(String a, String b) {
        String[] pa = normalize(a).split("\\.");
        String[] pb = normalize(b).split("\\.");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int x = i < pa.length ? parseInt(pa[i]) : 0;
            int y = i < pb.length ? parseInt(pb[i]) : 0;
            if (x != y) return x < y ? -1 : 1;
        }
        return 0;
    }

    private static int parseInt(String s) {
        try {
            return s.isEmpty() ? 0 : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public static boolean isNewer(String latest, String current) {
        return !normalize(latest).isEmpty()
                && !normalize(current).isEmpty()
                && compare(latest, current) > 0;
    }

    /** Daily gate: never checked, clock moved backwards, or
     *  a full day since the last attempt. */
    public static boolean shouldCheck(long lastAttemptAt, long now) {
        return lastAttemptAt <= 0 || now < lastAttemptAt
                || now - lastAttemptAt >= CHECK_INTERVAL_MS;
    }
}
