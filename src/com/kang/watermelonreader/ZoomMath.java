package com.kang.watermelonreader;

/**
 * Pure pinch-zoom geometry for paged-image reading (PDF original and
 * comics share it). No Android types, so it is JVM-testable.
 *
 * Model: the page content (W x H in its own units: PDF points or
 * bitmap pixels) is fit into the margin inset rect (mL, mT, cw, ch)
 * at fit scale, then multiplied by zoom (1..5). At pan (0,0) the
 * scaled content is centred in the inset rect; pan shifts it.
 * Pan is clamped so the content never leaves a gap inside the inset
 * rect on any axis where it overflows, and is forced to 0 on axes
 * where it fits (so zoom 1 is always centred).
 */
public final class ZoomMath {
    public static final float MIN_ZOOM = 1f;
    public static final float MAX_ZOOM = 5f;
    /** Below this a pinch/double-tap counts as back to fit. */
    public static final float FIT_EPSILON = 1.01f;

    private ZoomMath() {}

    public static float clampZoom(float zoom) {
        if (Float.isNaN(zoom)) return MIN_ZOOM;
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoom));
    }

    /** Fit scale of content W x H into inset cw x ch. */
    public static float fitScale(float contentW, float contentH,
                                 float cw, float ch) {
        if (contentW <= 0 || contentH <= 0) return 1f;
        return Math.min(cw / contentW, ch / contentH);
    }

    /** Displayed content width at the given zoom. */
    public static float dispW(float contentW, float fit, float zoom) {
        return contentW * fit * zoom;
    }

    public static float dispH(float contentH, float fit, float zoom) {
        return contentH * fit * zoom;
    }

    /** Content left edge (screen px) for a pan value. */
    public static float left(float mL, float cw, float dispW, float panX) {
        return mL + (cw - dispW) / 2f + panX;
    }

    public static float top(float mT, float ch, float dispH, float panY) {
        return mT + (ch - dispH) / 2f + panY;
    }

    /**
     * Clamp one pan axis: content of displayed size disp inside an
     * inset of size inset. Fits -> 0 (centred). Overflows -> pan
     * range keeps both content edges at or beyond the inset edges.
     */
    public static float clampPanAxis(float pan, float disp, float inset) {
        if (disp <= inset) return 0f;
        float max = (disp - inset) / 2f;
        return Math.max(-max, Math.min(max, pan));
    }

    /**
     * Pan after zooming from oldZoom to newZoom keeping the content
     * point under the focal point (fx, fy) stationary on screen.
     * Returns {panX, panY}, already clamped.
     */
    public static float[] focalPan(float fx, float fy,
                                   float mL, float mT, float cw, float ch,
                                   float contentW, float contentH, float fit,
                                   float oldZoom, float newZoom,
                                   float panX, float panY) {
        float oldW = dispW(contentW, fit, oldZoom);
        float oldH = dispH(contentH, fit, oldZoom);
        float newW = dispW(contentW, fit, newZoom);
        float newH = dispH(contentH, fit, newZoom);
        // Content fraction under the focal point before the zoom.
        float fracX = oldW > 0 ? (fx - left(mL, cw, oldW, panX)) / oldW : 0.5f;
        float fracY = oldH > 0 ? (fy - top(mT, ch, oldH, panY)) / oldH : 0.5f;
        // Solve pan so the same fraction sits under the focal point.
        float newPanX = fx - fracX * newW - (mL + (cw - newW) / 2f);
        float newPanY = fy - fracY * newH - (mT + (ch - newH) / 2f);
        return new float[]{
                clampPanAxis(newPanX, newW, cw),
                clampPanAxis(newPanY, newH, ch)};
    }
}
