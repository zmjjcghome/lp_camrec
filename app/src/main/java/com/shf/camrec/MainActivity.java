package com.shf.camrec;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 车机监控 - 12 格卡片主界面（1.5.9）。
 *
 * <pre>
 * 行1: 1 开始录制 | 2 查看录制片段 | 3 选择存储目录 | 4 日志
 * 行2: 5 仅录事件   | 6 灵敏度       | 7 哨兵画面标签 | 8 记录仪画面标签
 * 行3: 9 最大循环段数 | 10 CAM 通道 | 11 CAM 画面 | 12 待定
 * </pre>
 *
 * 版式按 1920x960 / 1dp=1px 设计：卡片 455 宽、行间距 12、白标题 34sp，
 * 中行文字 34sp，底部控件 92x46。深色卡片 #1C2B39 铺在 #121820 上。
 *
 * 卡 7 / 卡 8 的开关直接决定烧进视频的元素（见 OsdPrefs），不是纯 UI 装饰：
 * 关掉时间，画面上就真的没有时间。
 *
 * 1.5.9 无人值守：界面打开后 5 秒没有任何操作就自动开始录制，10 秒仍然
 * 没有操作就自动回桌面（录制在前台服务里继续跑）。任何一次触摸/按键都会
 * 把这两个计时器清零重数，所以正常在界面上操作不会被踢走。
 */
public final class MainActivity extends Activity {

    private static final int REQ_TREE = 1001;
    private static final int REQ_LOC = 1002;

    /**
     * 1.5.9 空闲自动动作的两个时间点。
     *
     * <p>从「进入前台」或「最后一次触摸/按键」开始算：5 秒自动开始录制，
     * 10 秒自动回桌面。录制不会因为回桌面而中断 —— RecService 是前台服务。
     */
    private static final long IDLE_AUTO_REC_MS = 5_000L;
    private static final long IDLE_GO_HOME_MS = 10_000L;

    private static final int GREEN = 0xFF1D9E75;
    private static final int RED = 0xFFC0392B;
    private static final int BG_ROOT = 0xFF121820;
    private static final int BG_CARD = 0xFF1C2B39;
    private static final int BG_TRACK = 0xFF3A4E61;
    private static final int TXT_MAIN = 0xFFE8F0F7;
    private static final int TXT_DIM = 0xFF7B8FA1;
    private static final int TXT_OK = 0xFF7FE3BE;
    private static final int TXT_BAD = 0xFFF07A5A;
    private static final int TXT_WARN = 0xFFE29B4A;

    /** 卡片内三行的高度，与设计稿一致。 */
    private static final int H_TITLE = 58;
    private static final int H_MID = 58;
    private static final int H_BOT = 46;

    private TextView toggleMain;
    private TextView toggleSub;
    private LinearLayout primaryCard;

    private TextView speedBig;
    private TextView sigLine;
    private TextView gpsLine;
    /** 1.5.3 门控诊断行：门控到底跑没跑、卡在哪一步，就地可看，不必去翻日志。 */
    private TextView gateLine;
    private TextView segTime;
    private TextView recChip;
    /** 1.6.0 标题栏右侧：CPU / 内存占用（/proc/stat 不可读时降级为本应用 CPU）。 */
    private TextView sysChip;

    private TextView clipCount;
    private TextView clipLatest;
    private TextView usbName;
    private TextView usbUsage;

    private TextView gateHintOff;
    private TextView gateHintOn;
    private Track gateTrack;

    private TextView sensLow;
    private TextView sensCent;
    private TextView sensHigh;
    private Track sensTrack;

    private SwitchView swSentryTime;
    private SwitchView swSentryGps;
    private SwitchView swDriveSpeed;
    private SwitchView swDriveTime;
    private SwitchView swDriveGps;

    /** 1.5.5 卡 9：最大循环段数输入框及提示行。 */
    private EditText maxKeepInput;
    private TextView maxKeepHint;

    /** 1.5.7 卡 10：当前 CAM 通道（如「通道 1 · 右」）。 */
    private TextView camValue;

    private Boolean lastToggleOn;
    /** 1.5.9 空闲自动动作：本次前台会话是否已经自动开始录制 / 已经退过桌面。 */
    private boolean idleRecDone;
    private boolean idleHomeDone;
    /** 当前打开的对话框数：看日志/调灵敏度时不算「没人操作」，别把人踢回桌面。 */
    private int openDialogs;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** 从 U 盘读回来的统计，由后台线程更新，UI 只读。 */
    private volatile int stickClips;
    private volatile long stickBytes;
    private volatile String stickLatest = "";
    private long lastStickRefresh;
    private volatile boolean stickBusy;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // 1.6.0：CPU / 内存采样（RecService 也会启动，重复调用无副作用）。
        // 1.6.1：Android 8+ 读不到 /proc/stat 时，SystemStats 自动降级为本应用 CPU。
        SystemStats.start(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_ROOT);
        root.setPadding(32, 18, 32, 18);

        root.addView(buildTitleBar());
        root.addView(buildSpeedStrip());
        root.addView(buildRow1(), rowLp(0));
        root.addView(buildRow2(), rowLp(1));
        root.addView(buildRow3(), rowLp(2));

        setContentView(root);

        OsdPrefs.load(this);
        loadGatePrefs();
        syncSwitches();
        say("1.5.7 三行式界面：行车烧速度/时间/坐标，哨兵烧时间/坐标，均可单独开关");
        say("1.5.7 新增：播放页左右扫动快进/快退，片段单个/批量删除，日志窗口每秒自动刷新");
        say("1.5.8 新增：CAM 通道可切换（卡 10）/ 自定义，CAM 画面预览（卡 11）"
                + "，当前 CAM=" + RecService.camChannel(this));
        say("1.5.9 新增：打开后 5 秒无操作自动开始录制，10 秒无操作自动返回桌面"
                + "（回桌面不中断录制）");
        say("1.6.0 新增：标题栏显示 CPU / 内存占用，CPU≥90% 自动写入日志");
        say("1.6.1 兼容 Android 8+：/proc/stat 无权限时自动改显本应用 CPU 占比");
        int keep = RecService.getMaxKeep(this);
        say("录像 3 分钟一段 / 最多保留 " + keep + " 段（约 " + keepHours(keep)
                + " 小时），写满覆盖最旧");
        handleIntent(getIntent());
    }

    // ---------------- 顶部：标题栏 + 实时条 ----------------

    private View buildTitleBar() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 56));

        View accent = new View(this);
        accent.setBackground(round(GREEN, 6));
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(6, 32);
        alp.rightMargin = 14;
        row.addView(accent, alp);

        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextColor(TXT_MAIN);
        title.setTextSize(28f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(title);

        row.addView(spacer());

        sysChip = chip("CPU -- · 内存 --", TXT_DIM);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.rightMargin = 12;
        row.addView(sysChip, slp);

        recChip = chip("未录制", TXT_DIM);
        row.addView(recChip);
        return row;
    }

    private View buildSpeedStrip() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setBackground(round(BG_CARD, 16));
        card.setPadding(26, 12, 26, 12);
        card.setGravity(Gravity.CENTER_VERTICAL);

        speedBig = new TextView(this);
        speedBig.setText("--");
        speedBig.setTextColor(Color.WHITE);
        speedBig.setTextSize(56f);
        speedBig.setMinWidth(112);
        speedBig.setGravity(Gravity.CENTER_VERTICAL);
        speedBig.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(speedBig);

        TextView unit = new TextView(this);
        unit.setText("km/h");
        unit.setTextColor(TXT_DIM);
        unit.setTextSize(18f);
        unit.setPadding(8, 20, 0, 0);
        card.addView(unit);

        View div = new View(this);
        div.setBackgroundColor(0xFF2C3F52);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(1, 44);
        dlp.leftMargin = 24;
        dlp.rightMargin = 24;
        card.addView(div, dlp);

        LinearLayout sigBox = new LinearLayout(this);
        sigBox.setOrientation(LinearLayout.VERTICAL);

        sigLine = new TextView(this);
        sigLine.setText("等待取流");
        sigLine.setTextColor(TXT_DIM);
        sigLine.setTextSize(22f);
        sigLine.setTypeface(Typeface.DEFAULT_BOLD);
        sigBox.addView(sigLine);

        gpsLine = new TextView(this);
        gpsLine.setTextColor(TXT_DIM);
        gpsLine.setTextSize(16f);
        gpsLine.setPadding(0, 4, 0, 0);
        sigBox.addView(gpsLine);

        gateLine = new TextView(this);
        gateLine.setTextColor(0xFF5F7688);
        gateLine.setTextSize(15f);
        gateLine.setSingleLine(true);
        gateLine.setPadding(0, 4, 0, 0);
        sigBox.addView(gateLine);
        card.addView(sigBox);

        card.addView(spacer());

        LinearLayout segBox = new LinearLayout(this);
        segBox.setOrientation(LinearLayout.VERTICAL);
        segBox.setGravity(Gravity.END);

        segTime = new TextView(this);
        segTime.setText("--:--");
        segTime.setTextColor(TXT_MAIN);
        segTime.setTextSize(26f);
        segTime.setTypeface(Typeface.DEFAULT_BOLD);
        segTime.setGravity(Gravity.END);
        segBox.addView(segTime);

        TextView segHint = new TextView(this);
        segHint.setText("本段 / 03:00");
        segHint.setTextColor(TXT_DIM);
        segHint.setTextSize(16f);
        segHint.setGravity(Gravity.END);
        segBox.addView(segHint);
        card.addView(segBox);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 116);
        lp.topMargin = 12;
        lp.bottomMargin = 12;
        card.setLayoutParams(lp);
        return card;
    }

    // ---------------- 三排卡片 ----------------

    private View buildRow1() {
        LinearLayout row = rowBox();

        // 1 开始录制
        primaryCard = (LinearLayout) cardBox();
        toggleMain = new TextView(this);
        toggleMain.setText("开始录制");
        toggleMain.setTextColor(Color.WHITE);
        toggleMain.setTextSize(44f);
        toggleMain.setTypeface(Typeface.DEFAULT_BOLD);
        toggleMain.setGravity(Gravity.CENTER);
        toggleMain.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        primaryCard.addView(toggleMain);

        toggleSub = new TextView(this);
        toggleSub.setText("720P · 3 分钟一段");
        toggleSub.setTextColor(0xFFC8F0DF);
        toggleSub.setTextSize(22f);
        toggleSub.setGravity(Gravity.CENTER);
        primaryCard.addView(toggleSub);
        primaryCard.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (RecService.running) stopRec();
                else startRec();
            }
        });
        row.addView(primaryCard, cellLp(0));

        // 2 查看录制片段
        LinearLayout clip = cardBox();
        clip.addView(lab("查看录制片段"));
        clipCount = midText("--");
        clip.addView(clipCount, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, H_MID));
        clipLatest = botText("--");
        clip.addView(clipLatest, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, H_BOT));
        clip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, ClipBrowserActivity.class));
            }
        });
        row.addView(clip, cellLp(1));

        // 3 选择存储目录
        LinearLayout usb = cardBox();
        usb.addView(lab("选择存储目录"));
        usbName = midText("未选择");
        usb.addView(usbName, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, H_MID));
        usbUsage = botText("点此授权 U 盘目录");
        usb.addView(usbUsage, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, H_BOT));
        usb.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickTree();
            }
        });
        row.addView(usb, cellLp(2));

        // 4 日志
        LinearLayout logs = cardBox();
        logs.addView(lab("日志"));
        TextView openLog = midText("查看全部 ›");
        logs.addView(openLog, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, H_MID));
        logs.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showLog();
            }
        });
        row.addView(logs, cellLp(3));
        return row;
    }

    private View buildRow2() {
        LinearLayout row = rowBox();

        // 5 哨兵模式仅录事件
        LinearLayout gate = cardBox();
        gate.addView(lab("哨兵模式仅录事件"));
        LinearLayout gateMid = midRow();
        gateHintOff = midItem("关", TXT_DIM, Gravity.LEFT);
        gateHintOn = midItem("开", TXT_MAIN, Gravity.RIGHT);
        gateMid.addView(gateHintOff, spread());
        gateMid.addView(gateHintOn, spread());
        addWide(gate, gateMid, 272, H_MID);

        gateTrack = new Track(this);
        gateTrack.setMode(Track.MODE_SWITCH);
        addWide(gate, gateTrack, 272, H_BOT);
        gate.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleGate();
            }
        });
        row.addView(gate, cellLp(0));

        // 6 哨兵模式灵敏度
        LinearLayout sens = cardBox();
        sens.addView(lab("哨兵模式灵敏度"));
        LinearLayout sensMid = midRow();
        sensLow = midItem("低", TXT_DIM, Gravity.LEFT);
        sensCent = midItem("中", TXT_MAIN, Gravity.CENTER);
        sensHigh = midItem("高", TXT_DIM, Gravity.RIGHT);
        sensMid.addView(sensLow, spread());
        sensMid.addView(sensCent, spread());
        sensMid.addView(sensHigh, spread());
        addWide(sens, sensMid, 238, H_MID);

        sensTrack = new Track(this);
        sensTrack.setMode(Track.MODE_SLIDER);
        sensTrack.setOnFracListener(new Track.OnFracListener() {
            @Override
            public void onFrac(float f, boolean done) {
                if (done) applySensitivity(Math.round(f * 99f / 5f) * 5 + 1);
            }
        });
        addWide(sens, sensTrack, 238, H_BOT);
        sens.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                askSensitivity();
            }
        });
        row.addView(sens, cellLp(1));

        // 7 哨兵模式画面标签（两列：时间 / 坐标）
        LinearLayout sentry = cardBox();
        sentry.addView(lab("哨兵模式画面标签"));
        LinearLayout sentryMid = midRow();
        sentryMid.addView(midItem("时间", TXT_MAIN, Gravity.LEFT), spread());
        sentryMid.addView(midItem("坐标", TXT_MAIN, Gravity.RIGHT), spread());
        addWide(sentry, sentryMid, 272, H_MID);

        swSentryTime = new SwitchView(this);
        swSentryGps = new SwitchView(this);
        LinearLayout sentryBot = midRow();
        sentryBot.addView(switchCell(swSentryTime, Gravity.LEFT), spread());
        sentryBot.addView(switchCell(swSentryGps, Gravity.RIGHT), spread());
        addWide(sentry, sentryBot, 272, H_BOT);
        swSentryTime.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                flip(OsdPrefs.K_SENTRY_TIME);
            }
        });
        swSentryGps.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                flip(OsdPrefs.K_SENTRY_GPS);
            }
        });
        row.addView(sentry, cellLp(2));

        // 8 记录仪模式画面标签（三列：速度 / 时间 / 坐标）
        LinearLayout drive = cardBox();
        drive.addView(lab("记录仪模式画面标签"));
        LinearLayout driveMid = midRow();
        driveMid.addView(midItem("速度", TXT_MAIN, Gravity.LEFT), spread());
        driveMid.addView(midItem("时间", TXT_MAIN, Gravity.CENTER), spread());
        driveMid.addView(midItem("坐标", TXT_MAIN, Gravity.RIGHT), spread());
        addWide(drive, driveMid, 308, H_MID);

        swDriveSpeed = new SwitchView(this);
        swDriveTime = new SwitchView(this);
        swDriveGps = new SwitchView(this);
        LinearLayout driveBot = midRow();
        driveBot.addView(switchCell(swDriveSpeed, Gravity.LEFT), spread());
        driveBot.addView(switchCell(swDriveTime, Gravity.CENTER), spread());
        driveBot.addView(switchCell(swDriveGps, Gravity.RIGHT), spread());
        addWide(drive, driveBot, 308, H_BOT);
        swDriveSpeed.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                flip(OsdPrefs.K_DRIVE_SPEED);
            }
        });
        swDriveTime.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                flip(OsdPrefs.K_DRIVE_TIME);
            }
        });
        swDriveGps.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                flip(OsdPrefs.K_DRIVE_GPS);
            }
        });
        row.addView(drive, cellLp(3));
        return row;
    }

    private View buildRow3() {
        LinearLayout row = rowBox();

        // 9 最大循环段数（1.5.5）：输入框直接改循环覆盖的保留段数。
        row.addView(buildMaxKeepCard(), cellLp(0));
        // 10 CAM 通道（1.5.7）：xp_capture --cam 可切换，点一下换下一个候选。
        row.addView(buildCamCard(), cellLp(1));
        // 11 CAM 画面（1.5.7）：预览窗，用来确认这个通道拍到的是什么。
        row.addView(buildPreviewCard(), cellLp(2));
        // 12 待定
        row.addView(buildPlaceholderCard(), cellLp(3));
        return row;
    }

    /**
     * 卡 10：CAM 通道。
     *
     * <p>xp_capture 支持 {@code --cam <id>}，所以通道本来就是可自定义的；这里把它
     * 从「写死在 RecService 的 CAM=1」提到界面上：点卡片或点「切换」按钮 = 下一个
     * 候选（0→1→2→3→0），长按 = 输入 0–15 的任意值。录制中点切换会通知服务重开
     * 取流并另起一段，避免一个 MP4 里混进两个摄像头的画面。
     */
    private View buildCamCard() {
        LinearLayout card = cardBox();
        card.addView(lab("CAM 通道"));

        camValue = midText("通道 --");
        card.addView(camValue, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, H_MID));

        TextView btn = pill("切换 ›", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cycleCam();
            }
        });
        card.addView(pillCell(btn), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, H_BOT));

        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cycleCam();
            }
        });
        card.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                askCam();
                return true;
            }
        });
        return card;
    }

    /** 卡 11：CAM 画面 —— 「显示画面」按钮打开预览窗。 */
    private View buildPreviewCard() {
        LinearLayout card = cardBox();
        card.addView(lab("CAM 画面"));

        TextView mid = midText("实时预览");
        card.addView(mid, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, H_MID));

        TextView btn = pill("显示画面", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showCamPreview();
            }
        });
        card.addView(pillCell(btn), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, H_BOT));

        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showCamPreview();
            }
        });
        return card;
    }

    /** 卡 12：待定占位，保持 12 格版式不塌。 */
    private View buildPlaceholderCard() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setGravity(Gravity.CENTER);
        GradientDrawable d = new GradientDrawable();
        d.setColor(0x00000000);
        d.setCornerRadius(16);
        d.setStroke(2, 0xFF2C3F52, 8, 8);
        c.setBackground(d);
        TextView t = new TextView(this);
        t.setText("待定");
        t.setTextColor(0xFF4E6274);
        t.setTextSize(27f);
        t.setGravity(Gravity.CENTER);
        c.addView(t);
        return c;
    }

    /**
     * 9 号卡：最大循环段数输入框。
     *
     * 输入合法数字即写入 SharedPreferences（键 max_keep），不需要「保存」按钮；
     * RecService 每写完一段都会按当前值裁剪 U 盘上的旧片段，所以录制过程中
     * 修改，下一段写完就生效。空/非法/越界只在失焦或按完成键时回填，不会
     * 在打字过程中打断用户。
     */
    private View buildMaxKeepCard() {
        LinearLayout card = cardBox();
        card.addView(lab("最大循环段数"));

        maxKeepInput = new EditText(this);
        maxKeepInput.setText(String.valueOf(RecService.getMaxKeep(this)));
        maxKeepInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        maxKeepInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        maxKeepInput.setSingleLine(true);
        maxKeepInput.setSelectAllOnFocus(true);
        maxKeepInput.setGravity(Gravity.CENTER);
        maxKeepInput.setTextColor(TXT_MAIN);
        maxKeepInput.setTextSize(34f);
        maxKeepInput.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable box = round(0xFF24384A, 12);
        box.setStroke(2, BG_TRACK);
        maxKeepInput.setBackground(box);
        maxKeepInput.setPadding(10, 0, 10, 0);
        addWide(card, maxKeepInput, 220, H_MID);

        maxKeepHint = botText(hintText(RecService.getMaxKeep(this)));
        card.addView(maxKeepHint, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, H_BOT));

        maxKeepInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                int v = parseKeepText(s.toString());
                if (v >= RecService.MIN_MAX_KEEP && v <= RecService.MAX_MAX_KEEP) {
                    saveMaxKeep(v);
                    maxKeepHint.setTextColor(TXT_DIM);
                    maxKeepHint.setText(hintText(v));
                } else {
                    maxKeepHint.setTextColor(TXT_WARN);
                    maxKeepHint.setText(s.toString().trim().isEmpty()
                            ? "请输入段数" : "限 1–999 段");
                }
            }
        });
        maxKeepInput.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (!hasFocus) normalizeMaxKeep();
            }
        });
        maxKeepInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId != EditorInfo.IME_ACTION_DONE) return false;
                normalizeMaxKeep();
                maxKeepInput.clearFocus();
                InputMethodManager imm = (InputMethodManager) getSystemService(
                        Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.hideSoftInputFromWindow(maxKeepInput.getWindowToken(), 0);
                }
                return true;
            }
        });
        return card;
    }

    /** 解析输入框里的整数；空/非数字返回 -1。越界值留给调用方判断。 */
    private static int parseKeepText(String txt) {
        if (txt == null || txt.trim().isEmpty()) return -1;
        try {
            return Integer.parseInt(txt.trim());
        } catch (NumberFormatException t) {
            return -1;
        }
    }

    /** 只接受 1–999 段；越界不落盘（提示行会显示范围）。 */
    private void saveMaxKeep(int keep) {
        getSharedPreferences(RecService.PREF, MODE_PRIVATE).edit()
                .putInt(RecService.PREF_MAX_KEEP, keep).apply();
    }

    /**
     * 失焦/回车时归一化：能解析就钳到 1–999，空或非法回退到当前保存值，
     * 并把输入框文字改回规整形式。值确有变化时记一行日志。
     */
    private void normalizeMaxKeep() {
        int old = RecService.getMaxKeep(this);
        int v = parseKeepText(maxKeepInput.getText().toString());
        if (v < 0) v = old;
        v = Math.max(RecService.MIN_MAX_KEEP, Math.min(RecService.MAX_MAX_KEEP, v));
        if (v != old) {
            saveMaxKeep(v);
            say("最大循环段数：" + v + " 段（约 " + keepHours(v) + " 小时）");
        }
        String text = String.valueOf(v);
        if (!text.equals(maxKeepInput.getText().toString())) {
            maxKeepInput.setText(text); // 触发 watcher 再存一次同一个值，无副作用
            maxKeepInput.setSelection(text.length());
        }
        maxKeepHint.setTextColor(TXT_DIM);
        maxKeepHint.setText(hintText(v));
    }

    /** 底部灰字："约 1.0 小时 · 自动保存"。 */
    private static String hintText(int keep) {
        return "约 " + keepHours(keep) + " 小时 · 自动保存";
    }

    /** 3 分钟一段，换算成保留时长（小时，1 位小数）。 */
    private static String keepHours(int keep) {
        return String.format(Locale.US, "%.1f", keep * RecService.SEG_MS / 3_600_000.0d);
    }

    // ---------------- 视图小工厂 ----------------

    private LinearLayout rowBox() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        return row;
    }

    private LinearLayout.LayoutParams rowLp(int index) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        if (index < 2) lp.bottomMargin = 12;
        return lp;
    }

    private LinearLayout.LayoutParams cellLp(int index) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        if (index < 3) lp.rightMargin = 12;
        return lp;
    }

    private LinearLayout cardBox() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setBackground(pressedBg(BG_CARD, 0xFF24384A, 16));
        v.setPadding(26, 20, 26, 20);
        v.setGravity(Gravity.CENTER_HORIZONTAL);
        return v;
    }

    /** 白色标题行，高度固定 58 —— 三张卡的第一行才能对齐。 */
    private TextView lab(String s) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextColor(TXT_MAIN);
        v.setTextSize(34f);
        v.setGravity(Gravity.CENTER);
        v.setSingleLine(true);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, H_TITLE));
        return v;
    }

    /** 中行大字（34sp 白）。 */
    private TextView midText(String s) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextColor(TXT_MAIN);
        v.setTextSize(34f);
        v.setGravity(Gravity.CENTER);
        v.setSingleLine(true);
        return v;
    }

    /** 底部辅助灰字（26sp）。 */
    private TextView botText(String s) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextColor(TXT_DIM);
        v.setTextSize(26f);
        v.setGravity(Gravity.CENTER);
        v.setSingleLine(true);
        return v;
    }

    private LinearLayout midRow() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    /** 把一行文字/控件以固定宽度居中放进卡片（宽度 = 标题字符框宽）。 */
    private void addWide(LinearLayout card, View v, int widthPx, int heightPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(widthPx, heightPx);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        card.addView(v, lp);
    }

    /**
     * 中行的一格文字（34sp）。gravity 只用来指定水平方向（LEFT / CENTER / RIGHT）。
     * ★ 垂直方向必须强制 CENTER_VERTICAL：TextView 的默认垂直 gravity 是 TOP，
     *   若原样透传 Gravity.LEFT / RIGHT（这两个值不含垂直位），文字会贴行顶，
     *   而同排的 Gravity.CENTER（含垂直居中位）却居中 —— 一行三个字就会出现
     *   「中间那个比左右高/低几像素」。6 号卡的「低中高」、8 号卡的「速度时间坐标」
     *   都踩过这个坑。这里把水平位拆出来，垂直位统一钉成居中。
     */
    private TextView midItem(String s, int color, int gravity) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextColor(color);
        v.setTextSize(34f);
        v.setGravity((gravity & Gravity.HORIZONTAL_GRAVITY_MASK) | Gravity.CENTER_VERTICAL);
        v.setSingleLine(true);
        return v;
    }

    private LinearLayout.LayoutParams spread() {
        return new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f);
    }

    /** 92x46 的开关放进等分的列里，靠左/中/右贴边 —— 与设计稿的 space-between 一致。 */
    private FrameLayout switchCell(View child, int gravity) {
        FrameLayout f = new FrameLayout(this);
        f.addView(child, new FrameLayout.LayoutParams(92, 46, gravity | Gravity.CENTER_VERTICAL));
        return f;
    }

    /**
     * 卡内胶囊按钮：绿底白字、与 46 高的开关同高。卡 5/6 用开关，卡 10/11 用
     * 这个按钮（「切换」「显示画面」），视觉上仍是一套控件风格。
     */
    private TextView pill(String text, View.OnClickListener l) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextColor(Color.WHITE);
        v.setTextSize(20f);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setGravity(Gravity.CENTER);
        v.setPadding(22, 0, 22, 0);
        v.setBackground(pressedBg(GREEN, lighten(GREEN, 0.18f), 12));
        v.setOnClickListener(l);
        return v;
    }

    /** 胶囊按钮放进 46 高的行里居中。 */
    private FrameLayout pillCell(View child) {
        FrameLayout f = new FrameLayout(this);
        f.addView(child, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, 46, Gravity.CENTER));
        return f;
    }

    private View spacer() {
        TextView v = new TextView(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return v;
    }

    private GradientDrawable round(int fill, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius);
        return d;
    }

    private android.graphics.drawable.Drawable pressedBg(int fill, int pressedFill,
                                                         float radius) {
        android.graphics.drawable.StateListDrawable s =
                new android.graphics.drawable.StateListDrawable();
        s.addState(new int[]{android.R.attr.state_pressed}, round(pressedFill, radius));
        s.addState(new int[]{}, round(fill, radius));
        return s;
    }

    private TextView chip(String text, int color) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(18f);
        v.setTextColor(color);
        v.setBackground(round(BG_CARD, 22));
        v.setPadding(22, 9, 22, 9);
        return v;
    }

    // ---------------- 状态同步 ----------------

    @Override
    protected void onResume() {
        super.onResume();
        ensureLocationPermission();
        SpeedSource.acquire(this);
        ui.post(tick);
        resetIdleTimers();      // 1.5.9 无人值守：重新开始数 5 秒 / 10 秒
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(tick);
        cancelIdleTimers();
        SpeedSource.release();
    }

    // ---------------- 1.5.9 空闲自动动作 ----------------

    /**
     * 重新开始空闲计时。进入前台、以及任何一次触摸按下的瞬间都会调用它，
     * 所以「5 秒 / 10 秒」永远是从最后一次操作算起，而不是从开机算起。
     */
    private void resetIdleTimers() {
        ui.removeCallbacks(idleAutoRec);
        ui.removeCallbacks(idleGoHome);
        idleRecDone = false;
        idleHomeDone = false;
        ui.postDelayed(idleAutoRec, IDLE_AUTO_REC_MS);
        ui.postDelayed(idleGoHome, IDLE_GO_HOME_MS);
    }

    /** 界面不在前台时不要计时：录像/取片段时不该突然被拉回桌面。 */
    private void cancelIdleTimers() {
        ui.removeCallbacks(idleAutoRec);
        ui.removeCallbacks(idleGoHome);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) resetIdleTimers();
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        if (ev.getAction() == KeyEvent.ACTION_DOWN) resetIdleTimers();
        return super.dispatchKeyEvent(ev);
    }

    /**
     * 5 秒无操作：没在录就自动开始。
     *
     * <p>没授权 U 盘目录时 startRec() 会在日志里写「请先选择 U 盘目录」，
     * 这里只多说一句「本来想自动开始」，不强行弹窗，免得打断。
     */
    private final Runnable idleAutoRec = new Runnable() {
        @Override
        public void run() {
            if (idleRecDone) return;
            if (userBusy()) {
                ui.postDelayed(this, IDLE_AUTO_REC_MS);
                return;
            }
            idleRecDone = true;
            if (RecService.running) return;          // 已经在录，什么都不用做
            if (SafSink.treeUri(MainActivity.this) == null) {
                say("5 秒无操作：想自动开始录制，但还没有授权 U 盘目录");
                return;
            }
            say("5 秒无操作：自动开始录制");
            startRec();
        }
    };

    /**
     * 10 秒无操作：回桌面。录制跑在 RecService 前台服务里，回桌面不会中断。
     *
     * <p>只有真的在录制时才退：没授权 U 盘目录 / 取流启动失败时留在界面，
     * 否则用户回到桌面只会看到「什么都没发生」，连日志里的原因都看不到。
     * 正在看日志/调灵敏度（有对话框）或正在输入段数/通道号时也不退，改成再等。
     */
    private final Runnable idleGoHome = new Runnable() {
        @Override
        public void run() {
            if (idleHomeDone) return;
            if (userBusy()) {
                ui.postDelayed(this, IDLE_GO_HOME_MS);
                return;
            }
            idleHomeDone = true;
            if (!RecService.running) {
                say("10 秒无操作：当前没有录制（未授权 U 盘目录？），留在界面");
                return;
            }
            say("10 秒无操作：自动返回桌面，录制在后台继续");
            goHome();
        }
    };

    /**
     * 用户正占着界面：对话框开着，或输入框（最大循环段数）还有焦点。
     * 这两种情况都不算「没人操作」，自动动作一律往后顺延。
     */
    private boolean userBusy() {
        return openDialogs > 0 || getCurrentFocus() instanceof EditText;
    }

    /** 发 HOME 意图回桌面；个别车机不认就退回「把任务压到后台」。 */
    private void goHome() {
        try {
            startActivity(new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Throwable t) {
            say("[!] 返回桌面失败，改为压到后台: " + t);
            moveTaskToBack(true);
        }
    }

    /** 对话框显示期间不算「没人操作」；关掉后重新开始数 5 秒 / 10 秒。 */
    private void dialogOpened() {
        openDialogs++;
    }

    private void dialogClosed() {
        if (openDialogs > 0) openDialogs--;
        resetIdleTimers();
    }

    private void ensureLocationPermission() {
        if (SpeedSource.hasPermission(this)) return;
        try {
            requestPermissions(new String[]{
                    android.Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOC);
        } catch (Throwable t) {
            say("[!] 申请定位权限失败: " + t);
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req != REQ_LOC) return;
        boolean ok = res.length > 0 && res[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
        say(ok ? "已授予定位权限，开始读 GPS 车速与坐标"
                : "定位权限被拒 —— 车速/坐标显示 --，断流判定仍有效");
        SpeedSource.release();
        SpeedSource.acquire(this);
        render();
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            render();
            refreshStickIfDue();
            ui.postDelayed(this, 1000);
        }
    };

    private void render() {
        final boolean on = RecService.running;

        speedBig.setText(SpeedSource.speedText());
        speedBig.setTextColor(SpeedSource.fresh() ? Color.WHITE : TXT_DIM);
        gpsLine.setText(String.format(Locale.US, "%s · %s",
                SpeedSource.coordText(), SpeedSource.accuracyText()));
        // 门控诊断：一句话说清「在录什么、四格各有多大动静」。
        // 1.5.4 显示四格 blob（左上/右上/左下/右下）而不是单一个最大值 ——
        // 站在车旁走一圈，看哪一格在跳，就知道检测到底有没有在工作。
        // 版面比值与哨兵键太长，只写日志，屏幕不放。
        gateLine.setText(String.format(Locale.US,
                "门控：%s ｜ blob %s 阈%d 敏%d%%",
                RecService.gateName(), RecService.gateBlobs,
                RecService.gateBaseline, RecService.sensitivity));

        if (!on) {
            sigLine.setText(RecService.lastError != null
                    ? shorten(RecService.lastError, 18) : "未录制");
            sigLine.setTextColor(RecService.lastError != null ? TXT_BAD : TXT_DIM);
        } else if (RecService.signalOk) {
            sigLine.setText(RecService.quadOk ? "四宫格 · 画面正常" : "画面正常");
            sigLine.setTextColor(TXT_OK);
        } else {
            long s = RecService.lostSinceMs == 0 ? 0
                    : (System.currentTimeMillis() - RecService.lostSinceMs) / 1000;
            sigLine.setText("无画面 " + s + "s");
            sigLine.setTextColor(TXT_BAD);
        }

        if (on) {
            long secs = RecService.segmentStartMs == 0 ? 0
                    : (System.currentTimeMillis() - RecService.segmentStartMs) / 1000;
            segTime.setText(String.format(Locale.US, "%02d:%02d", secs / 60, secs % 60));
        } else {
            segTime.setText("--:--");
        }

        recChip.setText(on ? "录制中" : "未录制");
        recChip.setTextColor(on ? TXT_OK : TXT_DIM);

        // ---- 1.6.0 CPU / 内存（标题栏；/proc/stat 不可读时降级为本应用 CPU）----
        sysChip.setText(SystemStats.summary());
        int sysCpu = SystemStats.cpuPercent();
        int sysMem = SystemStats.memPercent();
        sysChip.setTextColor((sysCpu >= SystemStats.CPU_LOG_THRESHOLD || sysMem >= 90)
                ? TXT_WARN : TXT_DIM);

        // ---- 卡 1 ----
        toggleMain.setText(on ? "停止录制" : "开始录制");
        if (lastToggleOn == null || lastToggleOn != on) {
            primaryCard.setBackground(pressedBg(on ? RED : GREEN,
                    lighten(on ? RED : GREEN, 0.18f), 16));
            lastToggleOn = on;
        }

        // ---- 卡 2 / 卡 3 ----
        clipCount.setText(stickClips + " 段");
        clipLatest.setText(stickLatest.isEmpty() ? "--" : "最新 " + stickLatest);
        Uri tree = SafSink.treeUri(this);
        usbName.setText(tree == null ? "未选择" : SafSink.treeName(this));
        usbName.setTextColor(tree == null ? TXT_WARN : TXT_MAIN);
        usbUsage.setText(tree == null ? "点此授权 U 盘目录"
                : String.format(Locale.US, "已用 %.1f GB · %d 段",
                stickBytes / 1073741824.0d, stickClips));

        // ---- 卡 5 / 卡 6 ----
        final boolean g = RecService.gateEnabled;
        gateHintOn.setTextColor(g ? TXT_MAIN : TXT_DIM);
        gateHintOff.setTextColor(g ? TXT_DIM : TXT_MAIN);
        gateTrack.setOn(g);
        gateTrack.setFrac(g ? 1f : 0f);

        int pct = RecService.sensitivity;
        sensTrack.setFrac((pct - 1) / 99f);
        sensTrack.setOn(g);
        int lvl = sensitivityLevel(pct);
        sensLow.setTextColor(lvl == 0 ? TXT_MAIN : TXT_DIM);
        sensCent.setTextColor(lvl == 1 ? TXT_MAIN : TXT_DIM);
        sensHigh.setTextColor(lvl == 2 ? TXT_MAIN : TXT_DIM);
        float alpha = g ? 1f : 0.45f;
        sensLow.setAlpha(alpha);
        sensCent.setAlpha(alpha);
        sensHigh.setAlpha(alpha);

        // ---- 卡 10：当前 CAM 通道 ----
        if (camValue != null) camValue.setText(camLabel());
    }

    /** 「通道 1 · 右」——通道号 + xp_capture 的默认命名。 */
    private String camLabel() {
        int id = RecService.camChannel(this);
        return "通道 " + id + " · " + RecService.camName(id);
    }

    /** 每 15 秒从 U 盘读一次段数/占用，避免每秒都去内容提供者查询。 */
    private void refreshStickIfDue() {
        long now = System.currentTimeMillis();
        if (now - lastStickRefresh < 15_000L || stickBusy) return;
        lastStickRefresh = now;
        if (SafSink.treeUri(this) == null) {
            stickClips = 0;
            stickBytes = 0;
            stickLatest = "";
            return;
        }
        stickBusy = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    List<SafSink.Item> all = SafSink.listClips(MainActivity.this);
                    long bytes = 0;
                    for (SafSink.Item it : all) bytes += it.size;
                    stickClips = all.size();
                    stickBytes = bytes;
                    stickLatest = all.isEmpty() ? "" : shortStamp(all.get(all.size() - 1).name);
                } catch (Throwable t) {
                    // 卡拔掉了就保持上一次的数字，不要刷成 0
                } finally {
                    stickBusy = false;
                }
            }
        }, "stick-stat").start();
    }

    /** "CamRec_20261111_165930.mp4" -> "16:59". */
    private static String shortStamp(String name) {
        try {
            int i = name.lastIndexOf('_');
            String s = name.substring(i + 10);
            return s.substring(0, 2) + ":" + s.substring(2, 4);
        } catch (Throwable t) {
            return "";
        }
    }

    private static String shorten(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static int lighten(int c, float f) {
        int r = Math.min(255, (int) (Color.red(c) + (255 - Color.red(c)) * f));
        int g = Math.min(255, (int) (Color.green(c) + (255 - Color.green(c)) * f));
        int b = Math.min(255, (int) (Color.blue(c) + (255 - Color.blue(c)) * f));
        return Color.rgb(r, g, b);
    }

    // ---------------- 烧录开关 ----------------

    private void flip(String key) {
        OsdPrefs.set(this, key, !OsdPrefs.get(key));
        syncSwitches();
        say(OsdPrefs.name(key) + "：" + (OsdPrefs.get(key) ? "烧进画面" : "不烧"));
        render();
    }

    private void syncSwitches() {
        swSentryTime.setOn(OsdPrefs.sentryTime);
        swSentryGps.setOn(OsdPrefs.sentryGps);
        swDriveSpeed.setOn(OsdPrefs.driveSpeed);
        swDriveTime.setOn(OsdPrefs.driveTime);
        swDriveGps.setOn(OsdPrefs.driveGps);
    }

    // ---------------- 日志 ----------------

    /** 「查看日志」窗口只显示文件末尾这么多字节：看得清最近发生了什么，也不卡。 */
    private static final int LOG_VIEW_BYTES = 48 * 1024;
    private static final long LOG_REFRESH_MS = 1200L;

    private AlertDialog logDialog;
    private TextView logView;
    private ScrollView logScroll;
    private boolean logReading;

    /**
     * 1.5.7：日志窗口改成读 RecLog 落盘的 rec.log，并且每秒自动刷新。
     *
     * 原来的实现只把本界面 StringBuilder 里那几行塞进对话框：服务、速度源、
     * 片段删除写的日志一条都看不到，窗口打开后也不会自己更新 —— 看起来就像
     * 「按钮没反应」。现在数据源就是那份文件，打开即可看全量历史。
     */
    private void showLog() {
        if (logDialog != null && logDialog.isShowing()) return;

        logView = new TextView(this);
        logView.setText("正在读取日志…");
        logView.setTextColor(0xFFDDE7F0);
        logView.setTextSize(20f);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setPadding(24, 20, 24, 20);
        logView.setLineSpacing(8f, 1f);

        logScroll = new ScrollView(this);
        logScroll.setBackgroundColor(0xFF0A1017);
        logScroll.addView(logView);

        logDialog = new AlertDialog.Builder(this)
                .setTitle("运行日志 · 自动刷新")
                .setView(logScroll)
                .setNegativeButton("清空", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        RecLog.clear(MainActivity.this);
                        refreshLog(true);
                    }
                })
                .setPositiveButton("关闭", null)
                .create();
        logDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                ui.removeCallbacks(logTick);
                logReading = false;
                logDialog = null;
                logScroll = null;
                logView = null;
                dialogClosed();
            }
        });
        dialogOpened();
        logDialog.show();

        refreshLog(true);                 // 立刻读一次，别让用户等那 1.2 秒
        ui.postDelayed(logTick, LOG_REFRESH_MS);
    }

    /** 窗口开着就每 1.2 秒读一次；关掉后 onDismiss 会把这条回调摘掉。 */
    private final Runnable logTick = new Runnable() {
        @Override
        public void run() {
            if (logDialog == null || !logDialog.isShowing()) return;
            refreshLog(false);
            ui.postDelayed(this, LOG_REFRESH_MS);
        }
    };

    /** 后台读一次日志末尾，回到 UI 线程替换文本（读文件不进主线程）。 */
    private void refreshLog(final boolean reset) {
        if (logReading) return;
        logReading = true;
        final Context ctx = this;
        final boolean hard = reset;
        new Thread(new Runnable() {
            @Override
            public void run() {
                String text;
                try {
                    text = RecLog.tail(ctx, LOG_VIEW_BYTES);
                } catch (Throwable t) {
                    text = "[!] 读取日志失败: " + t;
                }
                final String body = text.isEmpty() ? "（日志为空：还没有任何记录）" : text;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        logReading = false;
                        applyLog(body, hard);
                    }
                });
            }
        }, "log-read").start();
    }

    /** 文本没变就不重设（每秒重设一次会让滚动位置和布局一直在抖）。 */
    private void applyLog(String body, boolean reset) {
        if (logView == null || logDialog == null) return;
        boolean toBottom = reset || logAtBottom();
        if (reset || !body.contentEquals(logView.getText())) {
            logView.setText(body);
        }
        if (toBottom) {
            // 用户手动往上翻的时候不要强行拽回底部。
            logScroll.post(new Runnable() {
                @Override
                public void run() {
                    if (logScroll != null) logScroll.fullScroll(View.FOCUS_DOWN);
                }
            });
        }
        logDialog.setTitle("运行日志 · " + new SimpleDateFormat("HH:mm:ss", Locale.US)
                .format(new Date()) + " 刷新");
    }

    /** 当前是不是贴着底部看（差 32px 以内都算贴底）。 */
    private boolean logAtBottom() {
        if (logScroll == null) return true;
        View child = logScroll.getChildAt(0);
        if (child == null) return true;
        return logScroll.getScrollY() + logScroll.getHeight() >= child.getHeight() - 32;
    }

    private void say(final String line) {
        RecLog.write(this, line);
    }

    // ---------------- 门控 / 灵敏度 ----------------

    private static int sensitivityLevel(int pct) {
        // 31% / 50% / 66% 是原三档在新曲线上的落点，用它来点亮点阵字。
        return pct < 40 ? 0 : (pct <= 58 ? 1 : 2);
    }

    private void loadGatePrefs() {
        OsdPrefs.load(this);
        RecService.gateEnabled = getSharedPreferences(RecService.PREF, MODE_PRIVATE)
                .getBoolean(RecService.PREF_GATE, true);
        RecService.sensitivity = RecService.loadSensitivity(this);
    }

    private void toggleGate() {
        boolean on = !RecService.gateEnabled;
        RecService.gateEnabled = on;
        getSharedPreferences(RecService.PREF, MODE_PRIVATE).edit()
                .putBoolean(RecService.PREF_GATE, on).apply();
        say(on ? "哨兵门控：开 —— 四宫格且静止时只留前置缓冲，有动静才写 U 盘"
                : "哨兵门控：关 —— 任何情况都全时循环录制");
        if (!on) RecService.gateState = RecService.ST_ACTIVE;
        render();
    }

    /** 灵敏度改成 1–100%（5% 一档），比原来低/中/高细得多。 */
    private void askSensitivity() {
        if (!RecService.gateEnabled) {
            say("哨兵门控已关闭，灵敏度不生效");
            return;
        }
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(48, 36, 48, 12);

        final TextView val = new TextView(this);
        val.setText(RecService.sensitivity + "%");
        val.setTextColor(TXT_MAIN);
        val.setTextSize(42f);
        val.setTypeface(Typeface.DEFAULT_BOLD);
        val.setGravity(Gravity.CENTER);
        box.addView(val);

        TextView hint = new TextView(this);
        hint.setText("越高越容易触发（宁可多录）；50% 约等于原来的「中」");
        hint.setTextColor(TXT_DIM);
        hint.setTextSize(20f);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, 10, 0, 22);
        box.addView(hint);

        final SeekBar bar = new SeekBar(this);
        bar.setMax(99);
        bar.setProgress(Math.max(0, Math.min(99, RecService.sensitivity - 1)));
        box.addView(bar);

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                int pct = 1 + Math.round(p / 5f) * 5;   // 5% 一档
                if (pct > 100) pct = 100;
                val.setText(pct + "%");
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                int pct = 1 + Math.round(sb.getProgress() / 5f) * 5;
                if (pct > 100) pct = 100;
                applySensitivity(pct);
            }
        });

        dialogOpened();
        new AlertDialog.Builder(this)
                .setTitle("哨兵模式灵敏度")
                .setView(box)
                .setPositiveButton("完成", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        applySensitivity(1 + Math.round(bar.getProgress() / 5f) * 5);
                    }
                })
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override
                    public void onDismiss(DialogInterface d) {
                        dialogClosed();
                    }
                })
                .show();
    }

    private void applySensitivity(int pct) {
        if (pct < 1) pct = 1;
        if (pct > 100) pct = 100;
        if (pct == RecService.sensitivity) {
            render();
            return;
        }
        RecService.sensitivity = pct;
        RecService.sensDirty = true;
        getSharedPreferences(RecService.PREF, MODE_PRIVATE).edit()
                .putInt(RecService.PREF_SENS, pct).apply();
        say("灵敏度：" + pct + "%");
        render();
    }

    // ---------------- 动作 ----------------

    private void pickTree() {
        if (RecService.running) {
            say("录制中不能换目录，先停止");
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, REQ_TREE);
        } catch (Throwable t) {
            say("[!] 无法打开目录选择器: " + t);
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_TREE) return;
        if (res != RESULT_OK || data == null || data.getData() == null) {
            say("已取消");
            return;
        }
        SafSink.save(this, data);
        say("已授权 U 盘目录: " + SafSink.treeName(this));
        lastStickRefresh = 0;
        render();
    }

    private void startRec() {
        if (SafSink.treeUri(this) == null) {
            say("请先选择 U 盘目录");
            render();
            return;
        }
        Intent i = new Intent(this, RecService.class).setAction(RecService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i);
        else startService(i);
        say("开始录制");
        render();
    }

    private void stopRec() {
        startService(new Intent(this, RecService.class).setAction(RecService.ACTION_STOP));
        say("停止录制");
        render();
    }

    // ---------------- CAM 通道 / 画面预览（1.5.7） ----------------

    /** 卡 10：切到下一个候选通道（0→1→2→3→0）。 */
    private void cycleCam() {
        setCam(RecService.nextCam(RecService.camChannel(this)));
    }

    /** 卡 10 长按：输入 0–15 的任意通道号（就是 xp_capture 的 --cam 值）。 */
    private void askCam() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setText(String.valueOf(RecService.camChannel(this)));
        input.setSelectAllOnFocus(true);
        input.setSingleLine(true);
        input.setGravity(Gravity.CENTER);
        input.setTextSize(34f);
        input.setTextColor(TXT_MAIN);
        GradientDrawable box = round(0xFF24384A, 12);
        box.setStroke(2, BG_TRACK);
        input.setBackground(box);
        input.setPadding(10, 0, 10, 0);

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(48, 32, 48, 12);
        TextView hint = new TextView(this);
        hint.setText("xp_capture 的 --cam 值，范围 0–15。默认约定 0:前 1:右 2:后 3:左，"
                + "本机实际映射以「CAM 画面」里看到的为准 —— 换完看一眼画面就知道通了对不对。");
        hint.setTextColor(TXT_DIM);
        hint.setTextSize(18f);
        hint.setPadding(0, 0, 0, 18);
        wrap.addView(hint);
        wrap.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 72));

        dialogOpened();
        new AlertDialog.Builder(this)
                .setTitle("自定义 CAM 通道")
                .setView(wrap)
                .setNegativeButton("取消", null)
                .setPositiveButton("应用", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        int v = parseKeepText(input.getText().toString());
                        if (v < RecService.CAM_MIN || v > RecService.CAM_MAX) {
                            say("通道号超出 0–15：" + input.getText());
                            return;
                        }
                        setCam(v);
                    }
                })
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override
                    public void onDismiss(DialogInterface d) {
                        dialogClosed();
                    }
                })
                .show();
    }

    /**
     * 写 pref；录制中再发 ACTION_CAM 让服务重开取流（并另起一段，避免一段里混
     * 两个摄像头的画面）。没在录制就等下次「开始录制」时生效。
     */
    private void setCam(int id) {
        getSharedPreferences(RecService.PREF, MODE_PRIVATE).edit()
                .putInt(RecService.PREF_CAM, id).apply();
        say("CAM 通道 → " + id + "（" + RecService.camName(id) + "）"
                + (RecService.running ? "，录制中：重开取流并另起一段" : "，下次开始录制生效"));
        if (RecService.running) {
            startService(new Intent(this, RecService.class).setAction(RecService.ACTION_CAM));
        }
        render();
    }

    /** 卡 11：「显示画面」——打开预览窗。 */
    private void showCamPreview() {
        try {
            startActivity(new Intent(this, CamPreviewActivity.class));
        } catch (Throwable t) {
            say("[!] 打不开 CAM 预览: " + t);
        }
    }

    // ---------------- adb 调试入口（保持 1.4.x 行为） ----------------

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    /**
     * Lets adb drive an export without touching the UI:
     *   am start -n com.shf.camrec/.MainActivity -e export all
     */
    private void handleIntent(Intent i) {
        if (i == null) return;
        String dump = i.getStringExtra("dump");
        if (dump != null && !dump.trim().isEmpty()) {
            final String[] names = dump.trim().split("\\s*,\\s*");
            say("收到按名导出指令（" + names.length + " 个片段）");
            ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    exportNamed(names, false);
                }
            }, 600);
            return;
        }
        if (i.getStringExtra("list") != null) {
            ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    exportNamed(new String[0], true);
                }
            }, 600);
            return;
        }
        String ex = i.getStringExtra("export");
        if (ex == null) return;
        final int n = "all".equals(ex) ? 999 : 3;
        say("收到导出指令（" + n + " 个片段）");
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                exportClips(n);
            }
        }, 600);
    }

    private void exportNamed(final String[] names, final boolean listOnly) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (SafSink.treeUri(MainActivity.this) == null) {
                    say("还没有授权 U 盘目录");
                    return;
                }
                List<SafSink.Item> all = SafSink.listClips(MainActivity.this);
                say("U 盘共 " + all.size() + " 段" + (listOnly ? "：" : "，按名匹配导出"));
                if (listOnly) {
                    for (SafSink.Item it : all) {
                        say("  " + it.name + "  " + (it.size / 1024 / 1024) + " MB");
                    }
                    return;
                }
                File dir = new File(getExternalFilesDir(null), "export");
                if (!dir.exists()) dir.mkdirs();
                int hit = 0;
                for (String want : names) {
                    boolean prefix = want.endsWith("*") || !want.contains(".");
                    String p = want.endsWith("*") ? want.substring(0, want.length() - 1) : want;
                    List<SafSink.Item> hits = new ArrayList<>();
                    for (SafSink.Item cand : all) {
                        if (prefix ? cand.name.startsWith(p) : cand.name.equals(want)) {
                            hits.add(cand);
                        }
                    }
                    if (hits.isEmpty()) {
                        say("  [!] 没找到 " + want);
                        continue;
                    }
                    for (SafSink.Item it : hits) {
                        File dst = new File(dir, it.name);
                        try {
                            long bytes = SafSink.importTo(MainActivity.this, it.uri, dst);
                            hit++;
                            say("  " + it.name + "  " + (bytes / 1024 / 1024) + " MB");
                        } catch (Throwable t) {
                            say("[!] " + it.name + " -> " + t);
                        }
                    }
                }
                say("按名导出完成，" + hit + " 个 → " + dir.getAbsolutePath());
            }
        }, "exportNamed").start();
    }

    private void exportClips(final int limit) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (SafSink.treeUri(MainActivity.this) == null) {
                    say("还没有授权 U 盘目录");
                    return;
                }
                List<SafSink.Item> all = SafSink.listClips(MainActivity.this);
                if (all.isEmpty()) {
                    say("U 盘里没有 " + RecService.CLIP_PREFIX + " 片段");
                    return;
                }
                File dir = new File(getExternalFilesDir(null), "export");
                if (!dir.exists()) dir.mkdirs();
                int n = Math.min(limit, all.size());
                say("U 盘共 " + all.size() + " 段，导出最新 " + n + " 段");
                for (int k = all.size() - n; k < all.size(); k++) {
                    SafSink.Item it = all.get(k);
                    File dst = new File(dir, it.name);
                    try {
                        long bytes = SafSink.importTo(MainActivity.this, it.uri, dst);
                        say("  " + it.name + "  " + (bytes / 1024 / 1024) + " MB");
                    } catch (Throwable t) {
                        say("[!] " + it.name + " -> " + t);
                    }
                }
                say("导出完成 → " + dir.getAbsolutePath());
            }
        }, "export").start();
    }

    // ---------------- 自绘控件 ----------------

    /**
     * 滑块 / 开关二合一。样式与 5、6 号卡一致：灰轨 + 绿色胶囊跟随白点。
     *
     * MODE_SLIDER: 可拖动，5% 一档，回调给灵敏度。
     * MODE_SWITCH: 只有两端，点一下切换。
     */
    static final class Track extends View {

        static final int MODE_SLIDER = 0;
        static final int MODE_SWITCH = 1;

        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private int mode = MODE_SLIDER;
        private float frac = 0.5f;
        private boolean on = true;
        /** 拖动时的回调：0..1。 */
        private OnFracListener listener;

        interface OnFracListener {
            void onFrac(float f, boolean done);
        }

        Track(Context c) {
            super(c);
        }

        void setMode(int m) {
            mode = m;
        }

        void setOn(boolean v) {
            if (on != v) {
                on = v;
                invalidate();
            }
        }

        void setFrac(float f) {
            f = f < 0 ? 0 : (f > 1 ? 1 : f);
            if (Math.abs(f - frac) > 0.002f) {
                frac = f;
                invalidate();
            }
        }

        void setOnFracListener(OnFracListener l) {
            listener = l;
        }

        @Override
        protected void onDraw(Canvas c) {
            final float w = getWidth(), h = getHeight();
            final float rad = h / 2f;
            final float knobR = h * 0.41f;                 // 46 -> 19
            final float usable = w - knobR * 2f;
            final float kx = knobR + usable * frac;

            p.setColor(BG_TRACK);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, rad, rad, p);

            if (on) {
                // 绿色胶囊跟随白点：固定 1.7 倍滑柄宽，两端被轨道裁掉。
                float pillW = knobR * 3.4f;
                p.setColor(GREEN);
                r.set(Math.max(0, kx - pillW / 2f), 0,
                        Math.min(w, kx + pillW / 2f), h);
                c.drawRoundRect(r, rad, rad, p);
            }

            p.setColor(Color.WHITE);
            c.drawCircle(kx, h / 2f, knobR, p);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            // 开关键：不吃触摸，交给整张卡片处理点击（点哪里都能切换）
            if (mode == MODE_SWITCH) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_MOVE: {
                    float knobR = getHeight() * 0.41f;
                    float usable = getWidth() - knobR * 2f;
                    if (usable <= 0) return true;
                    float f = (e.getX() - knobR) / usable;
                    f = f < 0 ? 0 : (f > 1 ? 1 : f);
                    setFrac(f);
                    if (listener != null) listener.onFrac(f, false);
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (listener != null) listener.onFrac(frac, true);
                    return true;
                default:
                    return super.onTouchEvent(e);
            }
        }
    }

    /** 92×46 绿/灰开关，白点靠右=开。 */
    static final class SwitchView extends View {

        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private boolean on = true;

        SwitchView(Context c) {
            super(c);
        }

        void setOn(boolean v) {
            if (on != v) {
                on = v;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            final float w = getWidth(), h = getHeight();
            final float rad = h / 2f;
            final float knobR = h * 0.41f;
            p.setColor(on ? GREEN : BG_TRACK);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, rad, rad, p);
            p.setColor(Color.WHITE);
            float kx = on ? w - knobR - (h - knobR * 2f) / 2f : knobR + (h - knobR * 2f) / 2f;
            c.drawCircle(kx, h / 2f, knobR, p);
        }
    }
}
