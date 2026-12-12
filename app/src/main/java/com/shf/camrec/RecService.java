package com.shf.camrec;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground recorder: pulls cam1 through a FIFO, encodes 720p H.264, cuts a
 * new MP4 every SEG_MS, ships each finished segment to the USB stick and keeps
 * only the newest N clips there (rolling overwrite, N = getMaxKeep(), default 20).
 *
 * v1.3.0: every frame carries a live speed / clock OSD, and a stalled stream
 * produces explicit NO SIGNAL frames instead of silently freezing the MP4.
 * That is what makes the ~60 km/h cut-out readable straight off the recording.
 *
 * Everything heavy runs on the worker / uploader threads. The service callbacks
 * never block, so stopping cannot ANR.
 */
public final class RecService extends Service implements Recorder.Log {

    public static final String ACTION_START = "com.shf.camrec.START";
    public static final String ACTION_STOP = "com.shf.camrec.STOP";
    /** 1.5.7: 录制中切换 CAM 通道（改完 pref 再发这个，服务会重开取流并另起一段）。 */
    public static final String ACTION_CAM = "com.shf.camrec.CAM";

    /** 3 minutes per clip. */
    public static final long SEG_MS = 3 * 60 * 1000L;
    /**
     * 1.5.5: 最大循环段数从硬编码 45 改为界面可输入，默认 20 段。
     * 3 分钟一段，20 段 ≈ 1 小时 ≈ 2.2 GB（按 5 Mbps 估算）。
     */
    public static final int DEFAULT_MAX_KEEP = 20;
    /** 输入框允许的段数范围。 */
    static final int MIN_MAX_KEEP = 1;
    static final int MAX_MAX_KEEP = 999;
    /** 持久化键：最大循环段数（写入后立即生效，无需重启录制）。 */
    static final String PREF_MAX_KEEP = "max_keep";
    /** Each xp_capture run is capped; on exit the worker simply reconnects. */
    private static final int CAPTURE_RUN_SEC = 6 * 3600;
    /** No complete frame within this long => the upstream stopped feeding cam1. */
    private static final long FRAME_WAIT_MS = 200;
    /** Frames that are byte-identical for this long while moving => frozen placeholder. */
    private static final int STILL_FRAMES = 60;
    /** Sampling stride over the Y plane for the cheap "is this frame new?" hash. */
    private static final int HASH_STRIDE = 1021;

    private static final int BITRATE = 5_000_000;
    /**
     * Capture / encode rate. 15 fps is still smooth enough for dashcam
     * evidence and cuts the FIFO copy + YUV conversion + encoder load by 25%
     * versus 20 fps. cam1 is shared with the stock 360 view, and that view is
     * latency-sensitive when a turn signal opens the blind-spot camera; leaving
     * headroom there matters more than the last 5 frames per second.
     */
    private static final int FPS_HINT = 15;

    // ---------------- 1.5.7 CAM 通道（可切换） ----------------

    /**
     * xp_capture 的 {@code --cam <id>} 参数。原先这里写死 1（本机 360 画面的通道），
     * 但 xp_capture 本身支持 0..N（帮助里写的是 0:Front 1:Right 2:Rear 3:Left，
     * 具体映射取决于车机厂商的 QCARCAM 配置），所以改成可配置：默认仍是 1，
     * 界面卡 10 可以在 0→1→2→3 之间切换，长按可以输入 0..15 的自定义值。
     */
    static final String PREF_CAM = "cam_channel";
    static final int CAM_DEFAULT = 1;
    static final int CAM_MIN = 0;
    static final int CAM_MAX = 15;
    /** 顺序切换时走的候选（xp_capture --all 的默认 4 路）。 */
    private static final int[] CAM_CYCLE = {0, 1, 2, 3};

    /** 当前通道；越界或没存过一律回落到默认 1。 */
    static int camChannel(Context c) {
        int v = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getInt(PREF_CAM, CAM_DEFAULT);
        return v < CAM_MIN || v > CAM_MAX ? CAM_DEFAULT : v;
    }

    /** 通道的显示名（仅按 xp_capture 的默认约定标注，实际以画面为准）。 */
    static String camName(int id) {
        switch (id) {
            case 0:
                return "前";
            case 1:
                return "右";
            case 2:
                return "后";
            case 3:
                return "左";
            default:
                return "自定义";
        }
    }

    /** 下一个候选通道：0→1→2→3→0；自定义值(≥4) 回到 0。 */
    static int nextCam(int id) {
        for (int i = 0; i < CAM_CYCLE.length; i++) {
            if (CAM_CYCLE[i] == id) return CAM_CYCLE[(i + 1) % CAM_CYCLE.length];
        }
        return CAM_CYCLE[0];
    }

    private static final int NOTIF_ID = 0x360;
    private static final String CHANNEL = "camrec";
    /** Only clips with this prefix are ever considered for rolling overwrite. */
    static final String CLIP_PREFIX = "CamRec_";

    // ---------------- 1.4.0 event gating ----------------

    /** ACTIVE = 行车/活跃，全时录；IDLE = 静止待机，只留 pre-roll；EVENT = 有人/车靠近。 */
    static final int ST_ACTIVE = 0;
    static final int ST_IDLE = 1;
    static final int ST_EVENT = 2;

    /** IDLE 段长：30 秒滚动，留 2 段 => 30～60 秒 pre-roll（用户要求"往前 30 秒"）。 */
    static final long PRE_SEG_MS = 30_000L;
    /** 事件片段段长。 */
    static final long EVENT_SEG_MS = 60_000L;
    /** files/pre 里保留的段数。 */
    static final int PRE_KEEP = 2;
    /** 事件片段前缀 —— 永不参与自动覆盖，只能人工删除。 */
    static final String EVENT_PREFIX = "CamRec_E_";
    /** 内部 pre-roll 段前缀，这类从不直接上 U 盘。 */
    static final String PRE_PREFIX = "pre_";
    /** 画面安静多久进入待机（红灯停车 20 秒不会误切）。 */
    static final long QUIET_MS = 30_000L;
    /** 事件结束后多久无动作算结束。 */
    static final long EVENT_TAIL_MS = 10_000L;
    /**
     * Hard cap on one event. The background model freezes while a blob is
     * present, so a car that parks right next to us and never moves would
     * otherwise keep the event open forever. After this we re-learn the scene.
     */
    static final long EVENT_MAX_MS = 5 * 60 * 1000L;
    /** 取流正常时每 200 ms 判一次（5 fps），不逐帧跑检测。 */
    static final long GATE_INTERVAL_MS = 200L;
    /** Event clips are protected; past this total we only warn, never delete. */
    static final long EVENT_QUOTA_BYTES = 20L * 1024 * 1024 * 1024;
    /**
     * 1.4.6 - how long ACTIVE may report motion without a single quiet frame
     * before the background is forced to re-learn.
     *
     * The background only updates while a quad is quiet, which is what stops a
     * parked car from being absorbed into it. The flip side is a deadlock: once
     * the background is wrong (360 switched layout, a fill frame slipped through,
     * exposure jumped) nothing is ever quiet again and it can never correct
     * itself. 60 s is long enough that a genuinely busy scene is left alone, and
     * short enough that a layout switch self-heals instead of silently disabling
     * the gate for the whole night.
     */
    static final long STUCK_MS = 60_000L;

    static volatile boolean running;
    static volatile String phase = "空闲";
    static volatile long segmentStartMs;
    static volatile int savedCount;
    static volatile long lastBytes;
    static volatile String lastError;
    /** Live capture health, mirrored into the UI and the notification. */
    static volatile boolean signalOk;
    static volatile long lostSinceMs;
    static volatile long frameCount;

    /** Current gate state, for the UI and the notification. */
    static volatile int gateState = ST_ACTIVE;
    /** Number of protected event clips written this session. */
    static volatile int eventCount;
    /** Blob area / learned baseline of the last gate decision (diagnostics). */
    static volatile int gateBlob;
    static volatile int gateBaseline;
    /** 1.5.4 四格 blob 文本，如 "224/351/0/646"（左上/右上/左下/右下）。 */
    static volatile String gateBlobs = "-";
    static volatile long lastEventMs;
    /** 0 = 低, 1 = 中, 2 = 高. */
    static volatile int sensitivity = 50;
    /**
     * 1.5.0: the picture is really the 4-up sentry view (see MotionGate.quadLayout).
     * 哨兵开关 = 意图，这个 = 事实。门控只在事实成立时跑。
     */
    static volatile boolean quadOk;
    /** Set by the UI so a sensitivity change takes effect without restarting. */
    static volatile boolean sensDirty;
    /** Master switch: off = plain continuous recording (1.3.x behaviour). */
    static volatile boolean gateEnabled = true;

    static final String PREF = "camrec";
    static final String PREF_SENS = "sensitivity";
    /** 1.5.0 灵敏度已改成 1–100%；这个标记确保旧值只迁移一次。 */
    static final String PREF_SENS_V2 = "sensitivity_v2";
    static final String PREF_GATE = "gate_enabled";

    private volatile FrameSource cap;

    /** 1.5.7 通道切换请求：UI 发 ACTION_CAM 置位，worker 在自己线程里执行。 */
    static volatile boolean camSwitchPending;

    // ---- 1.5.7 预览共享帧：只有预览窗打开时才发布，平时不花 CPU ----

    /** 预览窗是否在等画面（{@link CamPreviewActivity} 置位）。 */
    static volatile boolean previewWanted;
    private static final Object PREVIEW_LOCK = new Object();
    /** 写入用（worker 线程独占）。 */
    private static final int[] previewPixels = new int[Preview.W * Preview.H];
    /** 读取用（双缓冲，预览窗不会读到半帧）。 */
    private static final int[] previewFront = new int[Preview.W * Preview.H];
    private static volatile long previewSeq;

    /** 预览窗拉当前帧；false = 还没有帧（刚开始录 / 没画面）。 */
    static boolean copyPreview(int[] dst, long[] seqOut) {
        synchronized (PREVIEW_LOCK) {
            if (previewSeq == 0) return false;
            System.arraycopy(previewFront, 0, dst, 0,
                    Math.min(dst.length, previewFront.length));
            if (seqOut != null && seqOut.length > 0) seqOut[0] = previewSeq;
            return true;
        }
    }

    /** 换通道 / 停止录制时清掉旧画面，免得预览窗一直显示上一路。 */
    static void clearPreview() {
        synchronized (PREVIEW_LOCK) {
            previewSeq = 0;
            Arrays.fill(previewFront, 0xFF101010);
        }
    }

    /** Try xp_capture --socket first; FIFO is the safety net. */
    private static final boolean ZERO_COPY = true;
    private static volatile boolean zeroCopyDisabled;
    private static int zeroCopyFailures;
    private Worker worker;
    private PowerManager.WakeLock wake;
    private final ExecutorService uploader = Executors.newSingleThreadExecutor();
    /** Scene-adaptive motion detector for the parking / sentry scene. */
    private final MotionGate gate = new MotionGate();

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // 1.6.0：服务在后台跑时也持续采样 CPU / 内存，超阈值照样写日志。
        // 1.6.1：读不到 /proc/stat 时由 SystemStats 自动降级为本应用 CPU。
        SystemStats.start(this);
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, getString(R.string.app_name),
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ch.enableVibration(false);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(a)) {
            requestStop();
            return START_NOT_STICKY;
        }
        if (ACTION_CAM.equals(a)) {
            // 通道只是换了个 xp_capture --cam 参数：录制中就把取流关掉，
            // 让 worker 用新通道重连，并且另起一段，避免一个 MP4 里混两个相机。
            int cam = camChannel(this);
            say("[CAM] 通道切换为 " + cam + "（" + camName(cam) + "）"
                    + (running ? "，重开取流并另起一段" : "，将在下次开始时生效"));
            if (!running) {
                stopSelf();
                return START_NOT_STICKY;
            }
            camSwitchPending = true;
            return START_NOT_STICKY;
        }
        startForeground(NOTIF_ID, buildNotification(getString(R.string.app_name), "准备中…"));
        if (!running) startRecording();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        camSwitchPending = false;
        previewWanted = false;
        clearPreview();
        closeCapture();
        releaseWake();
        // The worker's finally block owns the SpeedSource reference; releasing
        // here too would double-decrement a reference held by a live Activity.
        super.onDestroy();
    }

    // ---------------- control ----------------

    private void startRecording() {
        if (running) return;
        if (SafSink.treeUri(this) == null) {
            lastError = "未授权 U 盘目录";
            phase = lastError;
            stopSelf();
            return;
        }
        running = true;
        camSwitchPending = false;
        lastError = null;
        savedCount = 0;
        frameCount = 0;
        signalOk = false;
        lostSinceMs = 0;
        phase = "启动中";
        // 1.4.0 gate settings, read once per recording session.
        gateEnabled = getSharedPreferences(PREF, MODE_PRIVATE).getBoolean(PREF_GATE, true);
        sensitivity = loadSensitivity(this);
        gate.setSensitivityPercent(sensitivity);
        OsdPrefs.load(this);
        gate.reset();
        quadOk = false;
        gateState = ST_ACTIVE;
        eventCount = 0;
        // 1.4.1: the gate is driven by the head unit's own sentry switch, not by
        // guessing from pixels. Reading Settings.Global needs no permission.
        SentrySource.register(this, this);
        say("哨兵：" + SentrySource.name() + "  " + SentrySource.raw());
        say("CAM 通道=" + camChannel(this) + "（" + camName(camChannel(this)) + "）");
        SpeedSource.acquire(this);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "camrec:rec");
            wake.setReferenceCounted(false);
            wake.acquire(12 * 60 * 60 * 1000L);
        }
        worker = new Worker();
        worker.start();
    }

    /** Returns immediately; the worker tears itself down and stops the service. */
    private void requestStop() {
        if (!running && worker == null) {
            stopSelf();
            return;
        }
        running = false;
        phase = "正在停止…";
        closeCapture();
    }

    private void closeCapture() {
        FrameSource c = cap;
        cap = null;
        if (c != null) {
            try { c.stop(); } catch (Throwable ignore) {}
        }
    }

    /**
     * Zero-copy first, FIFO fallback. The socket path is the one that keeps
     * xp_capture's FIFO from blocking; the legacy FIFO is kept as a safety net
     * for a vendor protocol change, missing NDK lib or ION mmap failure.
     */
    private FrameSource openCapture() throws Exception {
        final int cam = camChannel(this);
        if (ZERO_COPY && !zeroCopyDisabled) {
            try {
                FrameSource z = ZeroCopyCapture.start(RecService.this, cam, FPS_HINT,
                        CAPTURE_RUN_SEC, RecService.this);
                zeroCopyFailures = 0;
                return z;
            } catch (Throwable t) {
                zeroCopyFailures++;
                say("零拷贝取流失败（CAM " + cam + "，" + t + "），回退 FIFO");
                if (zeroCopyFailures >= 3) {
                    zeroCopyDisabled = true;
                    say("零拷贝模式连续失败，已禁用；本次及后续使用 FIFO");
                }
                // Give a rejected socket-mode process a moment to release cam1
                // before the FIFO process opens the same camera.
                try { Thread.sleep(200); } catch (InterruptedException ignore) { }
            }
        }
        return Capture.start(RecService.this, cam, FPS_HINT,
                CAPTURE_RUN_SEC, RecService.this);
    }

    private void releaseWake() {
        if (wake != null && wake.isHeld()) {
            try { wake.release(); } catch (Throwable ignore) {}
        }
        wake = null;
    }

    // ---------------- worker ----------------

    private final class Worker extends Thread {
        Worker() {
            super("rec-worker");
        }

        @Override
        public void run() {
            Encoder enc = null;
            byte[] nv12 = new byte[Recorder.NV12_SIZE];
            // pristine bottom image, before any OSD is composited onto nv12.
            // 1.4.5: `clean` only ever holds a frame that a LATER frame confirmed
            // as genuine - see the promote/swap in the loop below.
            byte[] clean = new byte[Recorder.NV12_SIZE];
            boolean haveClean = false;
            /** Most recent frame that looked new, not yet confirmed by its successor. */
            byte[] pending = new byte[Recorder.NV12_SIZE];
            boolean havePending = false;
            /** Frames this segment painted from `clean` because the stream was held. */
            long fallbackFrames = 0;
            Osd osd = new Osd();
            // 1.5.2: 烧进画面的时间必须带年月日，只有时分秒的片子拿不出证据。
            SimpleDateFormat clockFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            long t0 = SystemClock.elapsedRealtimeNanos() / 1000L;
            long segStart = System.currentTimeMillis();
            long switchAt = segStart + segLenFor(ST_ACTIVE);
            long lastNotify = 0;
            /** 1.5.7 最近一次把帧塞给预览窗的时间（5 fps 就够）。 */
            long lastPreviewAt = 0;
            boolean everSignal = false;
            long lastHash = Long.MIN_VALUE;
            int stillFrames = 0;
            String clock = clockFmt.format(new Date());
            long lastClockSec = System.currentTimeMillis() / 1000;
            // --- 1.4.0 gate bookkeeping
            long lastGateAt = 0;
            long lastGateLog = 0;
            /** 1.5.0 版面校验：节流时间戳 + 连续确认计数。 */
            long lastLayoutAt = 0;
            int layoutStreak = 0;
            long quietSinceMs = 0;
            long eventLastHitMs = 0;
            /** 1.4.6: start of the current unbroken run of motion, for STUCK_MS. */
            long hitSinceMs = 0;
            long eventStartMs = 0;
            gateState = ST_ACTIVE;

            try {
                enc = new Encoder(BITRATE, FPS_HINT);
                say("编码器 " + enc.codecName());

                enc.openSegment(newSegmentFile(segStart));
                segmentStartMs = segStart;
                phase = "录制中";
                notifyStatus();

                while (running) {
                    // 1.5.7 通道切换：先把当前取流关掉、另起一段，再按新 --cam 重连。
                    if (camSwitchPending) {
                        camSwitchPending = false;
                        long camAt = System.currentTimeMillis();
                        closeCapture();
                        clearPreview();
                        enc.requestSwitch(newSegmentFile(camAt));
                        segStart = camAt;
                        switchAt = camAt + segLenFor(gateState);
                        segmentStartMs = camAt;
                        int cam = camChannel(RecService.this);
                        say("[CAM] 已切到通道 " + cam + "（" + camName(cam) + "），另起一段录制");
                    }
                    if (cap == null) {
                        try {
                            cap = openCapture();
                            say("取流已连接" + (cap.isCompact()
                                    ? "（零拷贝 ION FD）" : "（FIFO）"));
                        } catch (Throwable t) {
                            say("取流启动失败: " + t);
                            closeCapture();
                            sleepQuiet(1000);
                        }
                    }

                    FrameSource src = cap;
                    byte[] f = src == null ? null : src.nextFrame(FRAME_WAIT_MS);
                    boolean got = f != null;
                    boolean repeated = false;
                    if (got) {
                        if (src.isCompact()) Recorder.uyvyToNv12Compact(f, nv12);
                        else Recorder.uyvyToNv12(f, nv12);
                        // 1.5.7 预览窗要画面时，顺手把这一帧缩成 320x180 发布出去。
                        // 必须在 recycle(f) 之前拷，f 交回池子后随时会被覆盖。
                        if (previewWanted) {
                            long pvAt = System.currentTimeMillis();
                            if (pvAt - lastPreviewAt >= Preview.INTERVAL_MS) {
                                lastPreviewAt = pvAt;
                                Preview.toArgb(f, src.isCompact()
                                        ? Recorder.DST_W : Recorder.SRC_W, previewPixels);
                                synchronized (PREVIEW_LOCK) {
                                    System.arraycopy(previewPixels, 0, previewFront, 0,
                                            previewPixels.length);
                                    previewSeq++;
                                }
                            }
                        }
                        src.recycle(f);
                        frameCount++;
                        // Hash BEFORE the OSD is composited, otherwise the clock
                        // alone would make every frame look different.
                        long h = sampleHash(nv12);
                        final boolean fresh = h != lastHash;
                        if (fresh) {
                            stillFrames = 0;
                            // 1.4.5 ★ A frame is only promoted to `clean` once the
                            // NEXT frame confirms the picture actually advanced.
                            // Reason: when the upstream holds cam1 it replays one
                            // half-written buffer, and that FIRST replay still has a
                            // new hash (it differs from the last good frame). A
                            // naive "if fresh, cache it" therefore caches the tear
                            // and the whole fallback becomes worthless - which is
                            // exactly what 1.4.4 did, by copying before the hash was
                            // even taken. One frame of delay (40 ms @25 fps) is
                            // invisible; reference swap keeps it at one copy/frame.
                            if (havePending) {
                                byte[] swap = clean;
                                clean = pending;
                                pending = swap;
                                haveClean = true;
                            }
                            System.arraycopy(nv12, 0, pending, 0, nv12.length);
                            havePending = true;
                        } else {
                            stillFrames++;
                            // Same frame replayed => the candidate WAS the tear.
                            // Drop it and keep painting the last confirmed picture.
                            havePending = false;
                            if (haveClean) {
                                System.arraycopy(clean, 0, nv12, 0, nv12.length);
                                fallbackFrames++;
                            }
                        }
                        lastHash = h;
                        // Only meaningful while the car is actually moving:
                        // a parked car in a dark garage can legitimately be still.
                        repeated = !fresh && stillFrames > STILL_FRAMES
                                && SpeedSource.fresh()
                                && !Double.isNaN(SpeedSource.speed)
                                && SpeedSource.speed > 5;
                    } else {
                        stillFrames = 0;
                        lastHash = Long.MIN_VALUE;
                        // An unconfirmed candidate may itself be a tear, so it is
                        // never promoted here: keep the last confirmed picture.
                        havePending = false;
                        if (src != null && src.isDead()) {
                            say("取流进程结束，准备重连");
                            closeCapture();
                        }
                        // No frame at all within FRAME_WAIT_MS: same fallback.
                        if (haveClean) {
                            System.arraycopy(clean, 0, nv12, 0, nv12.length);
                            fallbackFrames++;
                        } else {
                            Arrays.fill(nv12, (byte) 0x80);
                        }
                    }

                    boolean healthy = got && !repeated;

                    // ---------------- 1.4.1 sentry-driven event gate ----------------
                    // Runs on the pristine frame (clean), NOT on nv12: the OSD
                    // clock changes once a second and would look like motion.
                    SentrySource.poll(RecService.this);
                    // 1.5.3 ★ 不再拿 Settings 键当门控前提。
                    // 原来这里写的是 "!SentrySource.on → 恢复全时录制"，可那 6 个
                    // 键到底哪个在锁车后翻转，一直没在实车上验证过；只要一个都不翻，
                    // 门控就永远不跑，表现就是「灵敏度拨到哪一档都在整段录」。
                    // 现在只看用户开关 + 画面事实（quadOk），Settings 键降级为日志。
                    if (!gateEnabled && gateState != ST_ACTIVE) {
                        int prevOff = gateState;
                        gateState = ST_ACTIVE;
                        long offMs = System.currentTimeMillis();
                        say("[GATE] " + stateName(prevOff)
                                + " → 活跃（门控开关已关，全时录制）");
                        enc.requestSwitch(newSegmentFile(offMs));
                        segStart = offMs;
                        switchAt = offMs + segLenFor(ST_ACTIVE);
                        segmentStartMs = offMs;
                    }
                    // ---------------- 1.5.0 版面校验 ----------------
                    // 哨兵开关是「意图」，画面才是「事实」。刚锁车时开关已经打开，
                    // 但 360 可能还在行车分屏上；此时若直接跑四宫格检测，左右分屏
                    // 会被判成「一直在动」，整晚退化成全时录制。所以先确认画面真的
                    // 是四宫格，两帧一致才认，避免中间一闪而过的过渡帧。
                    if (got && !repeated && haveClean) {
                        long t = System.currentTimeMillis();
                        if (t - lastLayoutAt >= GATE_INTERVAL_MS) {
                            lastLayoutAt = t;
                            boolean q = MotionGate.quadLayout(clean,
                                    Recorder.DST_W, Recorder.DST_H);
                            if (q == quadOk) {
                                layoutStreak = 0;
                            } else if (++layoutStreak >= 2) {
                                layoutStreak = 0;
                                quadOk = q;
                                say("[LAYOUT] 画面" + (q ? "已切到四宫格，门控开始工作"
                                        : "不是四宫格（行车分屏），门控暂停，恢复全时录制"));
                                gate.reset();
                                if (!q && gateState != ST_ACTIVE) {
                                    gateState = ST_ACTIVE;
                                    long off2 = System.currentTimeMillis();
                                    enc.requestSwitch(newSegmentFile(off2));
                                    segStart = off2;
                                    switchAt = off2 + segLenFor(ST_ACTIVE);
                                    segmentStartMs = off2;
                                }
                            }
                        }
                    }

                    // Detection only ever runs while the picture really is the
                    // sentry 4-up view. Driving (split view) and red lights are
                    // untouched.
                    // 1.4.6 ★ `haveClean` is mandatory: right after start-up the
                    // double buffer has not confirmed a single frame yet, so `clean`
                    // is still the raw new byte[] (all zeros). Feeding that to the
                    // gate makes it learn an all-zero background, after which every
                    // real frame looks like motion - and because the background is
                    // only updated while quiet, it never recovers. That regression
                    // was introduced by the 1.4.5 tear fix and killed the gate
                    // outright: blob stuck near 2200 against a threshold of 25.
                    // 1.5.4 ★ 去掉 quadOk 前提。
                    // 原来要求「画面已被确认是四宫格」才喂检测，本意是别把行车分屏
                    // 当哨兵画面。代价是版面校验一旦误判（白天/夜间灰度差异、四格
                    // 之间没有黑缝、原厂换了排布），检测就整条不跑，表现正好是
                    // 「灵敏度拨到哪一档都在整段录」——而用户根本无从知道。
                    // 现在只认「门控开关 + 干净帧」：检测总会跑，版面只决定 OSD
                    // 版式与日志文字。宁可多录，也不能漏录。
                    if (gateEnabled && got && !repeated && haveClean) {
                        long nowMs = System.currentTimeMillis();
                        if (nowMs - lastGateAt >= GATE_INTERVAL_MS) {
                            lastGateAt = nowMs;
                            if (sensDirty) {
                                sensDirty = false;
                                gate.setSensitivityPercent(sensitivity);
                            }
                            boolean motion = gate.feed(clean, Recorder.DST_W, Recorder.DST_H);
                            gateBlob = gate.lastBlobArea();
                            gateBaseline = gate.baseline();
                            gateBlobs = gate.blobText();
                            if (motion) {
                                quietSinceMs = 0;
                                eventLastHitMs = nowMs;
                                if (hitSinceMs == 0) hitSinceMs = nowMs;
                            } else {
                                if (quietSinceMs == 0) quietSinceMs = nowMs;
                                hitSinceMs = 0;
                            }

                            // 1.4.6 ★ Deadlock breaker. The background only updates
                            // while a quad is quiet, so a background that went wrong
                            // once (layout switch by the 360 app, a fill frame, a big
                            // exposure jump) can never correct itself: nothing is ever
                            // quiet again. Left alone the gate stays "hit" forever and
                            // silently degrades into plain continuous recording for the
                            // whole night. Force one re-learn; the 30-frame warm-up
                            // that follows keeps the re-learn from firing itself.
                            if (gateState == ST_ACTIVE && motion && hitSinceMs != 0
                                    && nowMs - hitSinceMs > STUCK_MS) {
                                hitSinceMs = nowMs;
                                gate.reset();
                                say(String.format(Locale.US,
                                        "[GATE] 连续命中 %d s 无安静帧，强制重学背景"
                                                + "（blob=%d 阈值=%d 方向=%s）",
                                        STUCK_MS / 1000, gateBlob, gateBaseline,
                                        MotionGate.quadNames(gate.hitMask())));
                            }

                            boolean moving = SpeedSource.fresh()
                                    && !Double.isNaN(SpeedSource.speed)
                                    && SpeedSource.speed > 5;
                            final int prev = gateState;

                            if (moving && gateState != ST_ACTIVE) {
                                // Car is driving again: back to plain continuous
                                // recording, no gating until it parks again.
                                gateState = ST_ACTIVE;
                            } else if (gateState == ST_ACTIVE && !moving) {
                                if (quietSinceMs != 0 && nowMs - quietSinceMs > QUIET_MS) {
                                    gateState = ST_IDLE;
                                    // The layout just changed (driving split view ->
                                    // sentry quad view), so any background learned
                                    // before is worthless. Re-learn, and the warm-up
                                    // window conveniently hides the switch itself.
                                    gate.reset();
                                }
                            } else if (gateState == ST_IDLE && motion && !gate.warmingUp()) {
                                gateState = ST_EVENT;
                                eventStartMs = nowMs;
                                eventLastHitMs = nowMs;
                                promotePreRoll();
                            } else if (gateState == ST_EVENT
                                    && (nowMs - eventLastHitMs > EVENT_TAIL_MS
                                    || nowMs - eventStartMs > EVENT_MAX_MS)) {
                                gateState = ST_IDLE;
                                eventStartMs = 0;
                                quietSinceMs = nowMs;
                                // Something may have parked right next to us and
                                // stayed: re-learn instead of firing forever.
                                gate.reset();
                            }

                            if (prev != gateState) {
                                say(String.format(Locale.US,
                                        "[GATE] %s → %s  blob=%d 阈值=%d 方向=%s 车速=%s",
                                        stateName(prev), stateName(gateState),
                                        gateBlob, gateBaseline,
                                        MotionGate.quadNames(gate.hitMask()),
                                        SpeedSource.speedText()));
                                // Roll to a segment that belongs to the new state.
                                enc.requestSwitch(newSegmentFile(nowMs));
                                segStart = nowMs;
                                switchAt = nowMs + segLenFor(gateState);
                                segmentStartMs = nowMs;
                            }

                            // Periodic trace (every 30 s): makes a night of parking
                            // diagnosable without watching the screen.
                            // 1.5.4 由 30 s 缩到 10 s，并且把「每一格」的 blob 都写出来。
                            // 只记最大值时说不出是「四格都在动」还是「某一格在动」，
                            // 也就分不清检测坏掉和场景真的有动静。
                            if (nowMs - lastGateLog > 10_000L) {
                                lastGateLog = nowMs;
                                say(String.format(Locale.US,
                                        "[GATE] 状态=%s blob=%d 阈值=%d 四格=%s 命中=%s"
                                                + " quiet=%ds 车速=%s 事件=%d 四宫格=%s[%s]",
                                        stateName(gateState), gateBlob, gateBaseline,
                                        gateBlobs, MotionGate.quadNames(gate.hitMask()),
                                        quietSinceMs == 0 ? 0 : (nowMs - quietSinceMs) / 1000,
                                        SpeedSource.speedText(), eventCount,
                                        quadOk ? "是" : "否", MotionGate.layoutText()));
                            }
                        }
                    }

                    // ---- 1.5.3 门控「不跑」的原因也要写进日志 ----
                    // 以前只有跑起来才每 30 s 打一行，于是最常见的故障（门控压根
                    // 没启动）在 rec.log 里完全静默，只能靠猜。现在每分钟说清一次
                    // 卡在哪：开关 / 四宫格 / 取流 / 干净帧，外加哨兵键原值。
                    else if (System.currentTimeMillis() - lastGateLog > 60_000L) {
                        lastGateLog = System.currentTimeMillis();
                        say("[GATE] 门控未运行：" + gateBlockReason(got, repeated, haveClean)
                                + " 状态=" + stateName(gateState)
                                + " 灵敏度=" + sensitivity + "%(阈值" + gate.sensitivityFloor() + ")"
                                + " 哨兵键[" + SentrySource.raw() + "]"
                                + " 画面四宫格=" + (quadOk ? "是" : "否"));
                    }

                    if (healthy != signalOk) {
                        String sp = SpeedSource.speedText();
                        if (healthy) {
                            if (everSignal) {
                                long ms = lostSinceMs == 0 ? 0
                                        : System.currentTimeMillis() - lostSinceMs;
                                say(String.format(Locale.US,
                                        "[SIGNAL] 画面恢复 @ %s km/h，断流 %.1f s，缓存帧兜底 %d 帧（约 %.1f s）",
                                        sp, ms / 1000.0, fallbackFrames,
                                        fallbackFrames / (double) FPS_HINT));
                            }
                            fallbackFrames = 0;
                            lostSinceMs = 0;
                            everSignal = true;
                        } else if (everSignal) {
                            lostSinceMs = System.currentTimeMillis();
                            say(String.format(Locale.US,
                                    "[SIGNAL] 画面%s @ %s km/h → 改用最后一张干净帧打底",
                                    got ? "冻结（帧重复）" : "断流（无新帧）", sp));
                        }
                        signalOk = healthy;
                    }

                    long nowWall = System.currentTimeMillis();
                    long sec = nowWall / 1000;
                    if (sec != lastClockSec) {
                        lastClockSec = sec;
                        clock = clockFmt.format(new Date(nowWall));
                    }
                    long lostSec = lostSinceMs == 0 ? 0 : (nowWall - lostSinceMs) / 1000;
                    // 四宫格 vs 行车画面决定用哪一套版式：哨兵帧只有「时间 / 坐标」
                    // 两个开关（速度永远不烧，车停着必然是 0，只会占地方）。
                    // 1.5.3 ★ 版式只认画面事实，不再叠加 Settings 键：锁车后画面变成
                    // 四宫格就应该烧「前后左右」，与那 6 个未验证的键无关。
                    final boolean quadFrame = quadOk;
                    osd.decorate(nv12, quadFrame,
                            SpeedSource.speedText(), clock, SpeedSource.coordText(),
                            !quadFrame && OsdPrefs.driveSpeed,
                            quadFrame ? OsdPrefs.sentryTime : OsdPrefs.driveTime,
                            quadFrame ? OsdPrefs.sentryGps : OsdPrefs.driveGps,
                            healthy, lostSec);

                    long nowUs = SystemClock.elapsedRealtimeNanos() / 1000L - t0;
                    enc.feed(nv12, nowUs);

                    long now = nowWall;

                    // roll to the next clip at the first key frame past the mark
                    if (switchAt != 0 && now >= switchAt) {
                        File next = newSegmentFile(now);
                        enc.requestSwitch(next);
                        switchAt = 0;
                        say("切段 → " + next.getName());
                    }

                    File closed = enc.takeClosed();
                    if (closed != null) {
                        final File done = closed;
                        final String nm = done.getName();
                        if (nm.startsWith(PRE_PREFIX)) {
                            // Pre-roll segment: stays inside the app, nothing goes
                            // to the stick until an event actually happens.
                            prunePre();
                        } else {
                            final boolean ev = nm.startsWith(EVENT_PREFIX);
                            uploader.submit(new Runnable() {
                                @Override
                                public void run() {
                                    shipAs(done, nm, ev);
                                }
                            });
                        }
                        segStart = now;
                        switchAt = now + segLenFor(gateState);
                        segmentStartMs = now;
                    }

                    if (now - lastNotify > 5000) {
                        lastNotify = now;
                        notifyStatus();
                    }
                }
            } catch (Throwable t) {
                lastError = String.valueOf(t);
                say("[!] 主循环异常: " + t);
            } finally {
                if (enc != null) {
                    enc.finish();
                    File tail = enc.takeClosed();
                    if (tail != null && tail.length() > 64 * 1024) {
                        // last partial clip, ship it synchronously: the uploader
                        // pool is about to go away with the service.
                        // A pre-roll segment is discarded - it was never evidence.
                        String nm = tail.getName();
                        if (nm.startsWith(PRE_PREFIX)) {
                            tail.delete();
                        } else {
                            shipAs(tail, nm, nm.startsWith(EVENT_PREFIX));
                        }
                    } else if (tail != null) {
                        tail.delete();
                    }
                    enc.release();
                }
                closeCapture();
                phase = "已停止";
                signalOk = false;
                releaseWake();
                try { stopForeground(true); } catch (Throwable ignore) {}
                running = false;
                worker = null;
                stopSelf();
                say("录制结束，本次共存入 " + savedCount + " 段（其中事件片段 "
                        + eventCount + " 段，受保护），共 " + frameCount + " 帧");
                SpeedSource.release();
                SentrySource.unregister(RecService.this);
            }
        }
    }

    /**
     * Push one finished clip to the stick.
     *
     * @param name  final name on the stick (pre-roll segments get renamed here)
     * @param event true for a protected event clip: it is never pruned and it
     *              does not count against getMaxKeep()
     */
    private void shipAs(File seg, String name, boolean event) {
        try {
            long n = SafSink.copyTo(this, seg, name, "video/mp4", this);
            lastBytes = n;
            savedCount++;
            if (event) {
                eventCount++;
                lastEventMs = System.currentTimeMillis();
                say("★ 事件片段已保存 " + name + " (" + (n / 1024 / 1024) + " MB)");
                if ((eventCount % 5) == 0) checkEventQuota();
            } else {
                say("已存入 U 盘 " + name + " (" + (n / 1024 / 1024) + " MB)");
                int removed = SafSink.prune(this, getMaxKeep(this), this);
                if (removed > 0) say("循环覆盖删除 " + removed + " 个旧片段");
            }
        } catch (Throwable t) {
            lastError = "写 U 盘失败: " + t;
            say("[!] " + lastError + "（片段留在内部: " + seg.getAbsolutePath() + "）");
            return;
        }
        if (!seg.delete()) say("内部副本删除失败: " + seg);
    }

    /**
     * Event fired: the 30 s segments already sitting in files/pre are the
     * "before" footage the user asked for ("triggered 时往前多录 30 秒").
     * Rename them to the protected event prefix and push them to the stick
     * first, so clip order on the stick matches time order.
     */
    private void promotePreRoll() {
        File dir = preDir();
        File[] fs = dir.listFiles();
        if (fs == null || fs.length == 0) {
            say("[GATE] 事件触发，但 pre-roll 目录为空（刚启动？）");
            return;
        }
        Arrays.sort(fs, new java.util.Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        say("[GATE] 事件触发：带上前置 " + fs.length + " 段（共 "
                + (totalBytes(fs) / 1024 / 1024) + " MB）");
        for (final File f : fs) {
            final String dst = EVENT_PREFIX + f.getName().substring(PRE_PREFIX.length());
            uploader.submit(new Runnable() {
                @Override
                public void run() {
                    shipAs(f, dst, true);
                }
            });
        }
    }

    private void prunePre() {
        File[] fs = preDir().listFiles();
        if (fs == null || fs.length <= PRE_KEEP) return;
        Arrays.sort(fs, new java.util.Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        for (int i = 0; i < fs.length - PRE_KEEP; i++) {
            if (!fs[i].delete()) say("pre-roll 清理失败 " + fs[i].getName());
        }
    }

    private static long totalBytes(File[] fs) {
        long n = 0;
        for (File f : fs) n += f.length();
        return n;
    }

    /**
     * Event clips are never pruned by design, so the only guard is a loud
     * warning. We deliberately do NOT delete them - the user asked for them to
     * survive until he removes them himself.
     */
    private void checkEventQuota() {
        long bytes = SafSink.bytesOf(this, EVENT_PREFIX);
        if (bytes > EVENT_QUOTA_BYTES) {
            say(String.format(Locale.US,
                    "[!] 事件片段已占 %.1f GB（提示线 %d GB）：U 盘空间在减少，"
                            + "请手动清理旧的 %s 片段。程序不会自动删除它们。",
                    bytes / 1073741824.0d, EVENT_QUOTA_BYTES / 1073741824L, EVENT_PREFIX));
        }
    }

    private static String stateName(int st) {
        return st == ST_IDLE ? "待机" : (st == ST_EVENT ? "事件" : "活跃");
    }

    /** Short gate state label for the notification and the UI. */
    static String gateName() {
        if (!gateEnabled) return "门控已关，全时录制";
        return gateState == ST_IDLE ? "待机（有动静才录）"
                : (gateState == ST_EVENT ? "事件录制中" : "录制中");
    }

    /**
     * 1.5.3: 门控没跑时到底卡在哪一步。写进 rec.log，也让界面能一句话说清
     * —— 之前「门控没启动」在日志里完全静默，是最难查的那类故障。
     */
    static String gateBlockReason(boolean got, boolean repeated, boolean haveClean) {
        if (!gateEnabled) return "门控开关=关";
        if (!got) return "取流无新帧";
        if (repeated) return "帧重复（上游冻结）";
        if (!haveClean) return "还没确认到干净帧";
        return "节流中（1.5.4 起不再要求四宫格）";
    }

    /**
     * 1.5.0: 灵敏度是 1–100%，但旧偏好里存的是 0/1/2 三档。
     *
     * 迁移必须只做一次，否则用户真的选了 1% 或 2% 会被误当成旧的「低/中」
     * 覆盖成 31/50 —— 所以用 PREF_SENS_V2 这个标记把"迁移过"记住，
     * 不能靠"值 <= 2"来判断，那个判据在新语义下是合法的。
     */
    static int loadSensitivity(Context c) {
        android.content.SharedPreferences p = c.getSharedPreferences(PREF, MODE_PRIVATE);
        if (!p.getBoolean(PREF_SENS_V2, false)) {
            int old = p.getInt(PREF_SENS, 1);
            int pct = old == 0 ? 31 : (old == 2 ? 66 : 50);
            p.edit().putInt(PREF_SENS, pct).putBoolean(PREF_SENS_V2, true).apply();
            return pct;
        }
        return Math.max(1, Math.min(100, p.getInt(PREF_SENS, 50)));
    }

    /**
     * 1.5.5: 当前设置的最大循环段数，默认 {@link #DEFAULT_MAX_KEEP}（20）。
     *
     * 每次循环覆盖都会重新读一遍（SharedPreferences 在内存里有缓存，开销可
     * 忽略），所以录制中在界面改了段数，下一段写完就按新值裁剪，不必重启。
     */
    static int getMaxKeep(Context c) {
        int v = c.getSharedPreferences(PREF, MODE_PRIVATE)
                .getInt(PREF_MAX_KEEP, DEFAULT_MAX_KEEP);
        return Math.max(MIN_MAX_KEEP, Math.min(MAX_MAX_KEEP, v));
    }

    private static long segLenFor(int st) {
        return st == ST_ACTIVE ? SEG_MS : (st == ST_IDLE ? PRE_SEG_MS : EVENT_SEG_MS);
    }

    private File segDir() {
        File dir = new File(getFilesDir(), "seg");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private File preDir() {
        File dir = new File(getFilesDir(), "pre");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private File newSegmentFile(long ms) {
        int st = gateState;
        File dir = st == ST_IDLE ? preDir() : segDir();
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(ms));
        String prefix = st == ST_IDLE ? PRE_PREFIX
                : (st == ST_EVENT ? EVENT_PREFIX : CLIP_PREFIX);
        return new File(dir, prefix + ts + ".mp4");
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignore) {}
    }

    /**
     * Cheap FNV-ish hash over ~900 Y samples. Two consecutive real camera
     * frames essentially never hash equal (sensor noise), while a frozen
     * placeholder YUV replayed by the vendor stack always does.
     */
    private static long sampleHash(byte[] nv12) {
        long h = 0xcbf29ce484222325L;
        int n = Recorder.DST_W * Recorder.DST_H;
        for (int i = 0; i < n; i += HASH_STRIDE) {
            h ^= (nv12[i] & 0xff);
            h *= 0x100000001b3L;
        }
        return h;
    }

    // ---------------- notification ----------------

    private void notifyStatus() {
        long secs = segmentStartMs == 0 ? 0 : (System.currentTimeMillis() - segmentStartMs) / 1000;
        String body = String.format(Locale.US, "%s km/h · %s · %s · 本段 %02d:%02d · 已存 %d 段%s",
                SpeedSource.speedText(),
                signalOk ? "有画面" : "无画面",
                gateName(),
                secs / 60, secs % 60, savedCount,
                eventCount > 0 ? ("（事件 " + eventCount + "）") : "");
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            try {
                nm.notify(NOTIF_ID, buildNotification(getString(R.string.app_name), body));
            } catch (Throwable ignore) {
            }
        }
    }

    private Notification buildNotification(String title, String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }

    @Override
    public void say(String s) {
        android.util.Log.i("CamRec", s);
        RecLog.write(this, s);
    }
}
