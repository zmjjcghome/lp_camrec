package com.shf.camrec;

/**
 * 1.5.7: CAM 画面预览用的小工具。
 *
 * xp_capture 吐的是 UYVY422 打包帧，活动画面永远在左上角 1280x720（DVD 行宽
 * 由通道决定，比如 1920x1300 就是 3840 字节/行）。预览只做 4 倍下采样到
 * 320x180：57,600 次换算比 921,600 次便宜一个数量级，ImageView 再交给 GPU
 * 放大，车机屏上看着没有区别。
 */
final class Preview {

    static final int W = 320;
    static final int H = 180;
    /** 预览刷新间隔：5 fps 够看画面、够看出通道对不对，也不烧 CPU。 */
    static final long INTERVAL_MS = 200L;

    private Preview() {
    }

    /**
     * UYVY 顶部 1280x720 活动区 -> 320x180 ARGB（BT.601 limited range）。
     *
     * @param srcW 帧的行宽（像素）：零拷贝路径是 {@link Recorder#DST_W}（已裁好），
     *             FIFO 路径是 {@link Recorder#SRC_W}
     * @param out  长度必须是 {@link #W} * {@link #H}
     */
    static void toArgb(byte[] src, int srcW, int[] out) {
        final int rowBytes = srcW * 2;
        final int stepX = Recorder.DST_W / W;      // 4
        final int stepY = Recorder.DST_H / H;      // 4
        int d = 0;
        for (int y = 0; y < H; y++) {
            int s = y * stepY * rowBytes;
            for (int x = 0; x < W; x++) {
                // stepX 是偶数，所以取样点一定落在 UYVY 的像素对起点上。
                int si = s + x * stepX * 2;
                int u = src[si] & 0xFF;
                int luma = src[si + 1] & 0xFF;
                int v = src[si + 2] & 0xFF;

                int yy = luma - 16;
                if (yy < 0) yy = 0;
                int uu = u - 128;
                int vv = v - 128;
                int r = (298 * yy + 409 * vv + 128) >> 8;
                int g = (298 * yy - 100 * uu - 208 * vv + 128) >> 8;
                int b = (298 * yy + 516 * uu + 128) >> 8;
                out[d++] = 0xFF000000 | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
            }
        }
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
