import com.kang.watermelonreader.ZoomMath;

/** JVM tests for pinch-zoom geometry (PDF original + comics).
 *  javac -encoding UTF-8 -d /tmp/t src/com/kang/watermelonreader/ZoomMath.java tests/ZoomMathTest.java
 *  java -cp /tmp/t ZoomMathTest */
public class ZoomMathTest {
    static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("ok - " + m);
    }
    static boolean near(float a, float b) { return Math.abs(a - b) < 0.01f; }

    public static void main(String[] args) {
        check(ZoomMath.clampZoom(0.5f) == 1f, "zoom floor 1");
        check(ZoomMath.clampZoom(9f) == 5f, "zoom cap 5");
        check(ZoomMath.clampZoom(Float.NaN) == 1f, "zoom NaN -> 1");

        // A4-ish page 595x842 into inset 1000x1400 at mL=40,mT=60.
        float mL = 40, mT = 60, cw = 1000, ch = 1400, W = 595, H = 842;
        float fit = ZoomMath.fitScale(W, H, cw, ch);
        check(near(ZoomMath.dispW(W, fit, 1f), cw) || near(ZoomMath.dispH(H, fit, 1f), ch),
                "fit touches one inset edge");
        check(ZoomMath.clampPanAxis(300, ZoomMath.dispW(W, fit, 1f), cw) == 0f
                || ZoomMath.dispW(W, fit, 1f) > cw, "fit-width axis pan 0");
        check(ZoomMath.clampPanAxis(300, 800, 1000) == 0f, "fits -> pan 0 centred");
        check(ZoomMath.clampPanAxis(9999, 2000, 1000) == 500f, "overflow pan clamped +");
        check(ZoomMath.clampPanAxis(-9999, 2000, 1000) == -500f, "overflow pan clamped -");
        // At clamp extremes content edges meet inset edges exactly.
        float leftAtMax = ZoomMath.left(mL, cw, 2000, 500);
        check(near(leftAtMax, mL), "max pan: left edge flush with inset left");
        float leftAtMin = ZoomMath.left(mL, cw, 2000, -500);
        check(near(leftAtMin + 2000, mL + cw), "min pan: right edge flush");

        // Focal invariance: zoom 1->2 about (300,400), content point stays.
        float[] pan = ZoomMath.focalPan(300, 400, mL, mT, cw, ch, W, H, fit,
                1f, 2f, 0f, 0f);
        float oldW = ZoomMath.dispW(W, fit, 1f), oldH = ZoomMath.dispH(H, fit, 1f);
        float newW = ZoomMath.dispW(W, fit, 2f), newH = ZoomMath.dispH(H, fit, 2f);
        float fracOldX = (300 - ZoomMath.left(mL, cw, oldW, 0)) / oldW;
        float fracNewX = (300 - ZoomMath.left(mL, cw, newW, pan[0])) / newW;
        float fracOldY = (400 - ZoomMath.top(mT, ch, oldH, 0)) / oldH;
        float fracNewY = (400 - ZoomMath.top(mT, ch, newH, pan[1])) / newH;
        check(near(fracOldX, fracNewX), "focal x fraction preserved");
        check(near(fracOldY, fracNewY), "focal y fraction preserved");

        // Zoom back to 1 about any focal point recentres (pan 0).
        float[] back = ZoomMath.focalPan(900, 1300, mL, mT, cw, ch, W, H, fit,
                3f, 1f, 200f, -150f);
        check(back[0] == 0f && back[1] == 0f, "zoom to 1 recentres");

        // Extreme focal at corner, zoom to 5: pan stays in range.
        float[] corner = ZoomMath.focalPan(mL, mT, mL, mT, cw, ch, W, H, fit,
                1f, 5f, 0f, 0f);
        float w5 = ZoomMath.dispW(W, fit, 5f), h5 = ZoomMath.dispH(H, fit, 5f);
        check(Math.abs(corner[0]) <= (w5 - cw) / 2f + 0.01f, "corner zoom panX in range");
        check(Math.abs(corner[1]) <= (h5 - ch) / 2f + 0.01f, "corner zoom panY in range");
        System.out.println("ALL PASS");
    }
}
