package com.shf.camrec;

/**
 * Motion gate for the sentry (parking) scene: decides whether anything worth
 * recording is happening in the 360 picture.
 *
 * MEASURED, NOT GUESSED
 * Two real sentry clips (CamRec_20261111_163149 / _163449, 16:31-16:37) were
 * analysed offline. Sentry mode shows a 2x2 quad view (four fisheye cameras),
 * 1280x720, 25 fps, parked. Per-quad largest-blob areas over 180 s:
 *
 *   quad      baseline p90   baseline max   event max (a car drove in)
 *   top-left       0              0               224
 *   top-right      5              7               351
 *   bottom-left    0              0                 0
 *   bottom-right   0              1               646
 *
 * So on a parked car the noise floor is essentially zero and a real car is
 * 50-90x above it. A FIXED threshold separates them cleanly - the earlier
 * "adaptive baseline" design was derived from a clip that turned out to be a
 * DRIVING scene (left/right split with an animated 3D car model), where the
 * whole frame genuinely moves. That was the wrong sample; this is the right one.
 *
 * The noise floor is still tracked, but only as an UPPER bound (night, rain and
 * heavy compression can raise it). It can never lower the fixed threshold, so
 * the detector cannot "learn away" a person standing next to the car.
 *
 * The judgement unit is the LARGEST CONNECTED BLOB per quad, not the count of
 * changed pixels: scattered noise cannot form a big blob, a person or a car
 * always does. Per-quad detection also reports WHICH camera saw the movement.
 *
 * Pure integer CV on four 80x45 grayscale thumbnails: 14.4 k px per frame at
 * 5 fps. No model, no dependency, no allocation in steady state.
 */
public final class MotionGate {

    /** Thumbnail size per quad: 640/80 = 360/45 = 8, one sample per 8x8 block. */
    private static final int GW = 80;
    private static final int GH = 45;
    private static final int NPIX = GW * GH;

    /** Quads: 0 = top-left, 1 = top-right, 2 = bottom-left, 3 = bottom-right. */
    private static final int QUADS = 4;
    static final String[] QUAD_NAME = {"左上", "右上", "左下", "右下"};

    /** Per-pixel difference threshold after mean normalisation. */
    private static final int THR = 16;
    /** EMA weight for the background model (~20 frame memory @5 fps). */
    private static final float ALPHA = 0.05f;

    /** Fixed blob-area triggers per sensitivity level (0 low, 1 mid, 2 high). */
    private static final int[] FIXED = {80, 45, 25};

    /** Frames of blob history kept per quad for the noise upper bound. */
    private static final int HIST_N = 300;
    /** The noise bound is raised only when a blob exceeds this multiple of p90. */
    private static final int NOISE_K = 4;

    /** Consecutive hit frames required to trigger. */
    private static final int HIT_FRAMES = 3;
    /** Frames at start-up that only learn and never trigger. */
    private static final int WARMUP = 30;

    /**
     * Minimum spread (max-min) a quad must show before it may be learned as
     * background. A frame that is one single value is not a picture: 0x00 comes
     * from an as yet unfilled buffer, 0x80 is the "no frame" fill. Learning
     * either makes every real frame afterwards exceed THR everywhere, and since
     * the background is only updated while the quad is quiet, it would never
     * recover. Measured on a real night frame the spread is close to the full
     * 0..255 range, so this only ever rejects fill frames.
     */
    private static final int FLAT_SPAN = 8;

    private final byte[] cur = new byte[NPIX];
    private final float[] bg = new float[NPIX];
    private final boolean[] mask = new boolean[NPIX];
    private final boolean[] seen = new boolean[NPIX];
    private final int[] stack = new int[NPIX];

    /** Per-quad bookkeeping. */
    private final boolean[] bgInit = new boolean[QUADS];
    private final int[] hist = new int[QUADS * HIST_N];
    private final int[] histCount = new int[QUADS];
    private final int[] histIdx = new int[QUADS];
    private final int[] noiseP90 = new int[QUADS];
    private final int[] lastBlobQ = new int[QUADS];
    private final int[] hitStreak = new int[QUADS];

    private int frames;
    private int lastBlob;
    private int need;
    private int hitMask;

    /** 0 = 低, 1 = 中, 2 = 高. */
    private int level = 1;
    /**
     * 1.5.0 灵敏度百分比。0 = 未设置，回落到 FIXED 三档（旧偏好兼容）。
     *
     * 映射 A = 220 * (8/220)^((S-1)/99)：S=1% 时阈值 220（最难触发），
     * S=100% 时 8（最灵敏），S=50% 恰好 42.7 —— 与原来的中档 45 实质相同，
     * 所以老用户升上来手感不变，只是可调粒度从 3 档变成 1% 一档。
     */
    private int percentNeed;

    public void setSensitivity(int lv) {
        level = lv < 0 ? 0 : (lv > 2 ? 2 : lv);
        percentNeed = 0;
    }

    public void setSensitivityPercent(int pct) {
        if (pct < 1) pct = 1;
        if (pct > 100) pct = 100;
        percentNeed = (int) Math.round(220.0 * Math.pow(8.0 / 220.0, (pct - 1) / 99.0));
    }

    /** 当前生效的固定阈值（诊断用）—— 不含噪声地板。 */
    public int sensitivityFloor() {
        return percentNeed > 0 ? percentNeed : FIXED[level];
    }

    /** Largest blob of the last decision across all quads. */
    public int lastBlobArea() {
        return lastBlob;
    }

    /** Threshold the last decision used (diagnostics). */
    public int baseline() {
        return need;
    }

    /** Bitmask of quads that were hit on the last frame (bit 0 = top-left). */
    public int hitMask() {
        return hitMask;
    }

    /** 1.5.4 诊断：某一格的 blob 面积（0=左上 1=右上 2=左下 3=右下）。 */
    public int blobOf(int q) {
        return (q < 0 || q >= QUADS) ? 0 : lastBlobQ[q];
    }

    /** 1.5.4 诊断："224/351/0/646" = 左上/右上/左下/右下。 */
    public String blobText() {
        StringBuilder sb = new StringBuilder(24);
        for (int q = 0; q < QUADS; q++) {
            if (q > 0) sb.append('/');
            sb.append(lastBlobQ[q]);
        }
        return sb.toString();
    }

    /** Human readable quad list, e.g. "右下" or "-". */
    public static String quadNames(int mask) {
        if (mask == 0) return "-";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < QUADS; i++) {
            if ((mask & (1 << i)) != 0) {
                if (sb.length() > 0) sb.append('+');
                sb.append(QUAD_NAME[i]);
            }
        }
        return sb.toString();
    }

    public boolean warmingUp() {
        return frames < WARMUP;
    }

    /** Forget everything - call when the scene changes (light switch, mode change). */
    public void reset() {
        for (int q = 0; q < QUADS; q++) {
            bgInit[q] = false;
            histCount[q] = 0;
            histIdx[q] = 0;
            noiseP90[q] = 0;
            lastBlobQ[q] = 0;
            hitStreak[q] = 0;
        }
        frames = 0;
        lastBlob = 0;
        need = 0;
        hitMask = 0;
    }

    /**
     * Feed one NV12 frame (the 1280x720 quad view).
     *
     * @return true when a motion event is judged to be happening right now.
     */
    public boolean feed(byte[] nv12, int w, int h) {
        if (nv12 == null || w < GW * 4 || h < GH * 4) return false;
        final int qw = w / 2;              // 640
        final int qh = h / 2;              // 360
        final int stepX = qw / GW;         // 8
        final int stepY = qh / GH;         // 8
        if (stepX < 1 || stepY < 1) return false;

        final int fixed = sensitivityFloor();
        int worst = 0;
        int needMax = fixed;
        int hits = 0;

        for (int q = 0; q < QUADS; q++) {
            final int ox = (q & 1) * qw;
            final int oy = (q >> 1) * qh;

            // --- 1. downsample this quad's Y plane, tracking spread as well
            long sum = 0;
            int lo = 255, hi = 0;
            for (int gy = 0; gy < GH; gy++) {
                final int rowBase = (oy + gy * stepY + (stepY >> 1)) * w + ox;
                final int o = gy * GW;
                for (int gx = 0; gx < GW; gx++) {
                    int v = nv12[rowBase + gx * stepX + (stepX >> 1)] & 0xff;
                    cur[o + gx] = (byte) v;
                    sum += v;
                    if (v < lo) lo = v;
                    if (v > hi) hi = v;
                }
            }
            final float mean = sum / (float) NPIX;

            if (!bgInit[q]) {
                // 1.4.6 ★ Never learn a fill frame as background. See FLAT_SPAN.
                // Leaving this quad uninitialised costs one frame and is the only
                // safe choice: a wrong background is permanent, a late one is not.
                if (hi - lo < FLAT_SPAN) continue;
                for (int i = 0; i < NPIX; i++) bg[i] = cur[i] & 0xff;
                bgInit[q] = true;
                continue;
            }

            // --- 2. background mean, so exposure drift cancels out
            float bgSum = 0;
            for (int i = 0; i < NPIX; i++) bgSum += bg[i];
            final float bgMean = bgSum / (float) NPIX;

            // --- 3. normalised difference -> foreground mask.
            // The background is deliberately NOT updated here: it is only
            // updated once this quad is judged quiet (step 6). Otherwise a car
            // that parks next to us would be absorbed into the background and
            // its departure would go unnoticed.
            for (int i = 0; i < NPIX; i++) {
                float c = (cur[i] & 0xff) - mean;
                float b = bg[i] - bgMean;
                mask[i] = Math.abs(c - b) > THR;
            }

            // --- 4. largest connected blob of this quad
            final int blob = maxBlob();
            lastBlobQ[q] = blob;
            if (blob > worst) worst = blob;

            // --- 5. noise upper bound: fixed threshold is the FLOOR, noise can
            // only ever raise the bar. Never lowers it, so nothing can be learned
            // away while it is still standing there.
            final int qNeed = Math.max(fixed, noiseP90[q] * NOISE_K);
            if (qNeed > needMax) needMax = qNeed;

            // --- 6. learn only while quiet: absorb noise into the background and
            // into the blob history in the same condition.
            if (blob <= qNeed) {
                for (int i = 0; i < NPIX; i++) {
                    bg[i] += ALPHA * ((cur[i] & 0xff) - bg[i]);
                }
                int base = q * HIST_N;
                hist[base + histIdx[q]] = blob;
                histIdx[q] = (histIdx[q] + 1) % HIST_N;
                if (histCount[q] < HIST_N) histCount[q]++;
            }

            // --- 7. per-quad streak
            if (frames > WARMUP && blob > qNeed) {
                hitStreak[q]++;
                if (hitStreak[q] >= HIT_FRAMES) hits |= (1 << q);
            } else {
                hitStreak[q] = 0;
            }
        }

        frames++;
        // Re-learn p90 every 20 frames (4 s @5 fps); forget stale history every
        // 10 minutes so a permanently busy scene cannot pin the bound forever.
        if ((frames & 3) == 0) {
            for (int q = 0; q < QUADS; q++) refreshP90(q);
        }
        if (frames % 3000 == 0) {
            for (int q = 0; q < QUADS; q++) {
                histCount[q] = 0;
                histIdx[q] = 0;
            }
        }

        lastBlob = worst;
        need = needMax;
        hitMask = hits;
        return hits != 0;
    }

    private int maxBlob() {
        java.util.Arrays.fill(seen, false);
        int best = 0;
        for (int start = 0; start < NPIX; start++) {
            if (!mask[start] || seen[start]) continue;
            int sp = 0;
            stack[sp++] = start;
            seen[start] = true;
            int cnt = 0;
            while (sp > 0) {
                int p = stack[--sp];
                cnt++;
                int y = p / GW;
                int x = p - y * GW;
                int q;
                if (y > 0) {
                    q = p - GW;
                    if (mask[q] && !seen[q]) { seen[q] = true; stack[sp++] = q; }
                }
                if (y < GH - 1) {
                    q = p + GW;
                    if (mask[q] && !seen[q]) { seen[q] = true; stack[sp++] = q; }
                }
                if (x > 0) {
                    q = p - 1;
                    if (mask[q] && !seen[q]) { seen[q] = true; stack[sp++] = q; }
                }
                if (x < GW - 1) {
                    q = p + 1;
                    if (mask[q] && !seen[q]) { seen[q] = true; stack[sp++] = q; }
                }
            }
            if (cnt > best) best = cnt;
        }
        return best;
    }

    /** p90 of the recent blob areas = "how big a blob does this quad produce anyway". */
    private void refreshP90(int q) {
        int n = histCount[q];
        if (n < 20) return;
        int base = q * HIST_N;
        int[] tmp = new int[n];
        System.arraycopy(hist, base, tmp, 0, n);
        java.util.Arrays.sort(tmp);
        noiseP90[q] = tmp[(int) (n * 0.90f)];
    }

    // ---------------- 1.5.0 版面校验：这是四宫格吗 ----------------

    /**
     * Is the picture really the stock 360 4-up view?
     *
     * The sentry switch only says the user *wants* sentry mode: it can flip one
     * beat before the 360 app lays out its quad (just locked the car), and it can
     * stay 1 while the camera is still showing the driving split view. The gate
     * is tuned for four 640x360 tiles, so feeding it a left/right split means
     * "always moving" and a night of pointless recording.
     *
     * A quad has a distinctly darker gutter across the exact middle in BOTH
     * directions; a split view only has one seam, and it is not at the centre.
     *
     * 1.5.3 ★ 判据改成「比例」而不是「绝对差」。
     * 原来写的是 {@code seamC < refC - 10}：10/12 是拿黄昏样片（refC≈94、
     * refR≈45）标定的，可一旦天黑或进了地库，整幅亮度打折，绝对差等比缩小
     * ——实测把真实四宫格样片压到 30% 亮度后，旧判据 5 帧全判「不是四宫格」，
     * 门控就此完全不工作（画面照样是四宫格，于是变成整夜全时录制，而且
     * 灵敏度拨到哪一档都没反应）。改成比较 seam/ref 的比值，与整体亮度无关。
     * 只用比值也不行：极暗画面里 12% 的差可能只有一个亮度单位，纯属噪声，
     * 所以再补一个 4 的绝对下限。
     */
    /** 1.5.4 诊断：上一次版面校验的四个原始均值（竖 seam/ref、横 seam/ref）。 */
    static volatile int laySeamC, layRefC, laySeamR, layRefR;
    /** 诊断行用："竖 82/118 横 21/96"。 */
    static String layoutText() {
        return "竖 " + laySeamC + "/" + layRefC + " 横 " + laySeamR + "/" + layRefR;
    }

    static boolean quadLayout(byte[] f, int w, int h) {
        if (f == null || w < 320 || h < 180) return false;
        final int cx = w / 2, cy = h / 2;
        int seamC = 255, seamR = 255;
        for (int d = -4; d <= 4; d++) {
            seamC = Math.min(seamC, colMean(f, w, h, cx + d));
            seamR = Math.min(seamR, rowMean(f, w, h, cy + d));
        }
        // The REFERENCE must be the brighter of nothing and the far side: take
        // min(), so a dark scene cannot manufacture a gutter out of thin air.
        final int refC = Math.min(colMean(f, w, h, cx - 20), colMean(f, w, h, cx + 20));
        final int refR = Math.min(rowMean(f, w, h, cy - 14), rowMean(f, w, h, cy + 14));
        laySeamC = seamC; layRefC = refC; laySeamR = seamR; layRefR = refR;
        // 实测：真四宫格 seam/ref = 0.68~0.74（竖）与 0.17~0.23（横）；
        // 行车分屏、行车 3D 画面、普通画面都在 0.88 以上。0.85 落在中间。
        return seamC * 100 <= refC * 85 && seamR * 100 <= refR * 85
                && refC - seamC >= 4 && refR - seamR >= 4;
    }

    /** Mean luma of one column, sampled every 4th row. */
    private static int colMean(byte[] f, int w, int h, int x) {
        if (x < 0 || x >= w) return 255;
        long s = 0;
        int n = 0;
        for (int y = 0; y < h; y += 4) {
            s += f[y * w + x] & 0xff;
            n++;
        }
        return (int) (s / Math.max(1, n));
    }

    /** Mean luma of one row, sampled every 4th column. */
    private static int rowMean(byte[] f, int w, int h, int y) {
        if (y < 0 || y >= h) return 255;
        long s = 0;
        int n = 0;
        for (int x = 0; x < w; x += 4) {
            s += f[y * w + x] & 0xff;
            n++;
        }
        return (int) (s / Math.max(1, n));
    }
}
