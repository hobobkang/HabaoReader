import com.kang.watermelonreader.EyeCare;
import java.util.Calendar;

/** Eye-care colours + night schedule tests (tablet/phone
 *  only; e-ink gating by make/model lives in MainActivity
 *  via ShelfGridBatch.isEinkMake, covered there).
 *  Run: javac -encoding UTF-8 -d /tmp/t \
 *  src/com/kang/watermelonreader/EyeCare.java \
 *  tests/EyeCareTest.java
 *  java -cp /tmp/t EyeCareTest */
public class EyeCareTest {
static void check(boolean c, String m) {
if (!c) throw new AssertionError(m);
System.out.println("ok - " + m);
}
static int ch(int argb, int shift) {
return (argb >>> shift) & 0xFF;
}
static Calendar at(int hour, int minute) {
Calendar c = Calendar.getInstance();
c.set(2027, Calendar.JANUARY, 1, hour, minute, 0);
c.set(Calendar.MILLISECOND, 0);
return c;
}

public static void main(String[] a) {
// --- clamps ---
check(EyeCare.clampStrength(-5) == 0
        && EyeCare.clampStrength(150) == 100
        && EyeCare.clampStrength(50) == 50,
        "strength clamped 0..100");
check(EyeCare.clampHour(-1) == 0
        && EyeCare.clampHour(24) == 23,
        "hour clamped 0..23");
check(EyeCare.clampNightMode(9) == EyeCare.NIGHT_AUTO
        && EyeCare.clampNightMode(-1) == EyeCare.NIGHT_OFF,
        "night mode clamped");

// --- night schedule ---
check(!EyeCare.isNight(EyeCare.NIGHT_OFF, 23, 22, 7),
        "night off never dark");
check(EyeCare.isNight(EyeCare.NIGHT_MANUAL, 12, 22, 7),
        "night manual always dark");
check(EyeCare.isNight(EyeCare.NIGHT_AUTO, 22, 22, 7)
        && EyeCare.isNight(EyeCare.NIGHT_AUTO, 23, 22, 7)
        && EyeCare.isNight(EyeCare.NIGHT_AUTO, 0, 22, 7)
        && EyeCare.isNight(EyeCare.NIGHT_AUTO, 6, 22, 7),
        "auto wrap range inside");
check(!EyeCare.isNight(EyeCare.NIGHT_AUTO, 7, 22, 7)
        && !EyeCare.isNight(EyeCare.NIGHT_AUTO, 12, 22, 7)
        && !EyeCare.isNight(EyeCare.NIGHT_AUTO, 21, 22, 7),
        "auto wrap range outside, end exclusive");
check(EyeCare.isNight(EyeCare.NIGHT_AUTO, 13, 12, 14)
        && !EyeCare.isNight(EyeCare.NIGHT_AUTO, 14, 12, 14),
        "auto same-day range");
check(!EyeCare.isNight(EyeCare.NIGHT_AUTO, 22, 22, 22)
        && !EyeCare.isNight(EyeCare.NIGHT_AUTO, 3, 22, 22),
        "equal start/end means no auto night");

// --- colours ---
check(EyeCare.bgArgb(false, 100, true) == 0xFFFFFFFF
        && EyeCare.textArgb(false, 100, true) == 0xFF000000,
        "disabled is plain white/black even at night");
check(EyeCare.bgArgb(true, 0, false) == 0xFFFAF7EF
        && EyeCare.textArgb(true, 0, false) == 0xFF000000,
        "strength 0 is rice white");
check(EyeCare.bgArgb(true, 100, false) == 0xFFE8CF9E
        && EyeCare.textArgb(true, 100, false) == 0xFF3D2F1D,
        "strength 100 is approved strong warm mockup");
int bg50 = EyeCare.bgArgb(true, 50, false);
check(ch(bg50, 16) > 0xE8 && ch(bg50, 16) < 0xFF
        && ch(bg50, 0) > 0x9E && ch(bg50, 0) < 0xFF,
        "strength 50 background between rice and strong");
check(ch(bg50, 16) > ch(bg50, 8)
        && ch(bg50, 8) > ch(bg50, 0),
        "warm background cuts blue most");
int tx50 = EyeCare.textArgb(true, 50, false);
check(ch(tx50, 16) > 0 && ch(tx50, 16) < 0x3D,
        "strength 50 text softened, not pure black");
check(EyeCare.bgArgb(true, 10, true) == 0xFF1E1B16
        && EyeCare.textArgb(true, 90, true) == 0xFFD8C9A8,
        "night colours fixed regardless of strength");
// Contrast sanity: warm text far darker than warm bg,
// night text far lighter than night bg (luminance gap).
check(lum(EyeCare.bgArgb(true, 100, false))
        - lum(EyeCare.textArgb(true, 100, false)) > 100,
        "strong warm contrast gap");
check(lum(EyeCare.textArgb(true, 50, true))
        - lum(EyeCare.bgArgb(true, 50, true)) > 100,
        "night contrast gap");

// --- highlight wash ---
check(EyeCare.washArgb(0xFFFFF3B0, false) == 0xFFFFF3B0,
        "day wash unchanged");
int nightWash = EyeCare.washArgb(0xFFFFF3B0, true);
check(lum(nightWash) < lum(0xFFFFF3B0)
        && lum(nightWash) > lum(0xFF1E1B16),
        "night wash darkened toward night bg");

// --- boundary timing ---
check(EyeCare.msUntilNextBoundary(at(21, 30), 22, 7)
        == 30L * 60L * 1000L,
        "next boundary is tonight start");
check(EyeCare.msUntilNextBoundary(at(23, 0), 22, 7)
        == 8L * 60L * 60L * 1000L,
        "next boundary wraps to morning end");
check(EyeCare.msUntilNextBoundary(at(7, 0), 22, 7)
        == 15L * 60L * 60L * 1000L,
        "exactly on boundary waits for the next one");
check(EyeCare.msUntilNextBoundary(at(12, 0), 22, 22)
        == 60L * 60L * 1000L,
        "equal hours re-check in an hour");
System.out.println("EyeCareTest all passed");
}
static int lum(int argb) {
return (ch(argb, 16) * 299 + ch(argb, 8) * 587
        + ch(argb, 0) * 114) / 1000;
}
}
