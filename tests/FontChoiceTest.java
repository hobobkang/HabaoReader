import com.kang.watermelonreader.FontChoice;
import java.util.HashSet;
import java.util.Set;

/** JVM tests for font-choice pure logic (built-in + imported fonts).
 *  javac -encoding UTF-8 -d /tmp/t \
 *    src/com/kang/watermelonreader/FontChoice.java tests/FontChoiceTest.java
 *  java -cp /tmp/t FontChoiceTest */
public class FontChoiceTest {
    static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("ok - " + m);
    }

    public static void main(String[] args) {
        check(FontChoice.builtinFamily("builtin:default").equals("default"),
                "builtin default");
        check(FontChoice.builtinFamily("builtin:serif").equals("serif"),
                "builtin serif");
        check(FontChoice.builtinFamily("builtin:unknown") == null,
                "builtin unknown rejected");
        check(FontChoice.builtinFamily("file:x.ttf") == null,
                "file id is not builtin");
        check(FontChoice.importedFileName("file:NotoSansTC.ttf")
                .equals("NotoSansTC.ttf"), "imported name");
        check(FontChoice.importedFileName("file:../evil.ttf") == null,
                "path escape rejected");
        check(FontChoice.importedFileName("file:sub/x.ttf") == null,
                "subdir rejected");
        check(FontChoice.importedFileName("builtin:serif") == null,
                "builtin id is not imported");

        check(FontChoice.isSupportedFontFileName("a.TTF"), "TTF upper");
        check(FontChoice.isSupportedFontFileName("a.otf"), "otf");
        check(FontChoice.isSupportedFontFileName("a.ttc"), "ttc");
        check(!FontChoice.isSupportedFontFileName("a.woff2"), "woff2 no");
        check(!FontChoice.isSupportedFontFileName("a.ttf.zip"), "zip no");
        check(!FontChoice.isSupportedFontFileName(null), "null no");

        check(FontChoice.hasFontMagic(new byte[]{0, 1, 0, 0}), "ttf magic");
        check(FontChoice.hasFontMagic("OTTO".getBytes()), "otf magic");
        check(FontChoice.hasFontMagic("ttcf".getBytes()), "ttc magic");
        check(FontChoice.hasFontMagic("true".getBytes()), "true magic");
        check(!FontChoice.hasFontMagic("PK\u0003\u0004".getBytes()),
                "zip magic rejected");
        check(!FontChoice.hasFontMagic(new byte[]{1, 2}), "short rejected");
        check(!FontChoice.hasFontMagic(null), "null magic rejected");

        check(FontChoice.sanitizeFileName("Noto Sans TC.ttf")
                .equals("Noto Sans TC.ttf"), "sanitize keeps spaces");
        check(FontChoice.sanitizeFileName("/sdcard/Download/x.otf")
                .equals("x.otf"), "sanitize strips path");
        check(FontChoice.sanitizeFileName("a:b*c?.ttf")
                .equals("a_b_c_.ttf"), "sanitize bad chars");
        check(FontChoice.sanitizeFileName("font.woff") == null,
                "sanitize unsupported ext");
        check(FontChoice.sanitizeFileName(".ttf").equals("font.ttf"),
                "sanitize empty base");

        Set<String> existing = new HashSet<>();
        existing.add("x.ttf");
        existing.add("x (1).ttf");
        check(FontChoice.dedupeFileName("x.ttf", existing)
                .equals("x (2).ttf"), "dedupe numbering");
        check(FontChoice.dedupeFileName("y.ttf", existing)
                .equals("y.ttf"), "dedupe free name");

        System.out.println("FontChoiceTest all passed");
    }
}
