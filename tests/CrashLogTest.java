import com.kang.watermelonreader.CrashLog;
import java.lang.reflect.Method;
import java.util.Date;

/** Crash record formatting (v1.26). The Android-side handler /
 *  startup marker need a device; the record text is pure.
 *  Run: javac -encoding UTF-8 -cp <android.jar> -d /tmp/t \
 *    src/.../CrashLog.java tests/CrashLogTest.java
 *  java -cp /tmp/t:<android.jar> CrashLogTest */
public class CrashLogTest {
    static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("ok - " + m);
    }

    public static void main(String[] a) throws Exception {
        Method format = CrashLog.class.getDeclaredMethod("format",
                Date.class, String.class, String.class,
                Throwable.class);
        format.setAccessible(true);
        String text = (String) format.invoke(null, new Date(0),
                "1.26", "main",
                new IllegalStateException("boom-test"));
        check(text.contains("哈寶寶閱讀器異常結束記錄"), "header");
        check(text.contains("版本：v1.26"), "version");
        check(text.contains("執行緒：main"), "thread");
        check(text.contains("IllegalStateException")
                && text.contains("boom-test"), "stack trace");
        System.out.println("ALL PASS");
    }
}
