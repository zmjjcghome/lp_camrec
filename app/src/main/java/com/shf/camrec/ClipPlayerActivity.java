package com.shf.camrec;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import java.util.Locale;

/**
 * 1.5.6: 片段预览页点卡片直接进这里全屏播放，不再跳外部播放器。
 *
 * 播放走 SAF content:// 授权（目录授权在 SafSink 里已持久化），
 * ExternalStorageProvider 给的是真实可 seek 的 fd，所以 MediaController 的
 * 进度条能拖动。录像固定 1280x720，VideoView 用 WRAP_CONTENT 居中，
 * 在 1920x960 的车机屏上左右留黑边而不拉伸变形。
 *
 * 1.5.7: 屏幕上左右扫动即可快进/快退（一次扫满屏 = 整段时长），拖动时画面
 * 先定住、松手才 seek，屏幕中央有大字进度提示；单击画面则是显示/隐藏控制条。
 * 顶栏手势层之下的整块区域都吃触摸，黑边上扫动同样有效。
 *
 * 万一某段 MP4 在本机解不了，顶栏还留了「外部打开」兜底（SafSink.playIntent），
 * 不至于点了没反应。
 */
public final class ClipPlayerActivity extends Activity {

    public static final String EXTRA_URI = "uri";
    public static final String EXTRA_NAME = "name";
    public static final String EXTRA_TITLE = "title";

    private VideoView video;
    private MediaController controller;
    private boolean wasPlaying;

    /** 扫动/单击手势层上的大字提示（车机上瞄一眼就要能看清）。 */
    private TextView hint;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private int touchSlop;

    /** 一次扫动的起点：按下那一刻的位置、总时长与手势层宽度。 */
    private float downX;
    private int dragStartMs;
    private int dragTotalMs;
    private int dragWidth;
    private boolean dragging;
    private boolean resumeAfterDrag;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        String us = getIntent().getStringExtra(EXTRA_URI);
        if (us == null || us.isEmpty()) {
            Toast.makeText(this, "缺少片段地址", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        final Uri uri = Uri.parse(us);
        final String name = getIntent().getStringExtra(EXTRA_NAME);
        String t = getIntent().getStringExtra(EXTRA_TITLE);
        if (t == null || t.isEmpty()) t = name == null ? "片段预览" : name;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        video = new VideoView(this);
        root.addView(video, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        // 1.5.7 手势提示：扫动时显示「快进 +00:32　01:05 / 03:00」。
        hint = new TextView(this);
        hint.setTextColor(Color.WHITE);
        hint.setTextSize(30f);
        hint.setTypeface(Typeface.DEFAULT_BOLD);
        hint.setGravity(Gravity.CENTER);
        hint.setSingleLine(true);
        GradientDrawable hintBg = new GradientDrawable();
        hintBg.setColor(0xCC000000);
        hintBg.setCornerRadius(18);
        hint.setBackground(hintBg);
        hint.setPadding(40, 18, 40, 18);
        hint.setVisibility(View.GONE);
        root.addView(hint, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        // ---- 手势层：整屏左右扫动做快进/快退，单击显示/隐藏控制条 ----
        // 加在顶栏之前：顶栏（返回 / 外部打开）压在它上面，按钮照常点；
        // 其余区域（1280 宽的画面 + 左右黑边）都归这一层，顶栏下面随便扫。
        View gesture = new View(this);
        gesture.setClickable(true);
        gesture.setOnTouchListener(swipeSeek);
        root.addView(gesture, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        // ---- 顶栏：返回 / 标题 / 外部打开兜底 ----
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

        TextView title = new TextView(this);
        title.setText(name == null ? t : t + "  ·  " + name);
        title.setTextColor(Color.WHITE);
        title.setTextSize(20f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = 24;
        tlp.rightMargin = 24;
        bar.addView(title, tlp);

        Button ext = new Button(this);
        ext.setText("外部打开");
        ext.setAllCaps(false);
        ext.setTextSize(16f);
        ext.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(SafSink.playIntent(uri));
                } catch (Throwable e) {
                    Toast.makeText(ClipPlayerActivity.this,
                            "没有可用的外部播放器：" + e, Toast.LENGTH_LONG).show();
                }
            }
        });
        bar.addView(ext, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, 60));

        root.addView(bar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP));

        setContentView(root);

        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();

        controller = new MediaController(this);
        controller.setAnchorView(video);
        video.setMediaController(controller);

        video.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override
            public boolean onError(MediaPlayer mp, int what, int extra) {
                Toast.makeText(ClipPlayerActivity.this,
                        "这段视频无法在本机播放（错误 " + what + "/" + extra
                                + "），可点右上「外部打开」",
                        Toast.LENGTH_LONG).show();
                return true;
            }
        });
        video.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override
            public void onCompletion(MediaPlayer mp) {
                // 播完回到开头并暂停，再点播放就是重播，而不是自动从头再播一次。
                video.seekTo(0);
                video.pause();
            }
        });
        video.setVideoURI(uri);
        video.requestFocus();
        video.start();

        // 首次进来给一句用法提示，省得用户以为只能点进度条。
        tip("屏幕上左右扫动即可快进 / 快退", 2600);
    }

    // ---------------- 扫动快进 / 快退（1.5.7） ----------------

    /**
     * 一次扫动换算成整段时长：屏幕上从左扫到右（或反过来）就等于拖到片尾/片头，
     * 小幅扫动就是按比例的小跳 —— 3 分钟一段的片段，扫 200 像素约 19 秒。
     *
     * 拖动过程中先把画面定住（原来边播边 seek，车机上的软解每次 seek 都卡一下），
     * 松手才真正 seek 一次，然后再按原状态恢复播放。
     */
    private final View.OnTouchListener swipeSeek = new View.OnTouchListener() {
        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getX();
                    dragging = false;
                    resumeAfterDrag = false;
                    dragStartMs = Math.max(0, video.getCurrentPosition());
                    dragTotalMs = video.getDuration();
                    if (dragTotalMs <= 0) dragTotalMs = 0;
                    dragWidth = v.getWidth();
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getX() - downX;
                    if (!dragging) {
                        // 没越过 touchSlop 之前不算扫动，免得手抖就跳进度。
                        if (Math.abs(dx) < touchSlop || dragWidth <= 0) return true;
                        dragging = true;
                        resumeAfterDrag = video.isPlaying();
                        if (resumeAfterDrag) video.pause();
                    }
                    tip(seekText(targetFor(dx)), 0);
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    if (dragging) {
                        dragging = false;
                        int target = targetFor(e.getX() - downX);
                        video.seekTo(target);
                        if (resumeAfterDrag) video.start();
                        resumeAfterDrag = false;
                        tip(seekText(target), 900);
                    } else {
                        // 单击：显示/隐藏控制条，和普通播放器的手感一致。
                        toggleController();
                    }
                    return true;
                }
                case MotionEvent.ACTION_CANCEL: {
                    if (dragging) {
                        dragging = false;
                        if (resumeAfterDrag) video.start();
                        resumeAfterDrag = false;
                    }
                    hideTipLater(600);
                    return true;
                }
                default:
                    return false;
            }
        }
    };

    /** dx 像素 -> 目标播放位置（毫秒），按手势层宽度线性换算并夹在 0..总时长。 */
    private int targetFor(float dx) {
        if (dragTotalMs <= 0) return dragStartMs;
        long delta = (long) (dx * (double) dragTotalMs / Math.max(1, dragWidth));
        long t = dragStartMs + delta;
        if (t < 0) t = 0;
        if (t > dragTotalMs) t = dragTotalMs;
        return (int) t;
    }

    /** 「快进 +00:32　01:05 / 03:00」——增量、目标位置、总时长一眼看全。 */
    private String seekText(int target) {
        int delta = target - dragStartMs;
        StringBuilder sb = new StringBuilder(48);
        sb.append(delta >= 0 ? "快进 +" : "快退 -").append(clock(Math.abs(delta)));
        sb.append("　").append(clock(target));
        if (dragTotalMs > 0) sb.append(" / ").append(clock(dragTotalMs));
        return sb.toString();
    }

    private static String clock(int ms) {
        if (ms < 0) ms = 0;
        int s = ms / 1000;
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private void toggleController() {
        if (controller == null) return;
        if (controller.isShowing()) controller.hide();
        else controller.show();
    }

    private final Runnable hideTip = new Runnable() {
        @Override
        public void run() {
            if (hint != null) hint.setVisibility(View.GONE);
        }
    };

    /** showMs <= 0 表示先留着不自动消失（拖动过程中由后续 tip 自己刷新）。 */
    private void tip(String text, long showMs) {
        if (hint == null) return;
        hint.setText(text);
        hint.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideTip);
        if (showMs > 0) ui.postDelayed(hideTip, showMs);
    }

    private void hideTipLater(long delayMs) {
        ui.removeCallbacks(hideTip);
        ui.postDelayed(hideTip, delayMs);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (video != null) {
            wasPlaying = video.isPlaying();
            video.pause();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (video != null && wasPlaying) {
            wasPlaying = false;
            video.start();
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        if (video != null) {
            // 极快退出时 MediaPlayer 可能还在 preparing，stopPlayback 会抛
            // IllegalStateException；这里吞掉即可，Surface 销毁本身会释放解码器。
            try {
                video.stopPlayback();
            } catch (Throwable ignore) {
            }
        }
        super.onDestroy();
    }
}
