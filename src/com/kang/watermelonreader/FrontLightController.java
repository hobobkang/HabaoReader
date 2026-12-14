package com.kang.watermelonreader;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Front-light control, multi-pathway (v-next, after Kang reported both the
 * brightness and warmth sliders do nothing on a Pubook 2 Pro).
 *
 * Root cause of the old behaviour: non-Boox devices returned immediately and
 * only got window brightness + a colour overlay. On e-ink hardware window
 * brightness is usually ignored (there is no LCD backlight), so the sliders
 * appeared dead. Now EVERY device tries every pathway and records the
 * outcome of each, so the settings panel can show which pathway accepted
 * the values and the expandable diagnostics can be screenshotted:
 *
 *   1. Vendor reflection (Onyx DeviceController / SDK Device; probed on all
 *      devices, only present on Boox firmware).
 *   2. sysfs: enumerate /sys/class/backlight/* (and matching /sys/class/leds
 *      nodes), read brightness/max_brightness, write scaled values when the
 *      node is writable. Node names classify as warm / cold / colour-temp
 *      mixer / generic. Read back to verify where readable.
 *   3. Settings.System SCREEN_BRIGHTNESS + manual mode (needs the
 *      WRITE_SETTINGS grant; the settings panel offers the grant button on
 *      every device now). Read back to verify.
 *   4. Settings key scan: System/Global/Secure keys whose names mention
 *      brightness/warm/cold/frontlight/backlight/ctm/color_temp etc. are
 *      listed in diagnostics; numeric candidates are written (scaled by
 *      their current magnitude) and read back. Known Boox keys
 *      screen_cool_brightness/screen_warm_brightness are written even when
 *      absent, but an absent key accepting a write is NOT counted as
 *      success (nothing may be listening).
 *   5. Vendor intent/service candidates are probed (resolve / binder
 *      presence) and reported in diagnostics only — unknown vendor intents
 *      are never blindly broadcast.
 *   6. Window brightness + colour overlay remain as the always-on fallback
 *      (applied by MainActivity).
 *
 * NONE of this has been verified on real Pubook hardware yet; Pubook has no
 * public front-light SDK that we could find. The diagnostics exist so Kang
 * can screenshot exactly which pathways exist on his Pubook 2 Pro.
 */
public class FrontLightController {
    private final Context ctx;
    private String lastStatus = "未調整前光，維持系統設定";
    private final List<String> lastResults = new ArrayList<>();
    private boolean brightnessHardware = false;
    private boolean warmthHardware = false;
    private float windowBrightness = -1f;
    private List<String[]> cachedKeys;      // {table, name, value}
    private List<File> cachedSysfsNodes;

    public FrontLightController(Context ctx) { this.ctx = ctx.getApplicationContext(); }

    public boolean isBrightnessHardware() { return brightnessHardware; }
    public boolean isWarmthHardware() { return warmthHardware; }
    public String getStatus() { return lastStatus; }
    public void setWindowBrightnessInfo(float v) { windowBrightness = v; }
    public boolean canWriteSettings() {
        try { return Settings.System.canWrite(ctx); } catch (Throwable t) { return false; }
    }

    public boolean isBoox() {
        String m = (Build.MANUFACTURER + " " + Build.BRAND + " " + Build.MODEL)
                .toLowerCase(Locale.US);
        return m.contains("onyx") || m.contains("boox");
    }

    // ---------- pure helpers (JVM-tested) ----------
    /**
     * Cold/warm split of a 0-100 brightness by warmth -50..+50,
     * max-normalised: the dominant channel always reaches the full
     * brightness level and the other keeps the ratio. The old
     * sum-normalised split gave 50/50 at neutral, so at brightness 100
     * each channel sat at half scale and the panel never reached the
     * built-in maximum (Kang, Pubook 2 Pro, v1.20). Now neutral 100
     * drives BOTH channels to full scale (cold+warm = hardware limit),
     * warmth extremes drive one channel to full, ratio preserved.
     */
    public static int[] splitColdWarm(int brightness, int warmth) {
        double warmRatio = (warmth + 50) / 100.0;
        double coldRatio = 1 - warmRatio;
        double dominant = Math.max(coldRatio, warmRatio);
        int cold = (int) Math.round(brightness * coldRatio / dominant);
        int warm = (int) Math.round(brightness * warmRatio / dominant);
        return new int[]{cold, warm};
    }

    public static int clampLevel(int v) {
        return Math.max(0, Math.min(100, v));
    }

    /** Legacy brightness+warmth -> dual cold/warm levels (migration). */
    public static int[] legacyToColdWarm(int brightness, int warmth) {
        return splitColdWarm(clampLevel(brightness),
                Math.max(-50, Math.min(50, warmth)));
    }

    /**
     * Inverse of splitColdWarm for compatibility pathways that only
     * understand brightness+warmth (Onyx DeviceController, generic
     * sysfs node, system brightness, window brightness, overlay):
     * brightness = dominant channel, warmth from the channel ratio.
     * Both channels off -> {0, 0}.
     */
    public static int[] deriveBrightnessWarmth(int cold, int warm) {
        cold = clampLevel(cold); warm = clampLevel(warm);
        int brightness = Math.max(cold, warm);
        if (cold + warm == 0) return new int[]{0, 0};
        int warmth = (int) Math.round(50.0 * (warm - cold) / (warm + cold));
        return new int[]{brightness, Math.max(-50, Math.min(50, warmth))};
    }

    /** Levels actually written: a switched-off channel writes 0 but
     *  its slider value is kept by the caller. */
    public static int[] effectiveLevels(int cold, int warm,
                                        boolean coldOn, boolean warmOn) {
        return new int[]{coldOn ? clampLevel(cold) : 0,
                warmOn ? clampLevel(warm) : 0};
    }

    /**
     * Linked ("同步調整") slider move, Pubook built-in style: moving
     * one channel moves the other by the same delta, preserving the
     * cold/warm difference. At the 0/100 boundary the delta is
     * limited by the other channel's headroom so the difference is
     * never silently changed. which: 0 = cold moved, 1 = warm moved.
     * @return {cold, warm} after the move (moved channel may end up
     *         short of newValue when the other channel saturates)
     */
    public static int[] linkedAdjust(int cold, int warm, int which,
                                     int newValue) {
        cold = clampLevel(cold); warm = clampLevel(warm);
        newValue = clampLevel(newValue);
        int delta = newValue - (which == 0 ? cold : warm);
        int other = which == 0 ? warm : cold;
        delta = Math.max(-other, Math.min(100 - other, delta));
        return new int[]{clampLevel(cold + delta),
                clampLevel(warm + delta)};
    }

    /** Scale a 0-100 level to a node/key maximum. */
    public static int scale100(int level100, int max) {
        if (max <= 0) max = 255;
        int v = (int) Math.round(level100 / 100.0 * max);
        return Math.max(0, Math.min(max, v));
    }

    /** Raw sysfs value -> 0-100 level against calibrated/node full scale. */
    public static int rawToLevel(int raw, int full) {
        if (full <= 0) full = 255;
        return clampLevel((int) Math.round(raw * 100.0 / full));
    }

    /**
     * Read current cold/warm levels from sysfs actual values (duplicate
     * a/b nodes averaged), converted with calibrated full scale when
     * present else max_brightness. Read-only: never writes hardware.
     * @return {cold, warm}, -1 per channel when unreadable
     */
    public int[] readCurrentLevels() {
        int[] sum = {0, 0}; int[] cnt = {0, 0};
        for (File node : sysfsNodes()) {
            String kind = classifyNode(node.getName());
            int idx = "cold".equals(kind) ? 0 : "warm".equals(kind) ? 1 : -1;
            if (idx < 0) continue;
            Double raw = parseNumber(readTrim(new File(node, "brightness")));
            if (raw == null) continue;
            int full = 255;
            Double m = parseNumber(readTrim(new File(node, "max_brightness")));
            if (m != null && m > 0) full = m.intValue();
            float cal = fullScaleFor("sysfs:" + node.getPath());
            if (cal > 0) full = Math.round(cal);
            sum[idx] += rawToLevel(raw.intValue(), full);
            cnt[idx]++;
        }
        return new int[]{cnt[0] > 0 ? Math.round(sum[0] / (float) cnt[0]) : -1,
                cnt[1] > 0 ? Math.round(sum[1] / (float) cnt[1]) : -1};
    }

    /** Classify a sysfs node name: "warm", "cold", "ct" (mixer) or "generic". */
    public static String classifyNode(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.contains("warm") || n.contains("yellow") || n.contains("amber")
                || n.contains("_red") || n.contains("red_")) return "warm";
        if (n.contains("cold") || n.contains("cool") || n.contains("white")
                || n.contains("blue")) return "cold";
        if (n.contains("_ct") || n.contains("ct_") || n.contains("color")
                || n.contains("temp") || n.contains("mixer")) return "ct";
        return "generic";
    }

    /** Does a Settings key name look front-light related (for diagnostics)? */
    public static boolean isLightKey(String name) {
        String n = name.toLowerCase(Locale.US);
        String[] kw = {"brightness", "warm", "cold", "cool", "frontlight",
                "front_light", "backlight", "ctm", "color_temp", "colour_temp",
                "light_level", "led_"};
        for (String k : kw) if (n.contains(k)) return true;
        return false;
    }

    /** Safe to attempt writing this scanned key? Excludes modes/timeouts/etc. */
    public static boolean isWritableCandidate(String name, String value) {
        String n = name.toLowerCase(Locale.US);
        String[] excl = {"timeout", "mode", "auto", "dim", "notification",
                "button", "keyboard", "flash", "torch", "camera", "charging",
                "screen_brightness_mode", "adaptive"};
        for (String e : excl) if (n.contains(e)) return false;
        if (!isLightKey(n)) return false;
        return parseNumber(value) != null;
    }

    public static Double parseNumber(String v) {
        if (v == null) return null;
        try { return Double.parseDouble(v.trim()); } catch (Exception e) { return null; }
    }

    /**
     * Optimistic full-scale guess for a Settings key. The old
     * magnitude-based guess underestimated badly (current 80 on a
     * 0-255 key guessed max 100, so slider 100 wrote only 100/255).
     * Now assume the common 0-255 unless the current value proves a
     * larger scale; the write path reads back, learns a clamped
     * maximum, and retries with guessMaxConservative if the write was
     * rejected outright. Calibration overrides both.
     */
    public static int guessMax(double current) {
        double a = Math.abs(current);
        if (a > 1023) return 4095;
        if (a > 255) return 1023;
        return 255;
    }

    /** Conservative fallback full-scale (old magnitude guess). */
    public static int guessMaxConservative(double current) {
        double a = Math.abs(current);
        if (a > 100) return 255;
        if (a > 32) return 100;
        if (a > 10) return 32;
        if (a > 0) return 10;
        return 255;
    }

    /** Which level (0-100) a candidate key should receive. */
    public static int levelForKey(String name, int brightness, int warmth) {
        int[] cw = splitColdWarm(brightness, warmth);
        return levelForKeyDual(name, cw[0], cw[1]);
    }

    /** Dual-channel version: cold/warm keys get their own channel,
     *  colour-temp mixers get the derived warmth, generic keys the
     *  dominant channel. */
    public static int levelForKeyDual(String name, int cold, int warm) {
        String n = name.toLowerCase(Locale.US);
        if (n.contains("warm") || n.contains("yellow")) return clampLevel(warm);
        if (n.contains("cold") || n.contains("cool")) return clampLevel(cold);
        if (n.contains("ctm") || n.contains("color_temp") || n.contains("colour_temp")
                || n.contains("temp"))
            return deriveBrightnessWarmth(cold, warm)[1] + 50;
        return Math.max(clampLevel(cold), clampLevel(warm));
    }

    // ---------- calibration: record built-in maximum as full scale ----------
    /**
     * Kang (Pubook 2 Pro, v1.20): front light responds now, but App
     * brightness 100 is dimmer than the built-in maximum. Pathway
     * full-scales were guessed (Settings-key magnitude, split halves),
     * so calibration lets the user set the built-in control to maximum
     * (warmth centred recommended) and record every pathway's current
     * raw value as its full scale, persisted in SharedPreferences.
     * Sliders then scale against the calibrated full scale, so
     * brightness 100 reproduces the recorded built-in maximum.
     * Channels reading 0 at capture time are skipped (not recorded).
     * Vendor reflection has no readable current value and cannot be
     * calibrated; it already writes full scale.
     */
    private SharedPreferences calibPrefs() {
        return ctx.getSharedPreferences("frontlight_calibration", Context.MODE_PRIVATE);
    }

    public boolean hasCalibration() {
        return calibPrefs().getLong("calibrated_at", 0) > 0;
    }

    /** Calibrated (or clamp-learned) full scale for a pathway id, or -1. */
    private float fullScaleFor(String id) {
        SharedPreferences p = calibPrefs();
        float v = p.getFloat("cal:" + id, -1f);
        if (v > 0) return v;
        return p.getFloat("learned:" + id, -1f);
    }

    private void learnMax(String id, float v) {
        if (v > 0) calibPrefs().edit().putFloat("learned:" + id, v).apply();
    }

    /**
     * Record current raw values of every readable pathway as full
     * scale. Caller must NOT re-apply slider values afterwards, or the
     * built-in maximum just recorded would be overwritten.
     * @return human-readable summary for toast/label
     */
    public String captureCalibration() {
        cachedKeys = null; // fresh scan: values must be the built-in ones
        SharedPreferences.Editor e = calibPrefs().edit();
        // Drop previous calibration entries, keep learned maxima.
        for (String k : calibPrefs().getAll().keySet())
            if (k.startsWith("cal:")) e.remove(k);
        List<String> recorded = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        // System brightness
        try {
            int v = Settings.System.getInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, -1);
            if (v > 0) {
                e.putFloat("cal:system_brightness", v);
                recorded.add("系統亮度=" + v);
            } else skipped.add("系統亮度=" + v);
        } catch (Throwable t) { skipped.add("系統亮度讀不到"); }
        // Scanned Settings candidates (incl. known Boox cool/warm keys)
        for (String[] sRow : scanKeys()) {
            String table = sRow[0], name = sRow[1], value = sRow[2];
            if (name.equals("screen_brightness")) continue;
            boolean known = name.equals("screen_cool_brightness")
                    || name.equals("screen_warm_brightness");
            if (!known && !isWritableCandidate(name, value)) continue;
            Double d = parseNumber(value);
            if (d != null && d > 0) {
                e.putFloat("cal:settings:" + table + "/" + name, d.floatValue());
                recorded.add(table + "/" + name + "=" + trimNum(d));
            } else skipped.add(table + "/" + name + "=" + value);
        }
        // sysfs nodes
        for (File node : sysfsNodes()) {
            File bf = new File(node, "brightness");
            if (!bf.exists()) continue;
            Double d = parseNumber(readTrim(bf));
            if (d != null && d > 0) {
                e.putFloat("cal:sysfs:" + node.getPath(), d.floatValue());
                recorded.add(node.getName() + "=" + trimNum(d));
            } else skipped.add(node.getName() + "=" + readTrim(bf));
        }
        e.putLong("calibrated_at", System.currentTimeMillis());
        e.apply();
        StringBuilder sb = new StringBuilder();
        sb.append("已記錄 ").append(recorded.size()).append(" 條途徑上限");
        if (!recorded.isEmpty()) sb.append("：").append(String.join("、", recorded));
        if (!skipped.isEmpty())
            sb.append("；略過（現值為 0 或讀不到）：").append(String.join("、", skipped));
        return sb.toString();
    }

    public void clearCalibration() {
        SharedPreferences.Editor e = calibPrefs().edit();
        for (String k : calibPrefs().getAll().keySet())
            if (k.startsWith("cal:") || k.equals("calibrated_at")) e.remove(k);
        e.apply();
    }

    private static String trimNum(double d) {
        return d == Math.floor(d) ? String.valueOf((long) d) : String.valueOf(d);
    }

    /** Calibration state for the settings label and diagnostics. */
    public String calibrationSummary() {
        SharedPreferences p = calibPrefs();
        long at = p.getLong("calibrated_at", 0);
        Map<String, Float> cal = new TreeMap<>();
        Map<String, Float> learned = new TreeMap<>();
        for (Map.Entry<String, ?> en : p.getAll().entrySet()) {
            if (!(en.getValue() instanceof Float)) continue;
            if (en.getKey().startsWith("cal:"))
                cal.put(en.getKey().substring(4), (Float) en.getValue());
            else if (en.getKey().startsWith("learned:"))
                learned.put(en.getKey().substring(8), (Float) en.getValue());
        }
        if (at == 0 && learned.isEmpty())
            return "尚未校準（滑桿最亮可能不如內建最亮）";
        StringBuilder sb = new StringBuilder();
        if (at > 0) {
            sb.append("已校準 ").append(new java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm", Locale.TAIWAN).format(new java.util.Date(at)));
            // Plain summary for settings; raw per-node values stay
            // in diagnostics() via calibrationDetail().
            if (!cal.isEmpty())
                sb.append("（滑桿 100 = 內建最亮）");
        } else sb.append("尚未校準");
        return sb.toString();
    }

    /** Raw calibration values for the expandable diagnostics only;
     *  settings shows the plain calibrationSummary() instead. */
    public String calibrationDetail() {
        SharedPreferences p = calibPrefs();
        StringBuilder sb = new StringBuilder(calibrationSummary());
        for (Map.Entry<String, ?> en : new TreeMap<>(p.getAll()).entrySet()) {
            if (!(en.getValue() instanceof Float)) continue;
            if (en.getKey().startsWith("cal:"))
                sb.append("\n  ").append(en.getKey().substring(4))
                        .append(" 上限=").append(trimNum((Float) en.getValue()));
            else if (en.getKey().startsWith("learned:"))
                sb.append("\n  ").append(en.getKey().substring(8))
                        .append(" 夾制學習上限=")
                        .append(trimNum((Float) en.getValue()));
        }
        return sb.toString();
    }

    // ---------- apply: try every pathway, record each outcome ----------
    /**
     * @return true if any hardware-ish pathway accepted the brightness
     *         (overlay/window fallback is MainActivity's job regardless)
     */
    public boolean apply(int brightness, int warmth) {
        int[] cw = splitColdWarm(brightness, warmth);
        return applyDual(cw[0], cw[1], true, true);
    }

    /**
     * Dual-channel apply (Pubook built-in style, Kang-confirmed
     * preview): cold and warm are independent 0-100 levels, each
     * with its own on/off (off writes 0, slider value kept by the
     * caller). Per-node calibration full scales apply per channel
     * (e.g. Kang's Pubook 2 Pro cold=226 / warm=220), so level 100
     * reproduces the recorded built-in maximum per channel.
     * Compatibility pathways (Onyx DeviceController brightness/
     * warmth, generic sysfs node, system brightness) receive the
     * derived brightness/warmth; Boox SDK cold/warm setters and
     * cold/warm sysfs nodes receive the channels directly.
     */
    public boolean applyDual(int coldLevel, int warmLevel,
                             boolean coldOn, boolean warmOn) {
        lastResults.clear();
        brightnessHardware = false;
        warmthHardware = false;
        int[] cw = effectiveLevels(coldLevel, warmLevel, coldOn, warmOn);
        int[] bw = deriveBrightnessWarmth(cw[0], cw[1]);
        int brightness = bw[0], warmth = bw[1];
        List<String> ok = new ArrayList<>();

        if (tryVendorReflection(brightness, warmth, cw[0], cw[1])) {
            brightnessHardware = warmthHardware = true;
            ok.add("廠商反射");
        }
        if (trySysfs(brightness, warmth, cw[0], cw[1])) ok.add("sysfs");
        if (trySystemBrightness(brightness)) {
            brightnessHardware = true;
            ok.add("系統亮度");
        }
        if (trySettingsCandidates(cw[0], cw[1])) ok.add("Settings鍵");
        // Window brightness + overlay are applied by MainActivity and always
        // "succeed" as API calls; whether the panel obeys is device-specific.
        lastResults.add("視窗亮度+色溫覆蓋：已套用（電子墨水多半忽略視窗亮度）");

        if (ok.isEmpty()) {
            lastStatus = "尚無硬體途徑成功，僅視窗亮度＋覆蓋層（未實機驗證，"
                    + "請展開前光診斷截圖回報）";
        } else {
            lastStatus = "已寫入：" + String.join("、", ok)
                    + (hasCalibration() ? "（依校準上限縮放）" : "（未校準，滿刻度為推估）")
                    + "（寫入成功≠面板已生效，未實機驗證）";
        }
        return brightnessHardware;
    }

    private void result(String s) { lastResults.add(s); }

    // 1) Vendor reflection (Onyx; harmless ClassNotFound elsewhere).
    private boolean tryVendorReflection(int brightness, int warmth, int cold, int warm) {
        boolean any = false;
        try {
            Class<?> cls = Class.forName("android.onyx.hardware.DeviceController");
            Object inst = singleton(cls);
            Method set = null;
            for (Method m : cls.getMethods())
                if (m.getName().equals("setLightValue")
                        && m.getParameterTypes().length == 2) set = m;
            if (set != null) {
                set.invoke(inst, 7, scale100(brightness, 32));
                set.invoke(inst, 6, scale100(warmth + 50, 32));
                result("廠商反射 DeviceController：寫入成功");
                any = true;
            } else result("廠商反射 DeviceController：類別存在但無 setLightValue");
        } catch (Throwable t) {
            result("廠商反射 DeviceController：不存在（" + t.getClass().getSimpleName() + "）");
        }
        for (String cn : new String[]{"com.onyx.android.sdk.device.Device",
                "com.onyx.android.sdk.device.FrontLightController"}) {
            try {
                Class<?> cls = Class.forName(cn);
                Object inst = singleton(cls);
                boolean c = invokeLightSetter(cls, inst, new String[]{
                        "setColdLightDeviceValue", "setColdLightValue",
                        "setFrontLightColdValue"}, cold);
                boolean w = invokeLightSetter(cls, inst, new String[]{
                        "setWarmLightDeviceValue", "setWarmLightValue",
                        "setFrontLightWarmValue"}, warm);
                result("廠商反射 " + cn + "：冷=" + c + " 暖=" + w);
                any |= (c || w);
            } catch (Throwable t) {
                result("廠商反射 " + cn + "：不存在");
            }
        }
        return any;
    }

    private Object singleton(Class<?> cls) {
        for (String name : new String[]{"currentDevice", "getInstance", "get"}) {
            try {
                Object inst = cls.getMethod(name).invoke(null);
                if (inst != null) return inst;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private boolean invokeLightSetter(Class<?> cls, Object inst, String[] names, int level100) {
        int v = scale100(level100, 255);
        for (Method m : cls.getMethods()) {
            for (String n : names) {
                if (!m.getName().equals(n)) continue;
                try {
                    Class<?>[] p = m.getParameterTypes();
                    if (p.length == 2 && p[0] == Context.class) { m.invoke(inst, ctx, v); return true; }
                    if (p.length == 1 && p[0] == int.class) { m.invoke(inst, v); return true; }
                } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    // 2) sysfs backlight / LED nodes.
    private List<File> sysfsNodes() {
        if (cachedSysfsNodes != null) return cachedSysfsNodes;
        List<File> nodes = new ArrayList<>();
        File bl = new File("/sys/class/backlight");
        File[] kids = bl.listFiles();
        if (kids != null) Collections.addAll(nodes, kids);
        File leds = new File("/sys/class/leds");
        File[] lk = leds.listFiles();
        if (lk != null) for (File f : lk) {
            String n = f.getName().toLowerCase(Locale.US);
            if (n.contains("backlight") || n.contains("frontlight")
                    || n.contains("warm") || n.contains("cold")
                    || n.contains("white")) nodes.add(f);
        }
        cachedSysfsNodes = nodes;
        return nodes;
    }

    private boolean trySysfs(int brightness, int warmth, int cold, int warm) {
        List<File> nodes = sysfsNodes();
        if (nodes.isEmpty()) {
            result("sysfs：/sys/class/backlight 無節點或不可列舉");
            return false;
        }
        boolean any = false;
        for (File node : nodes) {
            File bf = new File(node, "brightness");
            String kind = classifyNode(node.getName());
            int level = "warm".equals(kind) ? warm
                    : "cold".equals(kind) ? cold
                    : "ct".equals(kind) ? warmth + 50 : brightness;
            if (!bf.exists()) {
                result("sysfs " + node.getName() + "：無 brightness 檔");
                continue;
            }
            if (!bf.canWrite()) {
                result("sysfs " + node.getName() + "（" + kind + "）：不可寫"
                        + "（現值=" + readTrim(bf) + " max=" + readTrim(new File(node, "max_brightness")) + "）");
                continue;
            }
            int max = 255;
            Double m = parseNumber(readTrim(new File(node, "max_brightness")));
            if (m != null && m > 0) max = m.intValue();
            float calMax = fullScaleFor("sysfs:" + node.getPath());
            if (calMax > 0) max = Math.round(calMax);
            int v = scale100(level, max);
            try {
                FileWriter w = new FileWriter(bf);
                w.write(String.valueOf(v));
                w.close();
                String back = readTrim(bf);
                boolean verified = String.valueOf(v).equals(back);
                result("sysfs " + node.getName() + "（" + kind + "）：寫入 " + v + "/" + max
                        + (verified ? "，讀回一致" : "，讀回=" + back + "（未確認）"));
                any = true;
                brightnessHardware = true;
                if ("warm".equals(kind) || "cold".equals(kind) || "ct".equals(kind))
                    warmthHardware = true;
            } catch (Throwable t) {
                result("sysfs " + node.getName() + "：寫入失敗 " + t.getClass().getSimpleName()
                        + " " + t.getMessage());
            }
        }
        return any;
    }

    private String readTrim(File f) {
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String s = r.readLine();
            return s == null ? "" : s.trim();
        } catch (Throwable t) {
            return "讀不到";
        }
    }

    // 3) Settings.System SCREEN_BRIGHTNESS (needs WRITE_SETTINGS grant).
    private boolean trySystemBrightness(int brightness) {
        if (!canWriteSettings()) {
            result("系統亮度：未授權 WRITE_SETTINGS（請點授權按鈕）");
            return false;
        }
        try {
            int mode = Settings.System.getInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE, -1);
            boolean modeOk = Settings.System.putInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            float calFull = fullScaleFor("system_brightness");
            int full = calFull > 0 ? Math.round(calFull) : 255;
            int v = Math.max(0, scale100(brightness, full));
            boolean ok = Settings.System.putInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, v);
            int back = Settings.System.getInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, -1);
            result("系統亮度：模式 " + mode + "→手動(" + modeOk + ")，寫入 " + v + "/" + full
                    + "，讀回 " + back + (ok && back == v ? "，一致" : "，未確認"));
            return ok && back == v;
        } catch (Throwable t) {
            result("系統亮度：失敗 " + t.getClass().getSimpleName() + " " + t.getMessage());
            return false;
        }
    }

    // 4) Settings key scan + candidate writes.
    private List<String[]> scanKeys() {
        if (cachedKeys != null) return cachedKeys;
        List<String[]> out = new ArrayList<>();
        String[][] tables = {
                {"system", Settings.System.CONTENT_URI.toString()},
                {"global", Settings.Global.CONTENT_URI.toString()},
                {"secure", Settings.Secure.CONTENT_URI.toString()}};
        for (String[] t : tables) {
            try (Cursor c = ctx.getContentResolver().query(Uri.parse(t[1]),
                    new String[]{"name", "value"}, null, null, null)) {
                if (c == null) continue;
                while (c.moveToNext()) {
                    String name = c.getString(0);
                    String value = c.getString(1);
                    if (name != null && isLightKey(name))
                        out.add(new String[]{t[0], name, value == null ? "" : value});
                }
            } catch (Throwable ignored) {}
        }
        cachedKeys = out;
        return out;
    }

    private boolean trySettingsCandidates(int cold, int warm) {
        if (!canWriteSettings()) {
            result("Settings鍵：未授權 WRITE_SETTINGS，略過寫入（診斷仍可看掃描結果）");
            return false;
        }
        boolean any = false;
        int[] cw = new int[]{cold, warm};
        // Known Boox keys: write even if absent, but absent != success.
        String[][] known = {{"screen_cool_brightness", String.valueOf(cw[0])},
                {"screen_warm_brightness", String.valueOf(cw[1])}};
        List<String[]> scanned = scanKeys();
        for (String[] k : known) {
            boolean present = false;
            for (String[] s : scanned)
                if (s[0].equals("system") && s[1].equals(k[0])) present = true;
            float calFull = fullScaleFor("settings:system/" + k[0]);
            int v = scale100(Integer.parseInt(k[1]),
                    calFull > 0 ? Math.round(calFull) : 255);
            try {
                boolean ok = Settings.System.putInt(ctx.getContentResolver(), k[0], v);
                int back = Settings.System.getInt(ctx.getContentResolver(), k[0], -1);
                result("Settings鍵 system/" + k[0] + "：寫入 " + v + " 讀回 " + back
                        + (present ? "（原本存在）" : "（原本不存在，可能無人監聽）"));
                if (ok && back == v && present) {
                    any = true;
                    brightnessHardware = warmthHardware = true;
                }
            } catch (Throwable t) {
                result("Settings鍵 system/" + k[0] + "：失敗 " + t.getClass().getSimpleName());
            }
        }
        int tried = 0;
        for (String[] s : scanned) {
            if (tried >= 12) break;
            String table = s[0], name = s[1], value = s[2];
            if (name.equals("screen_brightness") || name.equals("screen_cool_brightness")
                    || name.equals("screen_warm_brightness")) continue;
            if (!isWritableCandidate(name, value)) continue;
            tried++;
            int level = levelForKeyDual(name, cold, warm);
            String id = "settings:" + table + "/" + name;
            try {
                boolean ok;
                String wrote;
                boolean verified;
                if (name.toLowerCase(Locale.US).contains("float")) {
                    float calFull = fullScaleFor(id);
                    float fv = level / 100f * (calFull > 0 ? calFull : 1f);
                    ok = putFloat(table, name, fv);
                    wrote = String.valueOf(fv);
                    String back = getString(table, name);
                    verified = wrote.equals(back);
                    result("Settings鍵 " + table + "/" + name + "：寫入 " + wrote
                            + " 讀回 " + back + (verified ? "，一致" : "，未確認"));
                } else {
                    float calFull = fullScaleFor(id);
                    int full = calFull > 0 ? Math.round(calFull)
                            : guessMax(parseNumber(value));
                    int v = scale100(level, full);
                    ok = putInt(table, name, v);
                    wrote = String.valueOf(v);
                    String back = getString(table, name);
                    Double backNum = parseNumber(back);
                    verified = wrote.equals(back);
                    if (!verified && calFull <= 0 && backNum != null
                            && backNum > 0 && backNum < v) {
                        // Firmware clamped to its real maximum: that IS
                        // the full scale; learn it for next time.
                        learnMax(id, backNum.floatValue());
                        verified = true;
                        result("Settings鍵 " + table + "/" + name + "：寫入 " + v
                                + "/" + full + " 被夾制為 " + back
                                + "，已學習為上限");
                    } else if (!verified && calFull <= 0
                            && back != null && back.equals(value)) {
                        // Write rejected outright: retry conservative.
                        int full2 = guessMaxConservative(parseNumber(value));
                        int v2 = scale100(level, full2);
                        ok = putInt(table, name, v2);
                        wrote = String.valueOf(v2);
                        back = getString(table, name);
                        verified = wrote.equals(back);
                        result("Settings鍵 " + table + "/" + name + "：樂觀寫入被拒，"
                                + "改保守上限 " + full2 + " 寫入 " + v2
                                + " 讀回 " + back + (verified ? "，一致" : "，未確認"));
                    } else {
                        result("Settings鍵 " + table + "/" + name + "：寫入 " + v
                                + "/" + full + (calFull > 0 ? "（校準上限）" : "")
                                + " 讀回 " + back + (verified ? "，一致" : "，未確認"));
                    }
                }
                if (ok && verified) {
                    any = true;
                    brightnessHardware = true;
                    String n = name.toLowerCase(Locale.US);
                    if (n.contains("warm") || n.contains("cold") || n.contains("cool")
                            || n.contains("temp") || n.contains("ctm")) warmthHardware = true;
                }
            } catch (Throwable t) {
                result("Settings鍵 " + table + "/" + name + "：失敗 "
                        + t.getClass().getSimpleName() + " " + t.getMessage());
            }
        }
        if (tried == 0) result("Settings鍵：掃描無可寫候選（詳見診斷清單）");
        return any;
    }

    private boolean putInt(String table, String name, int v) {
        if (table.equals("global")) return Settings.Global.putInt(ctx.getContentResolver(), name, v);
        if (table.equals("secure")) return Settings.Secure.putInt(ctx.getContentResolver(), name, v);
        return Settings.System.putInt(ctx.getContentResolver(), name, v);
    }

    private boolean putFloat(String table, String name, float v) {
        if (table.equals("global")) return Settings.Global.putFloat(ctx.getContentResolver(), name, v);
        if (table.equals("secure")) return Settings.Secure.putFloat(ctx.getContentResolver(), name, v);
        return Settings.System.putFloat(ctx.getContentResolver(), name, v);
    }

    private String getString(String table, String name) {
        try {
            if (table.equals("global")) return Settings.Global.getString(ctx.getContentResolver(), name);
            if (table.equals("secure")) return Settings.Secure.getString(ctx.getContentResolver(), name);
            return Settings.System.getString(ctx.getContentResolver(), name);
        } catch (Throwable t) {
            return "讀不到";
        }
    }

    // 5) Vendor intent / service probes (diagnostics only, never blind-send).
    private List<String> probeVendor() {
        List<String> out = new ArrayList<>();
        String[] actions = {
                "com.onyx.action.FRONTLIGHT", "com.onyx.intent.action.FRONT_LIGHT",
                "android.intent.action.FRONTLIGHT",
                "com.pubook.action.FRONTLIGHT", "com.pubu.action.FRONTLIGHT",
                "com.bigme.action.FRONTLIGHT", "com.hisense.action.FRONTLIGHT"};
        PackageManager pm = ctx.getPackageManager();
        for (String a : actions) {
            try {
                ResolveInfo ri = pm.resolveActivity(new Intent(a), 0);
                List<ResolveInfo> rcv = pm.queryBroadcastReceivers(new Intent(a), 0);
                out.add("intent " + a + "：" + (ri != null
                        ? "activity=" + ri.activityInfo.packageName : "無activity")
                        + "，receivers=" + (rcv == null ? 0 : rcv.size()));
            } catch (Throwable t) {
                out.add("intent " + a + "：查詢失敗 " + t.getClass().getSimpleName());
            }
        }
        String[] services = {"eink", "frontlight", "front_light", "EinkService",
                "onyx", "display", "lights"};
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method get = sm.getMethod("getService", String.class);
            for (String s : services) {
                try {
                    IBinder b = (IBinder) get.invoke(null, s);
                    out.add("service " + s + "：" + (b == null ? "無"
                            : "存在 " + b.getInterfaceDescriptor()));
                } catch (Throwable t) {
                    out.add("service " + s + "：查詢失敗 " + t.getClass().getSimpleName());
                }
            }
        } catch (Throwable t) {
            out.add("service 查詢不可用：" + t.getClass().getSimpleName());
        }
        return out;
    }

    /** Full diagnostics for screenshot reporting. No personal data. */
    public String diagnostics() {
        cachedKeys = null; // rescan so values are current
        StringBuilder sb = new StringBuilder();
        sb.append("裝置：").append(Build.MANUFACTURER).append(" / ").append(Build.BRAND)
                .append(" / ").append(Build.MODEL)
                .append("（device=").append(Build.DEVICE)
                .append(" product=").append(Build.PRODUCT).append("）\n");
        sb.append("Android：").append(Build.VERSION.RELEASE)
                .append("（SDK ").append(Build.VERSION.SDK_INT).append("）\n");
        sb.append("WRITE_SETTINGS 授權：").append(canWriteSettings() ? "已授權" : "未授權")
                .append("\n");
        sb.append("視窗亮度：").append(windowBrightness < 0 ? "未設定" : windowBrightness)
                .append("\n");
        sb.append("— 前光校準 —\n").append(calibrationDetail()).append("\n");
        sb.append("— 上次套用各途徑結果 —\n");
        if (lastResults.isEmpty()) sb.append("（尚未套用，請先拉動冷光/暖光滑桿）\n");
        for (String r : lastResults) sb.append("• ").append(r).append("\n");
        sb.append("— sysfs 節點 —\n");
        List<File> nodes = sysfsNodes();
        if (nodes.isEmpty()) sb.append("（無節點或不可列舉）\n");
        for (File node : nodes) {
            File bf = new File(node, "brightness");
            sb.append(node.getPath()).append("（").append(classifyNode(node.getName()))
                    .append("）brightness=").append(bf.exists() ? readTrim(bf) : "無")
                    .append(" max=").append(readTrim(new File(node, "max_brightness")))
                    .append(" 可寫=").append(bf.canWrite()).append("\n");
        }
        sb.append("— Settings 前光相關鍵（掃描）—\n");
        List<String[]> keys = scanKeys();
        if (keys.isEmpty()) sb.append("（無）\n");
        int shown = 0;
        for (String[] k : keys) {
            if (shown++ >= 60) { sb.append("…（其餘省略）\n"); break; }
            String v = k[2].length() > 40 ? k[2].substring(0, 40) + "…" : k[2];
            sb.append(k[0]).append("/").append(k[1]).append(" = ").append(v).append("\n");
        }
        sb.append("— 廠商 intent/service 探測（僅探測，未發送）—\n");
        for (String p : probeVendor()) sb.append("• ").append(p).append("\n");
        return sb.toString();
    }
}
