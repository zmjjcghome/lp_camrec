package com.shf.camrec;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

/**
 * 1.5.6: 片段预览页点卡片直接进这里全屏播放，不再跳外部播放器。
 *
 * 播放走 SAF content:// 授权（目录授权在 SafSink 里已持久化），
 * ExternalStorageProvider 给的是真实可 seek 的 fd，所以 MediaController 的
 * 进度条能拖动。录像固定 1280x720，VideoView 用 WRAP_CONTENT 居中，
 * 在 1920x960 的车机屏上左右留黑边而不拉伸变形。
 *
 * 万一某段 MP4 在本机解不了，顶栏还留了「外部打开」兜底（SafSink.playIntent），
 * 不至于点了没反应。
 */
public final class ClipPlayerActivity extends Activity {

    public static final String EXTRA_URI = "uri";
    public static final String EXTRA_NAME = "name";
    public static final String EXTRA_TITLE = "title";

    private VideoView video;
    private boolean wasPlaying;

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

        MediaController mc = new MediaController(this);
        mc.setAnchorView(video);
        video.setMediaController(mc);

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
