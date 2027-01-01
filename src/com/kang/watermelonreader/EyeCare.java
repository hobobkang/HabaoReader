package com.kang.watermelonreader;

import java.util.Calendar;

/**
 * Eye-care reading colours for emissive screens (tablet /
 * phone), Kang 2027-01-01. Pure logic, no Android
 * dependencies, JVM-testable.
 *
 * E-ink panels do not emit light and need none of this:
 * MainActivity never applies these colours on a known
 * e-ink make (brand/model only, never refresh rate), so
 * enabling it there cannot add ghosting or slow page
 * turns. On a tablet/phone the text page background warms
 * from white toward a paper beige as strength rises and
 * the text softens from pure black toward dark brown;
 * night mode is a fixed dark background with pale text.
 * Only the text reading page uses these colours — comic /
 * PDF-original image pages, the shelf and the settings
 * page are never tinted, so images cannot change colour.
 */
public class EyeCare {
    /** Night dark colours: 0 = never, 1 = use now,
     *  2 = follow the start/end hours automatically. */
    public static final int NIGHT_OFF = 0;
    public static final int NIGHT_MANUAL = 1;
    public static final int NIGHT_AUTO = 2;

    public static final int DEFAULT_STRENGTH = 50;
    public static final int DEFAULT_NIGHT_START = 22;
    public static final int DEFAULT_NIGHT_END = 7;

    // Kang 2027-01-01: rice-white paper base, yellowing
    // only as strength rises; strong end is the approved
    // warm mockup. Night near-black + pale gold.
    private static final int RICE_BG = 0xFFFAF7EF;
    private static final int MID_BG = 0xFFF3E8D0;
    private static final int WARM_BG = 0xFFE8CF9E;
    private static final int WARM_TEXT = 0xFF3D2F1D;
    private static final int NIGHT_BG = 0xFF1E1B16;
    private static final int NIGHT_TEXT = 0xFFD8C9A8;
    private static final int PLAIN_BG = 0xFFFFFFFF;
    private static final int PLAIN_TEXT = 0xFF000000;

    public static int clampStrength(int v) {
        return Math.max(0, Math.min(100, v));
    }

    public static int clampHour(int v) {
        return Math.max(0, Math.min(23, v));
    }

    public static int clampNightMode(int v) {
        return Math.max(NIGHT_OFF, Math.min(NIGHT_AUTO, v));
    }

    /**
     * Whether night colours apply at {@code hour} (0-23).
     * Auto range may wrap past midnight (22 -> 7). Equal
     * start/end means no auto night at all, never a whole
     * day of dark pages from an accidental setting.
     */
    public static boolean isNight(int mode, int hour,
            int startHour, int endHour) {
        mode = clampNightMode(mode);
        if (mode == NIGHT_MANUAL) return true;
        if (mode == NIGHT_OFF) return false;
        int h = clampHour(hour);
        int s = clampHour(startHour);
        int e = clampHour(endHour);
        if (s == e) return false;
        if (s < e) return h >= s && h < e;
        return h >= s || h < e;
    }

    /** Reading-page background for the current state. */
    public static int bgArgb(boolean enabled, int strength,
            boolean night) {
        if (!enabled) return PLAIN_BG;
        if (night) return NIGHT_BG;
        int v = clampStrength(strength);
        return v <= 50
                ? lerpArgb(RICE_BG, MID_BG, v / 50f)
                : lerpArgb(MID_BG, WARM_BG, (v - 50) / 50f);
    }

    /** Reading-page text colour for the current state. */
    public static int textArgb(boolean enabled, int strength,
            boolean night) {
        if (!enabled) return PLAIN_TEXT;
        if (night) return NIGHT_TEXT;
        return lerpArgb(PLAIN_TEXT, WARM_TEXT,
                clampStrength(strength) / 100f);
    }

    /**
     * Highlight wash colour adjusted for the page: pastel
     * washes are drawn under the text, so on the night
     * background a full pastel block would glare and the
     * pale text on it would wash out. Blend the wash
     * toward the night background; daytime/warm pages and
     * underlines keep their colour unchanged.
     */
    public static int washArgb(int argb, boolean night) {
        if (!night) return argb;
        return lerpArgb(argb, NIGHT_BG, 0.55f);
    }

    static int lerpArgb(int from, int to, float t) {
        t = Math.max(0f, Math.min(1f, t));
        int a = channel(from, 24) + Math.round(
                (channel(to, 24) - channel(from, 24)) * t);
        int r = channel(from, 16) + Math.round(
                (channel(to, 16) - channel(from, 16)) * t);
        int g = channel(from, 8) + Math.round(
                (channel(to, 8) - channel(from, 8)) * t);
        int b = channel(from, 0) + Math.round(
                (channel(to, 0) - channel(from, 0)) * t);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int channel(int argb, int shift) {
        return (argb >>> shift) & 0xFF;
    }

    /**
     * Milliseconds from {@code now} until the next auto
     * night boundary (start or end hour, on the hour), so
     * the reader can re-apply colours exactly when the
     * period flips instead of polling. Always positive.
     * Equal start/end has no boundary; returns one hour so
     * the caller simply re-checks later.
     */
    public static long msUntilNextBoundary(Calendar now,
            int startHour, int endHour) {
        int s = clampHour(startHour);
        int e = clampHour(endHour);
        if (s == e) return 60L * 60L * 1000L;
        long best = Long.MAX_VALUE;
        for (int hour : new int[]{s, e}) {
            Calendar c = (Calendar) now.clone();
            c.set(Calendar.HOUR_OF_DAY, hour);
            c.set(Calendar.MINUTE, 0);
            c.set(Calendar.SECOND, 0);
            c.set(Calendar.MILLISECOND, 0);
            if (c.getTimeInMillis() <= now.getTimeInMillis())
                c.add(Calendar.DAY_OF_YEAR, 1);
            best = Math.min(best,
                    c.getTimeInMillis() - now.getTimeInMillis());
        }
        return Math.max(1000L, best);
    }
}
