package com.example.carwithin;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * "RIDE DASH · EVA" stand-by skin, faithfully ported from wsxlma/ninebot-theme-ride-dash:
 * exact palette, honeycomb mesh, hazard stripes, and the theme's self-drawn cut-corner
 * digit glyphs (ghost-zero padding). Kept minimal — it is only the place-holder.
 */
public final class StandbyPattern {
    private static final SimpleDateFormat CLOCK = new SimpleDateFormat("HHmm", Locale.ROOT);
    private static volatile Bitmap logo;
    private static volatile Typeface typeface;
    private static volatile Typeface cjkTypeface;

    private static Typeface cjk() {
        return cjkTypeface != null ? cjkTypeface : Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    // Exact palette from theme.json / rdPalette().
    private static final int BG = 0xff0d0514;
    private static final int ORANGE = 0xfff29133;
    private static final int ORANGE_DIM = 0xffce8030;
    private static final int GREEN = 0xff78eb28;
    private static final int WHITE = 0xffeee5d6;
    private static final int GHOST = 0xff2d2130;
    private static final int HEX_LINE = 0x2ef29133;   // amber fine lines
    private static final int HEX_FILL = 0x1cf29133;   // sparse amber fill
    private static final int HEX_ACCENT = 0x0ef29133; // faint amber fill
    private static final int HAZARD = 0xffffae3c;     // accentWarn

    private static final double ADVANCE = 46.0;
    private static final double GHOST_BIAS = 0.65;
    private static final double FONT_SCALE = 1.15;

    public static void setLogo(Bitmap bitmap) { logo = bitmap; }

    public static void setTypeface(Typeface tf) { typeface = tf; }

    public static void setCjkTypeface(Typeface tf) { cjkTypeface = tf; }

    public static void draw(Canvas canvas, Paint paint, int frame, int fps) {
        int w = canvas.getWidth();
        int h = canvas.getHeight();
        if (w <= 0 || h <= 0) return;
        float s = h / 336f;
        float t = frame / (float) Math.max(1, fps);

        paint.reset();
        paint.setAntiAlias(true);
        paint.setColor(BG);
        canvas.drawRect(0, 0, w, h, paint);

        drawHexGrid(canvas, paint, w, h, s, t);
        drawHazard(canvas, paint, 0, 0, w, 12 * s, s);
        drawHazard(canvas, paint, 0, h - 14 * s, w, 14 * s, s);

        // Slow scanning sheen.
        float sheenY = (t * 0.5f % 1f) * h;
        paint.setShader(new LinearGradient(0, sheenY - h * 0.07f, 0, sheenY + h * 0.07f,
                new int[]{0x00ffae3c, 0x14ffae3c, 0x00ffae3c}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(null);

        // Logo (breathing) with hazard-striped frame.
        float logoSize = 118 * s;
        float pulse = 1f + 0.03f * (float) Math.sin(t * Math.PI * 1.4);
        float ls = logoSize * pulse;
        float lcx = w * 0.17f;
        float lcy = h * 0.5f;
        if (logo != null && !logo.isRecycled()) {
            RectF dst = new RectF(lcx - ls / 2, lcy - ls / 2, lcx + ls / 2, lcy + ls / 2);
            canvas.drawBitmap(logo, new Rect(0, 0, logo.getWidth(), logo.getHeight()), dst, paint);
        } else {
            paint.setColor(ORANGE);
            canvas.drawCircle(lcx, lcy, ls * 0.4f, paint);
        }

        float tx = lcx + logoSize / 2 + 28 * s;
        Typeface tf = typeface != null ? typeface : Typeface.create("sans-serif", Typeface.BOLD);
        paint.setTypeface(tf);
        paint.setTextAlign(Paint.Align.LEFT);
        paint.setColor(WHITE);
        paint.setTextSize(30 * s);
        canvas.drawText("CarWithin", tx, h * 0.26f, paint);
        float bw = paint.measureText("CarWithin");
        paint.setColor(ORANGE);
        canvas.drawText(" × NIU", tx + bw, h * 0.26f, paint);

        paint.setTypeface(cjk());
        paint.setTextSize(14 * s);
        paint.setColor(0xffeee5d6);
        canvas.drawText("小牛投屏 · 仪表已连接", tx, h * 0.26f + 22 * s, paint);

        // Big self-drawn cut-corner clock digits (ghost zero padding).
        int hhmm = intTime();
        drawIntGroup(canvas, paint, hhmm, 4, tx + 190 * s, h * 0.50f - 32 * s, 0.64 * s, WHITE, GHOST);

        paint.setTypeface(cjk());
        paint.setTextSize(12 * s);
        paint.setColor(ORANGE_DIM);
        canvas.drawText("时间 TIME", tx, h * 0.72f, paint);

        // Status pulse.
        float dotCx = tx + 8 * s;
        float dotCy = h * 0.86f;
        float dr = 5 * s + 3 * s * (float) Math.abs(Math.sin(t * 3.2));
        paint.setColor(0x3378eb28);
        canvas.drawCircle(dotCx, dotCy, dr + 4 * s, paint);
        paint.setColor(GREEN);
        canvas.drawCircle(dotCx, dotCy, dr, paint);
        paint.setTypeface(cjk());
        paint.setTextSize(16 * s);
        paint.setColor(WHITE);
        canvas.drawText("占位画面 · 等待 CarLife 画面", dotCx + 18 * s, dotCy + 5 * s, paint);
    }

    private static int intTime() {
        String s = CLOCK.format(new Date()); // HHmm
        try { return Integer.parseInt(s); } catch (Exception e) { return 0; }
    }

    private static void drawHexGrid(Canvas canvas, Paint paint, int w, int h, float s, float t) {
        float R = 26 * s;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1f * s);
        Path p = new Path();
        int row = 0;
        for (float cy = -R; cy < h + R; cy += R * 1.5f, row++) {
            float off = (row % 2 == 0) ? 0 : R * 0.866f;
            int col = 0;
            for (float cx = -R + off; cx < w + R; cx += R * 1.732f, col++) {
                p.reset();
                for (int i = 0; i < 6; i++) {
                    double a = Math.PI / 3 * i + Math.PI / 6;
                    float x = cx + (float) Math.cos(a) * R;
                    float y = cy + (float) Math.sin(a) * R;
                    if (i == 0) p.moveTo(x, y); else p.lineTo(x, y);
                }
                p.close();
                // Sparse amber fills only — the reference mesh is mostly dark with amber lines.
                int cell = (row * 31 + col * 17);
                if (cell % 9 == 0) {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(HEX_FILL);
                    canvas.drawPath(p, paint);
                    paint.setStyle(Paint.Style.STROKE);
                } else if (cell % 4 == 0) {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(HEX_ACCENT);
                    canvas.drawPath(p, paint);
                    paint.setStyle(Paint.Style.STROKE);
                }
                paint.setColor(HEX_LINE);
                canvas.drawPath(p, paint);
            }
        }
        paint.setStyle(Paint.Style.FILL);
    }

    private static void drawHazard(Canvas canvas, Paint paint, float x, float y, float w, float hgt, float s) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xff0a0504);
        canvas.drawRect(x, y, x + w, y + hgt, paint);
        float period = 26 * s;
        float stripe = 13 * s;
        Path p = new Path();
        for (float x0 = x - hgt; x0 < x + w + hgt; x0 += period) {
            p.reset();
            p.moveTo(x0, y + hgt);
            p.lineTo(x0 + stripe, y + hgt);
            p.lineTo(x0 + stripe + hgt, y);
            p.lineTo(x0 + hgt, y);
            p.close();
            canvas.drawPath(p, paint);
        }
        paint.setColor(HAZARD);
        for (float x0 = x - hgt; x0 < x + w + hgt; x0 += period) {
            p.reset();
            p.moveTo(x0, y + hgt);
            p.lineTo(x0 + stripe, y + hgt);
            p.lineTo(x0 + stripe + hgt, y);
            p.lineTo(x0 + hgt, y);
            p.close();
            canvas.drawPath(p, paint);
        }
    }

    // ---- Self-drawn cut-corner digits (ported from RideDashTheme.swift rdGlyphs) ----

    private static final double[][] OUTER = {
        {41.29,86.33,26.01,99.73,0.00,99.73,12.33,13.14,27.88,0.00,53.08,0.00},
        {11.80,92.23,10.99,93.83,0.27,93.83,9.92,24.13,9.38,18.50,3.49,11.26,16.35,0.27,24.40,0.27},
        {47.45,46.11,36.73,56.03,20.38,56.03,17.43,58.45,13.94,81.50,13.94,88.74,35.39,88.74,33.78,100.27,0.27,100.54,6.70,53.89,17.16,44.50,33.24,44.50,36.73,41.55,40.21,12.06,18.77,11.80,20.11,0.27,53.35,0.00},
        {35.39,86.33,20.11,99.73,0.00,99.73,1.61,88.20,17.16,88.20,24.66,81.77,27.61,56.03,14.48,55.76,16.09,44.24,29.22,44.24,30.03,43.43,33.78,18.23,33.51,11.53,12.33,11.53,13.67,1.34,14.48,0.00,47.18,0.00},
        {42.63,7.51,35.66,54.69,35.66,58.45,39.14,58.45,37.80,69.44,33.51,69.97,30.29,93.57,19.03,93.83,21.72,69.97,0.00,69.44,31.10,5.36,32.71,4.29,42.09,5.90},
        {39.95,11.53,17.69,12.06,13.94,38.61,14.21,44.24,31.90,44.24,39.95,53.62,35.39,86.33,20.11,99.73,0.00,99.73,1.61,88.20,17.16,88.20,24.66,81.77,27.35,62.73,27.35,57.91,25.47,55.76,0.27,55.50,8.04,0.27,41.29,0.27},
        {45.84,11.53,30.83,11.53,22.79,18.23,19.84,38.61,20.11,44.24,47.18,44.24,39.41,99.73,0.00,99.73,12.06,13.40,27.61,0.00,46.92,0.00},
        {38.61,24.93,10.46,95.17,0.00,92.49,25.74,28.15,28.42,16.89,28.15,11.53,6.97,11.53,9.12,0.00,42.09,0.27},
        {41.29,86.33,26.01,99.73,0.00,99.73,12.06,13.40,27.61,0.00,53.35,0.27},
        {45.84,11.53,37.27,71.58,36.46,72.12,35.12,86.33,19.84,99.73,0.00,99.73,1.34,88.20,16.89,88.20,24.40,81.77,27.35,60.86,27.08,55.76,0.00,55.50,7.77,0.27,46.65,0.00},
    };
    // holes: [count, pairs...]* (concatenated)
    private static final double[][] HOLES = {
        {8,30.56,11.53,22.79,18.23,13.67,81.50,13.67,88.20,23.06,88.20,30.56,81.77,39.68,17.16,39.41,11.53},
        {0},
        {0},
        {0},
        {5,19.30,54.42,19.57,58.71,23.06,58.71,24.13,57.37,25.20,42.63},
        {0},
        {5,13.67,81.50,13.67,87.94,29.22,88.20,33.51,56.03,17.96,55.76},
        {0},
        {7,17.43,56.03,13.40,83.65,13.67,88.20,23.06,88.20,30.56,81.77,33.51,61.13,33.24,55.76,8,30.03,11.80,22.79,18.23,19.84,38.87,20.11,44.24,35.12,44.24,35.92,43.43,39.68,16.89,39.41,11.53},
        {6,17.16,13.67,13.67,43.97,29.22,44.24,31.64,31.64,33.51,11.80,18.23,11.53},
    };
    private static final double[] W = {53.08,24.13,53.08,47.18,42.63,41.29,47.18,42.09,53.35,46.65};
    private static final double[] INK_LEFT = {0.00,16.78,0.08,6.25,2.02,6.09,0.20,11.36,0.13,6.13};

    private static void glyphPath(Canvas canvas, Paint paint, int d, double ox, double oy, double u, int color) {
        d = Math.max(0, Math.min(9, d));
        Path p = new Path();
        double[] outer = OUTER[d];
        for (int i = 0; i < outer.length; i += 2) {
            float x = (float) (ox + outer[i] * u);
            float y = (float) (oy + outer[i + 1] * u);
            if (i == 0) p.moveTo(x, y); else p.lineTo(x, y);
        }
        p.close();
        double[] holes = HOLES[d];
        int idx = 0;
        while (idx < holes.length) {
            int cnt = (int) holes[idx];
            idx++;
            if (cnt > 0) {
                for (int k = 0; k < cnt; k++) {
                    float x = (float) (ox + holes[idx] * u);
                    float y = (float) (oy + holes[idx + 1] * u);
                    if (k == 0) p.moveTo(x, y); else p.lineTo(x, y);
                    idx += 2;
                }
                p.close();
            }
        }
        paint.setColor(color);
        canvas.drawPath(p, paint);
    }

    private static void drawIntGroup(Canvas canvas, Paint paint, int value, int cells, double rightX,
                                     double top, double u, int bright, int ghost) {
        int v = Math.max(0, value);
        int digits = Math.min(cells, digitCount(v));
        int ghosts = Math.max(0, cells - digits);
        int last = digitAt(v, 0);
        double pen = rightX - (INK_LEFT[last] + W[last]) * u;
        double[] pens = new double[digits];
        pens[0] = pen;
        for (int i = 1; i < digits; i++) {
            pen -= ADVANCE * u;
            pens[i] = pen;
        }
        double firstBrightPen = pens[digits - 1];
        for (int gi = 0; gi < ghosts; gi++) {
            double gpen = firstBrightPen - (ghosts - gi) * ADVANCE * u - GHOST_BIAS * u;
            glyphPath(canvas, paint, 0, gpen + INK_LEFT[0] * u, top, u, ghost);
        }
        for (int k = 0; k < digits; k++) {
            int dd = digitAt(v, k);
            glyphPath(canvas, paint, dd, pens[k] + INK_LEFT[dd] * u, top, u, bright);
        }
    }

    private static int digitCount(int v) {
        int n = 1; int t = v;
        while (t >= 10) { t /= 10; n++; }
        return n;
    }

    private static int digitAt(int v, int pos) {
        int t = v; int i = 0;
        while (i < pos) { t /= 10; i++; }
        return t % 10;
    }
}
