package com.shf.camrec;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 1.5.7 「显示 CAM 画面」预览窗。
 *
 * <p>数据来源有两条，切换是自动的：
 * <ul>
 *   <li>正在录制：直接复用录制进程的帧（{@link RecService#previewWanted}），
 *       不再开第二个 xp_capture，预览与录像看到的必然是同一路画面；</li>
 *   <li>没有录制：本窗口自己拉一次 xp_capture（零拷贝优先、FIFO 兜底），
 *       退出即停，不占摄像机。</li>
 * </ul>
 *
 * <p>只显示 320x180（{@link Preview} 的 4 倍下采样）5 fps 预览 —— 这个窗口的
 * 用途是「确认这个通道到底拍的是什么」，不是高清回放。顶栏的「下一个通道」
 * 就是通道切换按钮：点一下换 CAM 并立刻重开取流，画面变了就说明通道有效。
 */
public final class CamPreviewActivity extends Activity {

    /** 自拉流时 xp_capture 单次运行时长；进程退出后本窗口会自动再拉一次。 */
    private static final int PREVIEW_RUN_SEC = 3600;

    private ImageView image;
    private TextView title;
    private TextView status;
    private Button next;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final int[] px = new int[Preview.W * Preview.H];
    private final int[] ownPx = new int[Preview.W * Preview.H];
    private final Object pxLock = new Object();
    private Bitmap bmp;

    private volatile boolean alive;
    private Thread ownGrab;
    private volatile FrameSource ownSrc;
    private int cam;
    private long lastSeq;
    private long lastOwnAt;

    private final Recorder.Log logSink = new Recorder.Log() {
        @Override
        public void say(String s) {
            RecLog.write(CamPreviewActivity.this, s);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        cam = RecService.camChannel(this);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        bmp = Bitmap.createBitmap(Preview.W, Preview.H, Bitmap.Config.ARGB_8888);
        image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setImageBitmap(bmp);
        root.addView(image, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        // ---- 顶栏：返回 / 标题+状态 / 下一个通道 ----
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xCC0A1017);
        bar.setPadding(24, 10, 24, 10);

        Button back = new Button(this);
        back.setText("← 返回");
        back.setAllCaps(false);
        back.setTextSize(18f);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(back, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, 60));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = 24;
        tlp.rightMargin = 24;
        bar.addView(titles, tlp);

        title = new TextView(this);
        title.setTextColor(Color.WHITE);
        title.setTextSize(22f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(title);

        status = new TextView(this);
        status.setTextColor(0xFF9FB2C2);
        status.setTextSize(15f);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        status.setText("准备中…");
        titles.addView(status);

        next = new Button(this);
        next.setText("下一个通道");
        next.setAllCaps(false);
        next.setTextSize(16f);
        next.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchToNext();
            }
        });
        bar.addView(next, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, 60));

        root.addView(bar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP));

        // ---- 底部提示：说清「跟随录制 / 自拉流」与通道语义 ----
        TextView tip = new TextView(this);
        tip.setText("录制中会跟随录制通道；未录制时本窗口自己拉流。"
                + "通道号就是 xp_capture 的 --cam 参数（默认 1），"
                + "具体是哪个摄像头以厂商配置为准，换通道后画面变了即有效。");
        tip.setTextColor(0xCCDDE7F0);
        tip.setTextSize(15f);
        tip.setBackgroundColor(0xAA0A1017);
        tip.setPadding(24, 10, 24, 10);
        root.addView(tip, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM));

        setContentView(root);
        updateTitle();
    }

    @Override
    protected void onResume() {
        super.onResume();
        cam = RecService.camChannel(this);
        alive = true;
        lastSeq = 0;
        updateTitle();
        if (RecService.running) {
            RecService.previewWanted = true;
        } else {
            startOwnGrab();
        }
        poll();
    }

    @Override
    protected void onPause() {
        super.onPause();
        alive = false;
        ui.removeCallbacksAndMessages(null);
        RecService.previewWanted = false;
        stopOwnGrab();
    }

    // ---------------- 跟随录制 / 自拉流 ----------------

    /**
     * 每 200 ms 一拍的看门逻辑：录制在跑就抄录制进程发布的那帧（零拷贝，无额外
     * 进程）；录制没跑就确保自拉流线程在跑。这样「先开预览、再点录制」也不会断档。
     */
    private void poll() {
        if (!alive) return;
        if (!RecService.running) {
            if (ownGrab == null) startOwnGrab();
        } else {
            if (ownGrab != null) stopOwnGrab();
            RecService.previewWanted = true;
            long[] seq = new long[1];
            if (RecService.copyPreview(px, seq)) {
                if (seq[0] != lastSeq) {
                    lastSeq = seq[0];
                    draw();
                    setStatus("跟随录制取流 · CAM " + cam
                            + "（" + RecService.camName(cam) + "）", false);
                }
            } else if (lastSeq == 0) {
                setStatus("等待画面…（CAM " + cam + "）", false);
            }
        }
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                poll();
            }
        }, Preview.INTERVAL_MS);
    }

    /** 自拉流：零拷贝优先，FIFO 兜底；只在本窗口没有录制可跟随时使用。 */
    private void startOwnGrab() {
        stopOwnGrab();
        final int channel = cam;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                FrameSource s = null;
                try {
                    s = ZeroCopyCapture.start(CamPreviewActivity.this, channel, 15,
                            PREVIEW_RUN_SEC, logSink);
                } catch (Throwable t0) {
                    logSink.say("[PREVIEW] 通道 " + channel + " 零拷贝失败: " + t0
                            + "，回退 FIFO");
                    try {
                        s = Capture.start(CamPreviewActivity.this, channel, 15,
                                PREVIEW_RUN_SEC, logSink);
                    } catch (Throwable t1) {
                        logSink.say("[PREVIEW] 通道 " + channel + " 打不开: " + t1);
                        setStatus("打不开 CAM " + channel + "：" + t1, true);
                        return;
                    }
                }
                if (!alive) {
                    s.stop();
                    return;
                }
                ownSrc = s;
                logSink.say("[PREVIEW] 本机取流已连接 cam=" + channel
                        + (s.isCompact() ? "（零拷贝）" : "（FIFO）"));
                setStatus("本机取流 · CAM " + channel
                        + "（" + RecService.camName(channel) + "）", false);
                try {
                    while (alive && !s.isDead()) {
                        byte[] f = s.nextFrame(400);
                        if (f == null) continue;
                        long now = System.currentTimeMillis();
                        if (now - lastOwnAt >= Preview.INTERVAL_MS) {
                            lastOwnAt = now;
                            Preview.toArgb(f, s.isCompact()
                                    ? Recorder.DST_W : Recorder.SRC_W, ownPx);
                            synchronized (pxLock) {
                                System.arraycopy(ownPx, 0, px, 0, px.length);
                            }
                            draw();
                        }
                        s.recycle(f);
                    }
                } finally {
                    s.stop();
                    ownSrc = null;
                }
            }
        }, "preview-grab");
        t.setDaemon(true);
        ownGrab = t;
        t.start();
    }

    private void stopOwnGrab() {
        Thread t = ownGrab;
        ownGrab = null;
        FrameSource s = ownSrc;
        ownSrc = null;
        if (s != null) {
            try {
                s.stop();
            } catch (Throwable ignore) {
            }
        }
        if (t != null) t.interrupt();
    }

    // ---------------- 通道切换 / 画面 ----------------

    private void switchToNext() {
        int id = RecService.nextCam(RecService.camChannel(this));
        getSharedPreferences(RecService.PREF, MODE_PRIVATE).edit()
                .putInt(RecService.PREF_CAM, id).apply();
        logSink.say("[CAM] 预览窗切到通道 " + id + "（" + RecService.camName(id) + "）");
        if (RecService.running) {
            startService(new Intent(CamPreviewActivity.this, RecService.class)
                    .setAction(RecService.ACTION_CAM));
        }
        cam = id;
        lastSeq = 0;
        updateTitle();
        bmp.eraseColor(Color.BLACK);
        draw();
        stopOwnGrab();
        setStatus("切换到 CAM " + cam + "…", false);
        if (!RecService.running) startOwnGrab();
    }

    private void updateTitle() {
        if (title != null) {
            title.setText("CAM 画面 · 通道 " + cam + "（" + RecService.camName(cam) + "）");
        }
    }

    private void draw() {
        // 自拉流线程不能直接碰 View：统一 post 到 UI 线程，并先摘掉排队中的
        // 上一张，避免 5 fps 的帧把消息队列堆起来。
        ui.removeCallbacks(drawTask);
        ui.post(drawTask);
    }

    private final Runnable drawTask = new Runnable() {
        @Override
        public void run() {
            if (!alive) return;
            synchronized (pxLock) {
                bmp.setPixels(px, 0, Preview.W, 0, 0, Preview.W, Preview.H);
            }
            image.setImageBitmap(bmp);
        }
    };

    private void setStatus(final String text, final boolean err) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (!alive || status == null) return;
                status.setText(text);
                status.setTextColor(err ? 0xFFF07A5A : 0xFF9FB2C2);
            }
        });
    }
}
