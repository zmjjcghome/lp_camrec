package com.shf.camrec;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 已录片段浏览窗 —— 缩略图网格，点一下在本应用内全屏播放（1.5.6）。
 *
 * 为什么不复用系统文件管理器：U 盘那段 vfat 卷只对 ExternalStorageProvider
 * (gid media_rw) 开放，第三方文件管理器进不去，用户也就没有缩略图可看。
 * 这里读的是我们已经持有的 SAF 目录授权，缩略图直接由 MediaMetadataRetriever
 * 从 document fd 解码，不解压、不复制整个文件。
 */
public final class ClipBrowserActivity extends Activity {

    private static final int COLUMNS = 3;
    private static final int GAP = 16;
    private static final int PAD = 24;

    private GridView grid;
    private TextView empty;
    private TextView head;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<SafSink.Item> items = new ArrayList<>();
    private final Map<String, long[]> meta = new HashMap<>();  // name -> {durationMs}
    private ClipAdapter adapter;
    private int thumbW = 600;
    private int thumbH = 338;

    /**
     * One worker only: each thumbnail spins up a hardware decoder, and the
     * SoC has a small fixed pool of them. Firing N decoders in parallel makes
     * MediaCodec throw "no more codecs available" and every thumb fails.
     */
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF121820);

        // ---- top bar ----
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(PAD, 16, PAD, 12);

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
                LinearLayout.LayoutParams.WRAP_CONTENT, 64));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setPadding(20, 0, 0, 0);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(titles, tlp);

        TextView t1 = new TextView(this);
        t1.setText("已录片段");
        t1.setTextColor(Color.WHITE);
        t1.setTextSize(24f);
        t1.setTypeface(Typeface.DEFAULT_BOLD);
        titles.addView(t1);

        head = new TextView(this);
        head.setTextColor(0xFF9FB2C2);
        head.setTextSize(15f);
        head.setText("正在读取…");
        titles.addView(head);

        Button refresh = new Button(this);
        refresh.setText("刷新");
        refresh.setAllCaps(false);
        refresh.setTextSize(17f);
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                reload();
            }
        });
        bar.addView(refresh, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, 64));

        root.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // ---- grid ----
        int screenW = getResources().getDisplayMetrics().widthPixels;
        thumbW = (screenW - PAD * 2 - GAP * (COLUMNS - 1)) / COLUMNS;
        thumbH = thumbW * 9 / 16;

        FrameLayout holder = new FrameLayout(this);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(holder, hlp);

        grid = new GridView(this);
        grid.setNumColumns(COLUMNS);
        grid.setHorizontalSpacing(GAP);
        grid.setVerticalSpacing(GAP + 12);
        grid.setPadding(PAD, 8, PAD, 28);
        grid.setVerticalScrollBarEnabled(false);
        grid.setClipToPadding(false);
        adapter = new ClipAdapter();
        grid.setAdapter(adapter);
        holder.addView(grid, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        empty = new TextView(this);
        empty.setTextColor(0xFF8A9BAA);
        empty.setTextSize(20f);
        empty.setGravity(Gravity.CENTER);
        empty.setText("正在读取 U 盘…");
        holder.addView(empty, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        grid.setEmptyView(empty);

        setContentView(root);
        reload();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Coming back from a player: the list itself is unchanged, but a new
        // segment may have been written while we were away.
        if (RecService.running) reload();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        worker.shutdownNow();
    }

    // ---------------- loading ----------------

    private volatile int loadToken = 0;

    private void reload() {
        final int token = ++loadToken;
        if (SafSink.treeUri(this) == null) {
            meta.clear();
            items.clear();
            adapter.notifyDataSetChanged();
            empty.setText("还没有授权 U 盘目录\n请回到主界面点「选择 U 盘目录」");
            head.setText("U 盘：未授权");
            return;
        }
        worker.execute(new Runnable() {
            @Override
            public void run() {
                final List<SafSink.Item> found = SafSink.listClips(ClipBrowserActivity.this);
                long bytes = 0;
                for (SafSink.Item it : found) bytes += it.size;
                final String summary = String.format(Locale.US,
                        "U 盘：%s　·　%d 段　·　%.2f GB",
                        SafSink.treeName(ClipBrowserActivity.this),
                        found.size(), bytes / 1073741824.0);

                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (token != loadToken) return;
                        items.clear();
                        // newest first: the one you want to see is almost
                        // always the last thing recorded.
                        for (int i = found.size() - 1; i >= 0; i--) items.add(found.get(i));
                        adapter.notifyDataSetChanged();
                        head.setText(summary);
                        if (items.isEmpty()) {
                            empty.setText("U 盘里还没有 " + RecService.CLIP_PREFIX + " 片段\n"
                                    + "点「开始录制」，满 3 分钟就会出现第一个");
                        }
                        prefetchThumbs(token);
                    }
                });
            }
        });
    }

    /** Walks the list in order so the top cards fill in first. */
    private void prefetchThumbs(final int token) {
        final List<SafSink.Item> snapshot = new ArrayList<>(items);
        worker.execute(new Runnable() {
            @Override
            public void run() {
                for (SafSink.Item it : snapshot) {
                    if (token != loadToken) return;
                    if (thumbFile(it.name).exists()) continue;
                    try {
                        grab(it);
                    } catch (Throwable ignore) {
                    }
                }
            }
        });
    }

    private File thumbFile(String clipName) {
        File dir = new File(getCacheDir(), "thumbs");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, clipName + ".jpg");
    }

    /**
     * Decoded thumbs held in RAM so scrolling never re-decodes. Capped at 12
     * entries (~10 MB at 600x338): the rolling window can hold 45 clips and
     * caching all of them would eat 36 MB for nothing.
     */
    private final Map<String, Bitmap> ram =
            new java.util.LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) {
                    return size() > 12;
                }
            };
    private boolean refreshQueued = false;

    /**
     * Coalesces the burst of "thumb ready" events into one notify. Without
     * this every decoded frame rebuilds the whole grid and the list stutters
     * for a second while prefetch is running.
     */
    private void scheduleRefresh() {
        if (refreshQueued) return;
        refreshQueued = true;
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                refreshQueued = false;
                adapter.notifyDataSetChanged();
            }
        }, 250);
    }

    /**
     * Decodes one frame + the duration straight out of the document fd.
     * ExternalStorageProvider hands back a real seekable fd for a file on disk,
     * which is exactly what MediaMetadataRetriever needs; a pipe-backed fd
     * would fail here.
     */
    private void grab(SafSink.Item it) throws Exception {
        File tf = thumbFile(it.name);
        if (tf.exists() && tf.length() > 0) {
            if (!ram.containsKey(it.name)) {
                Bitmap bm = BitmapFactory.decodeFile(tf.getAbsolutePath());
                if (bm != null) ram.put(it.name, bm);
            }
            return;
        }
        ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(it.uri, "r");
        if (pfd == null) throw new Exception("openFileDescriptor null");
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        Bitmap bmp = null;
        long dur = 0;
        try {
            mmr.setDataSource(pfd.getFileDescriptor());
            String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (d != null) dur = Long.parseLong(d);
            // 2s in: past the first GOP so we never cache a black intro frame.
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    bmp = mmr.getScaledFrameAtTime(2_000_000,
                            MediaMetadataRetriever.OPTION_CLOSEST, thumbW, thumbH);
                }
            } catch (Throwable ignore) {
            }
            if (bmp == null) {
                bmp = mmr.getFrameAtTime(2_000_000, MediaMetadataRetriever.OPTION_CLOSEST);
                if (bmp != null && (bmp.getWidth() > thumbW || bmp.getHeight() > thumbH)) {
                    bmp = Bitmap.createScaledBitmap(bmp, thumbW, thumbH, true);
                }
            }
        } finally {
            try { mmr.release(); } catch (Throwable ignore) {}
            try { pfd.close(); } catch (Throwable ignore) {}
        }
        if (bmp != null) {
            OutputStream o = new FileOutputStream(tf);
            try {
                bmp.compress(Bitmap.CompressFormat.JPEG, 82, o);
            } finally {
                try { o.close(); } catch (Throwable ignore) {}
            }
            ram.put(it.name, bmp);
            meta.put(it.name, new long[]{dur});
            scheduleRefresh();
        }
    }

    // ---------------- adapter ----------------

    private final class ClipAdapter extends BaseAdapter {

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View reuse, ViewGroup parent) {
            final SafSink.Item it = items.get(position);

            LinearLayout card = new LinearLayout(ClipBrowserActivity.this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackgroundColor(0xFF1B2530);
            card.setPadding(0, 0, 0, 10);
            card.setLayoutParams(new AbsListView.LayoutParams(
                    thumbW, ViewGroup.LayoutParams.WRAP_CONTENT));

            FrameLayout box = new FrameLayout(ClipBrowserActivity.this);
            box.setBackgroundColor(0xFF0A1017);
            card.addView(box, new LinearLayout.LayoutParams(thumbW, thumbH));

            ImageView img = new ImageView(ClipBrowserActivity.this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            box.addView(img, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));

            TextView none = new TextView(ClipBrowserActivity.this);
            none.setText("生成预览…");
            none.setTextColor(0xFF4E6072);
            none.setTextSize(14f);
            none.setGravity(Gravity.CENTER);
            box.addView(none);

            Bitmap bm = ram.get(it.name);
            if (bm == null) {
                File tf = thumbFile(it.name);
                if (tf.exists() && tf.length() > 0) {
                    bm = BitmapFactory.decodeFile(tf.getAbsolutePath());
                    if (bm != null) ram.put(it.name, bm);
                }
            }
            if (bm != null) {
                img.setImageBitmap(bm);
                none.setVisibility(View.GONE);
            } else {
                // not ready yet: make sure it is queued, the worker will call
                // scheduleRefresh() once the frame is on disk.
                worker.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            grab(it);
                        } catch (Throwable ignore) {
                        }
                    }
                });
            }

            TextView dur = new TextView(ClipBrowserActivity.this);
            dur.setTextColor(Color.WHITE);
            dur.setTextSize(13f);
            dur.setBackgroundColor(0x99000000);
            dur.setPadding(8, 2, 8, 2);
            long[] m = meta.get(it.name);
            dur.setText(m == null ? "" : fmtDur(m[0]));
            FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT);
            dlp.gravity = Gravity.RIGHT | Gravity.BOTTOM;
            dlp.setMargins(0, 0, 8, 6);
            box.addView(dur, dlp);

            TextView line1 = new TextView(ClipBrowserActivity.this);
            line1.setText(clipTime(it.name));
            line1.setTextColor(0xFFE4EDF5);
            line1.setTextSize(15f);
            line1.setTypeface(Typeface.DEFAULT_BOLD);
            line1.setPadding(10, 8, 10, 0);
            card.addView(line1);

            TextView line2 = new TextView(ClipBrowserActivity.this);
            line2.setText(String.format(Locale.US, "%.0f MB", it.size / 1048576.0));
            line2.setTextColor(0xFF8A9BAA);
            line2.setTextSize(13f);
            line2.setPadding(10, 0, 10, 0);
            card.addView(line2);

            card.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    play(it);
                }
            });
            return card;
        }
    }

    private void play(SafSink.Item it) {
        try {
            startActivity(new Intent(this, ClipPlayerActivity.class)
                    .putExtra(ClipPlayerActivity.EXTRA_URI, it.uri.toString())
                    .putExtra(ClipPlayerActivity.EXTRA_NAME, it.name)
                    .putExtra(ClipPlayerActivity.EXTRA_TITLE, clipTime(it.name)));
        } catch (Throwable t) {
            Toast.makeText(this, "打不开：" + t, Toast.LENGTH_LONG).show();
        }
    }

    /** CamRec_20261111_005500.mp4 -> 11-11 00:55 */
    private static String clipTime(String name) {
        String s = name;
        int a = s.indexOf('_');
        if (a < 0) return name;
        s = s.substring(a + 1);
        if (s.endsWith(".mp4")) s = s.substring(0, s.length() - 4);
        String[] p = s.split("_");
        if (p.length != 2 || p[0].length() != 8 || p[1].length() != 6) return name;
        return String.format(Locale.US, "%s-%s %s:%s",
                p[0].substring(4, 6), p[0].substring(6, 8),
                p[1].substring(0, 2), p[1].substring(2, 4));
    }

    private static String fmtDur(long ms) {
        if (ms <= 0) return "";
        long s = ms / 1000;
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }
}
