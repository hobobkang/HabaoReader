import com.kang.watermelonreader.FrontLightController;

/** JVM tests for front-light pathway pure logic (Pubook multi-pathway fix).
 *  javac -encoding UTF-8 -cp ../android-toolchain/sdk/platforms/android-34/android.jar \
 *    -d /tmp/t src/com/kang/watermelonreader/FrontLightController.java tests/FrontLightTest.java
 *  java -cp /tmp/t FrontLightTest */
public class FrontLightTest {
    static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("ok - " + m);
    }

    public static void main(String[] args) {
        int[] cw = FrontLightController.splitColdWarm(100, 0);
        check(cw[0] == 100 && cw[1] == 100, "neutral 100 both channels full (built-in max)");
        cw = FrontLightController.splitColdWarm(90, 25);
        check(cw[1] == 90 && cw[0] == 30, "warmth 25 ratio kept, dominant full");
        cw = FrontLightController.splitColdWarm(60, -25);
        check(cw[0] == 60 && cw[1] == 20, "warmth -25 ratio kept, dominant full");
        cw = FrontLightController.splitColdWarm(0, 0);
        check(cw[0] == 0 && cw[1] == 0, "brightness 0 both off");
        cw = FrontLightController.splitColdWarm(80, 50);
        check(cw[0] == 0 && cw[1] == 80, "warmest all warm");
        cw = FrontLightController.splitColdWarm(80, -50);
        check(cw[0] == 80 && cw[1] == 0, "coldest all cold");

        check(FrontLightController.scale100(50, 255) == 128, "scale 50->128/255");
        check(FrontLightController.scale100(100, 32) == 32, "scale cap");
        check(FrontLightController.scale100(0, 255) == 0, "scale zero");
        check(FrontLightController.scale100(50, 0) == 128, "scale bad max -> 255");

        check(FrontLightController.classifyNode("warm").equals("warm"), "node warm");
        check(FrontLightController.classifyNode("backlight_warm").equals("warm"), "node backlight_warm");
        check(FrontLightController.classifyNode("white").equals("cold"), "node white=cold");
        check(FrontLightController.classifyNode("backlight_cool").equals("cold"), "node cool=cold");
        check(FrontLightController.classifyNode("onyx_bl_ct").equals("ct"), "node onyx_bl_ct");
        check(FrontLightController.classifyNode("onyx_bl_br").equals("generic"), "node onyx_bl_br generic");
        check(FrontLightController.classifyNode("panel0-backlight").equals("generic"), "node panel generic");
        check(FrontLightController.classifyNode("lm3630a_led").equals("generic"), "node lm3630a generic");

        check(FrontLightController.isLightKey("screen_cool_brightness"), "key cool brightness");
        check(FrontLightController.isLightKey("frontlight_warmth"), "key frontlight warmth");
        check(FrontLightController.isLightKey("color_temp_level"), "key color_temp");
        check(!FrontLightController.isLightKey("wifi_on"), "key wifi not light");

        check(FrontLightController.isWritableCandidate("screen_warm_brightness", "120"),
                "candidate warm brightness");
        check(!FrontLightController.isWritableCandidate("screen_brightness_mode", "1"),
                "mode excluded");
        check(!FrontLightController.isWritableCandidate("screen_off_timeout", "60000"),
                "timeout excluded");
        check(!FrontLightController.isWritableCandidate("brightness_auto", "1"),
                "auto excluded");
        check(!FrontLightController.isWritableCandidate("frontlight_name", "abc"),
                "non-numeric excluded");

        check(FrontLightController.guessMax(200) == 255, "guessMax 200->255");
        check(FrontLightController.guessMax(80) == 255, "guessMax 80->255 optimistic (was 100, underestimated)");
        check(FrontLightController.guessMax(20) == 255, "guessMax 20->255 optimistic");
        check(FrontLightController.guessMax(0) == 255, "guessMax 0->255");
        check(FrontLightController.guessMax(300) == 1023, "guessMax 300->1023");
        check(FrontLightController.guessMaxConservative(80) == 100, "conservative 80->100");
        check(FrontLightController.guessMaxConservative(20) == 32, "conservative 20->32");
        check(FrontLightController.scale100(100, 180) == 180, "calibrated full 180 reached at 100");
        check(FrontLightController.scale100(50, 180) == 90, "calibrated scale half");
        check(FrontLightController.rawToLevel(226, 226) == 100, "raw calibrated max -> 100");
        check(FrontLightController.rawToLevel(113, 226) == 50, "raw half -> 50");
        check(FrontLightController.rawToLevel(0, 220) == 0, "raw zero -> 0 (off)");
        check(FrontLightController.rawToLevel(255, 0) == 100, "raw bad full -> 255");

        check(FrontLightController.levelForKey("screen_warm_brightness", 100, 0) == 100,
                "level warm key neutral full");
        check(FrontLightController.levelForKey("screen_cool_brightness", 100, 0) == 100,
                "level cool key neutral full");
        check(FrontLightController.levelForKey("screen_warm_brightness", 100, 50) == 100,
                "level warm key warmest");
        check(FrontLightController.levelForKey("screen_cool_brightness", 100, 50) == 0,
                "level cool key warmest");
        check(FrontLightController.levelForKey("color_temp", 100, 0) == 50,
                "level color_temp neutral");
        check(FrontLightController.levelForKey("backlight_level", 39, 0) == 39,
                "level generic = brightness");

        // Dual channel (Pubook built-in style)
        cw = FrontLightController.legacyToColdWarm(71, -8);
        check(cw[0] == 71 && cw[1] == 51, "legacy 71/-8 -> cold71 warm51");
        cw = FrontLightController.legacyToColdWarm(100, 0);
        check(cw[0] == 100 && cw[1] == 100, "legacy neutral max -> both 100");
        int[] bw = FrontLightController.deriveBrightnessWarmth(100, 37);
        check(bw[0] == 100 && bw[1] == -23, "derive 100/37 -> 100/-23");
        bw = FrontLightController.deriveBrightnessWarmth(30, 90);
        check(bw[0] == 90 && bw[1] == 25, "derive 30/90 -> 90/25");
        bw = FrontLightController.deriveBrightnessWarmth(0, 0);
        check(bw[0] == 0 && bw[1] == 0, "derive both off");
        bw = FrontLightController.deriveBrightnessWarmth(80, 0);
        check(bw[0] == 80 && bw[1] == -50, "derive cold only");
        // Round-trip legacy -> dual -> legacy
        for (int b : new int[]{0, 39, 71, 100})
            for (int w : new int[]{-50, -23, 0, 25, 50}) {
                int[] c2 = FrontLightController.legacyToColdWarm(b, w);
                int[] b2 = FrontLightController.deriveBrightnessWarmth(c2[0], c2[1]);
                // Brightness 0 carries no warmth information.
                check(Math.abs(b2[0] - b) <= 1
                        && (b == 0 || Math.abs(b2[1] - w) <= 1),
                        "roundtrip " + b + "/" + w);
            }
        int[] eff = FrontLightController.effectiveLevels(71, 58, true, false);
        check(eff[0] == 71 && eff[1] == 0, "warm off writes 0, value kept by caller");
        eff = FrontLightController.effectiveLevels(71, 58, false, false);
        check(eff[0] == 0 && eff[1] == 0, "both off");
        // Linked adjust keeps the difference
        int[] r = FrontLightController.linkedAdjust(71, 58, 0, 81);
        check(r[0] == 81 && r[1] == 68, "linked cold +10 -> warm +10");
        r = FrontLightController.linkedAdjust(71, 58, 1, 48);
        check(r[0] == 61 && r[1] == 48, "linked warm -10 -> cold -10");
        r = FrontLightController.linkedAdjust(95, 100, 0, 100);
        check(r[0] == 95 && r[1] == 100, "linked saturates: diff kept, no move");
        r = FrontLightController.linkedAdjust(90, 80, 0, 100);
        check(r[0] == 100 && r[1] == 90, "linked to max within headroom");
        r = FrontLightController.linkedAdjust(10, 5, 0, 0);
        check(r[0] == 5 && r[1] == 0, "linked down limited by other channel");
        check(FrontLightController.levelForKeyDual("screen_warm_brightness", 71, 58) == 58,
                "dual warm key");
        check(FrontLightController.levelForKeyDual("screen_cool_brightness", 71, 58) == 71,
                "dual cool key");
        check(FrontLightController.levelForKeyDual("backlight_level", 71, 58) == 71,
                "dual generic = dominant");
        // Calibrated per-channel full scale (Kang Pubook 2 Pro)
        check(FrontLightController.scale100(100, 226) == 226, "cold 100 -> cal 226");
        check(FrontLightController.scale100(100, 220) == 220, "warm 100 -> cal 220");
        check(FrontLightController.scale100(71, 226) == 160, "cold 71 -> 160/226");

        System.out.println("FrontLightTest all passed");
    }
}
