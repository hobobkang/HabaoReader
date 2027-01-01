package com.kang.watermelonreader;

import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import java.util.Random;

/**
 * Faint paper-fibre texture for the eye-care page
 * (Kang 2027-01-01): random short fibres and specks,
 * no grid lines, generated once as a small tile and
 * repeated. Kang found the first version invisible
 * on his tablet (2027-01-01); vc79 raised it too far
 * ("too strong"), so vc80 sits midway between the
 * invisible vc78 and the too-strong vc79;
 * tiling a 256px bitmap is cheap for page turns.
 */
public final class PaperTexture {
    private PaperTexture() {}

    private static Bitmap tile;
    private static Paint tilePaint;

    /** The shared 256x256 transparent fibre tile. */
    public static synchronized Bitmap tile() {
        if (tile != null) return tile;
        int size = 256;
        Bitmap bmp = Bitmap.createBitmap(
                size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Random rnd = new Random(20270101L);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStrokeCap(Paint.Cap.ROUND);
        // Soft uneven patches, like real paper density.
        p.setStyle(Paint.Style.FILL);
        for (int i = 0; i < 16; i++) {
            float x = rnd.nextFloat() * size;
            float y = rnd.nextFloat() * size;
            float r = 18f + rnd.nextFloat() * 46f;
            p.setColor(rnd.nextBoolean()
                    ? Color.argb(3 + rnd.nextInt(4),
                            150, 120, 78)
                    : Color.argb(3 + rnd.nextInt(4),
                            255, 254, 246));
            c.drawCircle(x, y, r, p);
        }
        p.setStyle(Paint.Style.STROKE);
        // Short random fibres, warm dark and pale.
        for (int i = 0; i < 1750; i++) {
            float x = rnd.nextFloat() * size;
            float y = rnd.nextFloat() * size;
            double ang = rnd.nextDouble() * Math.PI;
            float len = 3f + rnd.nextFloat() * 9f;
            boolean dark = rnd.nextBoolean();
            p.setColor(dark
                    ? Color.argb(20 + rnd.nextInt(22),
                            118, 92, 58)
                    : Color.argb(23 + rnd.nextInt(25),
                            255, 252, 240));
            p.setStrokeWidth(1f + rnd.nextFloat() * 0.8f);
            c.drawLine(x, y,
                    x + (float) Math.cos(ang) * len,
                    y + (float) Math.sin(ang) * len, p);
        }
        // Fine specks.
        for (int i = 0; i < 2500; i++) {
            float x = rnd.nextFloat() * size;
            float y = rnd.nextFloat() * size;
            boolean dark = rnd.nextBoolean();
            p.setColor(dark
                    ? Color.argb(16 + rnd.nextInt(20),
                            108, 86, 52)
                    : Color.argb(19 + rnd.nextInt(23),
                            255, 255, 248));
            c.drawPoint(x, y, p);
        }
        tile = bmp;
        return tile;
    }

    /** Paint that fills a rect with the tiled texture. */
    public static synchronized Paint tilePaint() {
        if (tilePaint == null) {
            tilePaint = new Paint();
            tilePaint.setShader(new BitmapShader(tile(),
                    Shader.TileMode.REPEAT,
                    Shader.TileMode.REPEAT));
        }
        return tilePaint;
    }

    /** Background drawable: solid colour + tiled fibres,
     *  for the settings preview. */
    public static Drawable background(
            Resources res, int bgArgb, boolean textured) {
        if (!textured) return new ColorDrawable(bgArgb);
        BitmapDrawable fibres =
                new BitmapDrawable(res, tile());
        fibres.setTileModeXY(Shader.TileMode.REPEAT,
                Shader.TileMode.REPEAT);
        return new LayerDrawable(new Drawable[]{
                new ColorDrawable(bgArgb), fibres});
    }
}
