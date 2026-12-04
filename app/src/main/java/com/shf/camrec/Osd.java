package com.shf.camrec;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;

import java.util.Locale;

/**
 * Burns the overlay straight into the encoded picture (NV12 Y plane + chroma),
 * so it is part of the MP4 and not a UI-only label.
 *
 * 1.5.0 - two separate layouts, both designed against the 1280x720 frame and
 * verified offline with the same 雅黑 bold metrics the device uses:
 *
 * <pre>
 * 行车（非四宫格）   左下角一条 728x58 的白底 alpha45 条：
 *                    速度(42) 右对齐到 x=90 | km/h(20) @96 | 时间(26) @164 | 坐标(21) @444
 *                    四段墨迹底缘统一在 y=693，速度预留三位数，数字变化时不会跳动
 *
 * 哨兵（四宫格）     四个 48x40 白底 alpha105 小框贴在每格左下角，黄字前后左右
 *                    前视格底部一条 576x44 白底 alpha105 条：坐标(21) + 18 + 时间(26)
 *                    （1.5.2 起条宽顶到前视格右边界 x=640）
 * </pre>
 *
 * 1.5.2 - 时间从 HH:mm:ss 改成 yyyy-MM-dd HH:mm:ss（19 字，268 px @26），
 * 两处底板相应加宽：行车条 585 → 728，哨兵前视条 446 → 576 并左移到 x=64。
 *
 * All text is #FFD000 bold with a 2 px black stroke - on a semi-transparent
 * white plate that is the only way to stay legible over both asphalt and sky.
 *
 * Geometry is fixed by CONVENTION at 1280x720 (Recorder.DST_W/H): every x is
 * even so the NV12 2x2 chroma blocks line up.
 */
public final class Osd {

    private static final int W = Recorder.DST_W;
    private static final int H = Recorder.DST_H;

    private static final int YEL = 0xFFFFD000;
    private static final int BLACK = 0xFF000000;
    private static final int PLATE_DRIVE = 0x2DFFFFFF;   // alpha 45
    private static final int PLATE_SENTRY = 0x69FFFFFF;  // alpha 105
    private static final int STROKE = 2;

    // ---------------- 行车：左下角信息条 ----------------
    private static final int D_X = 12, D_Y = 650, D_W = 728, D_H = 58, D_R = 8;
    private static final int D_SPD_RIGHT = 90;   // 数字右对齐线，预留三位数（63 px）
    private static final int D_KMH_X = 96;
    /** 时间 = yyyy-MM-dd HH:mm:ss，雅黑粗体 26 px 实测 268 px，164+268=432。 */
    private static final int D_TIME_X = 164;
    private static final int D_COORD_X = 444;    // 432 + 12 间隙；坐标 271 px，收在 715

    /** 四段文字共同的墨迹底缘（相对块顶）。 */
    private static final int D_INK_BOTTOM = 43;
    private static final int F_SPD = 42, F_KMH = 20, F_TIME = 26, F_COORD = 21;

    // ---------------- 哨兵：四宫格 ----------------
    private static final int LAB_W = 48, LAB_H = 40, LAB_R = 6, LAB_INSET = 12;
    private static final int[] LAB_X = {12, 652, 12, 652};
    private static final int[] LAB_Y = {308, 308, 668, 668};
    private static final String[] LAB_TEXT = {"前", "后", "左", "右"};
    private static final int F_LAB = 30;

    // 前视格条：坐标 271 + 18 + 时间 268 = 557，条宽 576 收在前视格右边界 x=640；
    // 左端 64 贴住「前」标签（12..60）的右边 4 px。
    private static final int FB_X = 64, FB_Y = 308, FB_W = 576, FB_H = 44, FB_R = 8;
    private static final int FB_GAP = 18;

    // ---------------- 断流提示条 ----------------
    private static final int S_W = 660, S_H = 52, S_Y = 20, S_R = 8;
    private static final int F_SIG = 26;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect bounds = new Rect();

    private Layer[] labels;
    private Layer drive, sentryLine, signal;
    private String driveKey = "", sentryKey = "", signalKey = "";

    public Osd() {
        paint.setTypeface(Typeface.DEFAULT_BOLD);
    }

    /**
     * Called once per encoded frame from the recorder worker thread.
     *
     * @param quad      true when the picture is the sentry 4-up view
     * @param speed     km/h digits, or "--"
     * @param clock     yyyy-MM-dd HH:mm:ss
     * @param coord     "北纬31.2304 东经121.4737", or "--"
     * @param showSpeed / showTime / showCoord  the user's burn-in switches
     * @param signalOk  false => the strip says the frame is not live
     * @param lostSec   how long the feed has been down
     */
    public void decorate(byte[] nv12, boolean quad, String speed, String clock, String coord,
                         boolean showSpeed, boolean showTime, boolean showCoord,
                         boolean signalOk, long lostSec) {
        if (quad) {
            Layer[] lab = labels();
            for (Layer l : lab) apply(nv12, l);
            if (showTime || showCoord) {
                String key = coord + "|" + clock + "|" + showCoord + "|" + showTime;
                if (!key.equals(sentryKey)) {
                    sentryLine = buildSentryLine(coord, clock, showCoord, showTime);
                    sentryKey = key;
                }
                apply(nv12, sentryLine);
            }
        } else if (showSpeed || showTime || showCoord) {
            String key = speed + "|" + clock + "|" + coord + "|"
                    + showSpeed + showTime + showCoord;
            if (!key.equals(driveKey)) {
                drive = buildDrive(speed, clock, coord, showSpeed, showTime, showCoord);
                driveKey = key;
            }
            apply(nv12, drive);
        }

        if (!signalOk) {
            String key = speed + "|" + lostSec + "|" + quad;
            if (!key.equals(signalKey)) {
                signal = buildSignal(speed, lostSec, quad);
                signalKey = key;
            }
            apply(nv12, signal);
        }
    }

    // ---------------- layer construction ----------------

    private Layer[] labels() {
        if (labels != null) return labels;
        Layer[] out = new Layer[LAB_TEXT.length];
        for (int i = 0; i < out.length; i++) {
            final String s = LAB_TEXT[i];
            out[i] = build(LAB_X[i], LAB_Y[i], LAB_W, LAB_H, new Draw() {
                @Override
                public void draw(Canvas c, Paint p, int w, int h) {
                    plate(c, p, w, h, LAB_R, PLATE_SENTRY);
                    p.setTextAlign(Paint.Align.CENTER);
                    p.setTextSize(F_LAB);
                    // Ink centre of the box: baseline from the glyph bounds, not
                    // from font metrics (中文 descenders differ wildly between
                    // typefaces, and the quad boxes must be pixel identical).
                    p.getTextBounds(s, 0, s.length(), bounds);
                    float baseline = h / 2f - (bounds.top + bounds.bottom) / 2f;
                    ink(c, p, s, w / 2f, baseline);
                }
            });
        }
        labels = out;
        return out;
    }

    /** 行车左下：速度 | km/h | 时间 | 坐标，四段墨迹底缘齐平。 */
    private Layer buildDrive(final String speed, final String clock, final String coord,
                             final boolean showSpeed, final boolean showTime,
                             final boolean showCoord) {
        return build(D_X, D_Y, D_W, D_H, new Draw() {
            @Override
            public void draw(Canvas c, Paint p, int w, int h) {
                plate(c, p, w, h, D_R, PLATE_DRIVE);
                if (showSpeed) {
                    p.setTextAlign(Paint.Align.RIGHT);
                    p.setTextSize(F_SPD);
                    ink(c, p, speed, D_SPD_RIGHT, baseline(p, speed, D_INK_BOTTOM));
                    p.setTextAlign(Paint.Align.LEFT);
                    p.setTextSize(F_KMH);
                    ink(c, p, "km/h", D_KMH_X, baseline(p, "km/h", D_INK_BOTTOM));
                }
                if (showTime) {
                    p.setTextSize(F_TIME);
                    ink(c, p, clock, D_TIME_X, baseline(p, clock, D_INK_BOTTOM));
                }
                if (showCoord) {
                    p.setTextSize(F_COORD);
                    ink(c, p, coord, D_COORD_X, baseline(p, coord, D_INK_BOTTOM));
                }
            }
        });
    }

    /** 哨兵前视格底部：坐标 + 时间，整行在 446 宽里居中。 */
    private Layer buildSentryLine(final String coord, final String clock,
                                  final boolean showCoord, final boolean showTime) {
        return build(FB_X, FB_Y, FB_W, FB_H, new Draw() {
            @Override
            public void draw(Canvas c, Paint p, int w, int h) {
                plate(c, p, w, h, FB_R, PLATE_SENTRY);
                p.setTextAlign(Paint.Align.LEFT);
                float coordW = 0;
                if (showCoord) {
                    p.setTextSize(F_COORD);
                    coordW = p.measureText(coord);
                }
                float timeW = 0;
                if (showTime) {
                    p.setTextSize(F_TIME);
                    timeW = p.measureText(clock);
                }
                float total = coordW + (showCoord && showTime ? FB_GAP : 0) + timeW;
                float x = (w - total) / 2f;
                float inkBottom = h / 2f + 13;   // 26 px 字高的墨迹大致半高
                if (showCoord) {
                    p.setTextSize(F_COORD);
                    ink(c, p, coord, x, baseline(p, coord, (int) inkBottom));
                    x += coordW + FB_GAP;
                }
                if (showTime) {
                    p.setTextSize(F_TIME);
                    ink(c, p, clock, x, baseline(p, clock, (int) inkBottom));
                }
            }
        });
    }

    /** 断流时顶部提示条：明确说这是最后一帧，绝不假装是实时画面。 */
    private Layer buildSignal(final String speed, final long lostSec, final boolean quad) {
        final String text = quad || "--".equals(speed)
                ? String.format(Locale.US, "信号中断 %ds · 显示最后一帧", lostSec)
                : String.format(Locale.US, "信号中断 %ds · 显示最后一帧 · %s km/h",
                lostSec, speed);
        return build((W - S_W) / 2, S_Y, S_W, S_H, new Draw() {
            @Override
            public void draw(Canvas c, Paint p, int w, int h) {
                plate(c, p, w, h, S_R, PLATE_SENTRY);
                p.setTextAlign(Paint.Align.CENTER);
                p.setTextSize(F_SIG);
                p.getTextBounds(text, 0, text.length(), bounds);
                ink(c, p, text, w / 2f, h / 2f - (bounds.top + bounds.bottom) / 2f);
            }
        });
    }

    private interface Draw {
        void draw(Canvas c, Paint p, int w, int h);
    }

    /** 半透明底板：只决定 alpha 与颜色，字由 ink() 叠在上面。 */
    private static void plate(Canvas c, Paint p, int w, int h, int radius, int color) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        c.drawRoundRect(0, 0, w, h, radius, radius, p);
    }

    /** 黄字 + 黑描边。 */
    private void ink(Canvas c, Paint p, String s, float x, float baseline) {
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(STROKE);
        p.setColor(BLACK);
        c.drawText(s, x, baseline, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(YEL);
        c.drawText(s, x, baseline, p);
    }

    /**
     * Baseline that puts the LOWEST INK of this string on {@code inkBottom}.
     *
     * getTextBounds().bottom is the only reliable source here: the 中文 glyphs
     * in "北纬/东经" sit 2-3 px lower than the digits, so a shared baseline
     * taken from font metrics leaves the two visually off by exactly that much.
     */
    private float baseline(Paint p, String s, int inkBottom) {
        p.getTextBounds(s, 0, s.length(), bounds);
        return inkBottom - bounds.bottom;
    }

    private static Layer build(int x, int y, int w, int h, Draw d) {
        Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(bm);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        d.draw(cv, p, w, h);
        int[] px = new int[w * h];
        bm.getPixels(px, 0, w, 0, 0, w, h);
        bm.recycle();
        int n = w * h;
        byte[] a = new byte[n];
        byte[] ly = new byte[n];
        byte[] lu = new byte[n];
        byte[] lv = new byte[n];
        for (int i = 0; i < n; i++) {
            int col = px[i];
            int al = col >>> 24;
            if (al == 0) continue;
            a[i] = (byte) al;
            int r = (col >> 16) & 0xff;
            int g = (col >> 8) & 0xff;
            int b = col & 0xff;
            // BT.601 limited range - the same range MediaCodec expects, so 235
            // is white and 128 is neutral chroma (what the old version used).
            ly[i] = clamp(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
            lu[i] = clamp(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
            lv[i] = clamp(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
        }
        return new Layer(x, y, w, h, a, ly, lu, lv);
    }

    private static byte clamp(int v) {
        return (byte) (v < 0 ? 0 : (v > 255 ? 255 : v));
    }

    private static final class Layer {
        final int x, y, w, h;
        final byte[] a, ly, lu, lv;

        Layer(int x, int y, int w, int h, byte[] a, byte[] ly, byte[] lu, byte[] lv) {
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
            this.a = a;
            this.ly = ly;
            this.lu = lu;
            this.lv = lv;
        }
    }

    // ---------------- compositing ----------------

    /**
     * Alpha-blend the layer into NV12.
     *
     * Luma is per pixel; chroma is 2x2 sub-sampled, so a pair of pixels is
     * averaged and written once - that is also why every layer x is even.
     */
    private static void apply(byte[] nv12, Layer l) {
        if (l == null) return;
        final int plane = W * H;
        for (int j = 0; j < l.h; j++) {
            final int row = l.y + j;
            if (row >= H) break;
            final int dst = row * W + l.x;
            final int src = j * l.w;
            for (int i = 0; i < l.w; i++) {
                final int al = l.a[src + i] & 0xff;
                if (al == 0) continue;
                final int idx = dst + i;
                if (idx >= nv12.length) break;
                final int y0 = nv12[idx] & 0xff;
                final int y1 = l.ly[src + i] & 0xff;
                nv12[idx] = (byte) (y0 + ((y1 - y0) * al) / 255);
            }
            if ((row & 1) == 0) {
                final int uvRow = plane + (row >> 1) * W + l.x;
                for (int i = 0; i + 1 < l.w; i += 2) {
                    final int a0 = l.a[src + i] & 0xff;
                    final int a1 = l.a[src + i + 1] & 0xff;
                    final int am = (a0 + a1) >> 1;
                    if (am == 0) continue;
                    final int idx = uvRow + i;
                    if (idx + 1 >= nv12.length) break;
                    final int lu = ((l.lu[src + i] & 0xff) + (l.lu[src + i + 1] & 0xff)) >> 1;
                    final int lv = ((l.lv[src + i] & 0xff) + (l.lv[src + i + 1] & 0xff)) >> 1;
                    final int u0 = nv12[idx] & 0xff;
                    final int v0 = nv12[idx + 1] & 0xff;
                    nv12[idx] = (byte) (u0 + ((lu - u0) * am) / 255);
                    nv12[idx + 1] = (byte) (v0 + ((lv - v0) * am) / 255);
                }
            }
        }
    }
}
