import com.kang.watermelonreader.*;

/** Update-check tests: version compare (incl. local 1.28
 *  newer than remote 1.27 = no prompt), latest-release
 *  parsing, daily gate.
 *  Run: javac -encoding UTF-8 -d /tmp/t \
 *  src/com/kang/watermelonreader/UpdateCheck.java \
 *  tests/UpdateCheckTest.java && java -cp /tmp/t UpdateCheckTest */
public class UpdateCheckTest {
static void check(boolean c, String m) {
if (!c) throw new AssertionError(m);
System.out.println("ok - " + m);
}
public static void main(String[] a) {
// Current situation: GitHub v1.27, local v1.28 -> no prompt.
check(!UpdateCheck.isNewer("v1.27", "1.28"),
"remote 1.27 older than local 1.28, no prompt");
check(!UpdateCheck.isNewer("v1.28", "1.28"), "same version no prompt");
check(UpdateCheck.isNewer("v1.29", "1.28"), "1.29 newer");
check(UpdateCheck.isNewer("1.28.1", "1.28"), "1.28.1 newer than 1.28");
check(UpdateCheck.isNewer("v1.10", "1.9"), "1.10 > 1.9 numeric");
check(UpdateCheck.isNewer("v2.0", "1.99"), "2.0 > 1.99");
check(!UpdateCheck.isNewer("", "1.28"), "empty latest no prompt");
check(!UpdateCheck.isNewer("junk", "1.28"), "junk latest no prompt");
check("1.29".equals(UpdateCheck.normalize(" v1.29 ")), "normalize v");

// Parse: APK asset preferred over release page.
String json = "{\"tag_name\":\"v1.29\","
+ "\"html_url\":\"https://github.com/hobobkang/HabaoReader"
+ "/releases/tag/v1.29\",\"assets\":[{"
+ "\"browser_download_url\":\"https://github.com/hobobkang"
+ "/HabaoReader/releases/download/v1.29/HabaoReader-v1.29.apk\"}]}";
UpdateCheck.Release r = UpdateCheck.parseLatest(json);
check(r != null && "1.29".equals(r.version), "parse tag");
check(r.downloadUrl.endsWith("HabaoReader-v1.29.apk"),
"parse apk download url");
// Release body = that version's changelog, shown before download.
String json3 = "{\"tag_name\":\"v1.29\",\"body\":"
+ "\"v1.29\\n・檢查更新：有新版先看內容\\n"
+ "・修正 \\\"引號\\\" 與路徑 a\\/b\","
+ "\"html_url\":\"https://github.com/x\",\"assets\":[]}";
UpdateCheck.Release r3 = UpdateCheck.parseLatest(json3);
check(r3.notes.contains("v1.29\n・檢查更新"),
"parse release notes changelog");
check(r3.notes.contains("修正 \"引號\" 與路徑 a/b"),
"notes unescape quote/slash");
// No asset: fall back to release page; escaped slashes undone.
String json2 = "{\"tag_name\":\"v1.27\",\"html_url\":"
+ "\"https:\\/\\/github.com\\/hobobkang\\/HabaoReader"
+ "\\/releases\\/tag\\/v1.27\",\"assets\":[]}";
UpdateCheck.Release r2 = UpdateCheck.parseLatest(json2);
check(r2 != null && r2.downloadUrl.endsWith("/releases/tag/v1.27"),
"fallback to release page");
check(UpdateCheck.parseLatest("{}") == null, "no tag null");
check(UpdateCheck.parseLatest(null) == null, "null json null");

// Daily gate.
long day = UpdateCheck.CHECK_INTERVAL_MS;
check(UpdateCheck.shouldCheck(0, 1000), "never checked -> check");
check(!UpdateCheck.shouldCheck(1000, 1000 + day - 1),
"within a day -> skip");
check(UpdateCheck.shouldCheck(1000, 1000 + day),
"after a day -> check");
System.out.println("UpdateCheckTest all ok");
}
}
