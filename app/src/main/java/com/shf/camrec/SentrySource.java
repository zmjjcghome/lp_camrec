package com.shf.camrec;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.util.Locale;

/**
 * Reads whether the head unit is in sentry (Sentinel) mode.
 *
 * <p>This is NOT a guess based on pixels. The stock dashcam
 * ({@code com.leapmotor.driverecord}) keeps the sentry state in
 * {@link Settings.Global} and reads it back from there itself, so the same
 * keys are a first-class source for us. Reading Settings.Global needs no
 * permission at all (writing would need WRITE_SECURE_SETTINGS), and it also
 * works while we are a background service.
 *
 * <p>Several keys exist and their exact semantics differ:
 * <ul>
 *   <li>{@code MMI_SENTINEL_MODE} - sentry mode switch, set from Settings &gt; Scenes</li>
 *   <li>{@code MMI_SENTINEL_START} - sentry service started flag (already 1 when idle,
 *       so it is recorded but deliberately NOT used for the decision)</li>
 *   <li>{@code MMI_SENTINEL_AVAILABLE} - availability/self-check result</li>
 *   <li>{@code strCarSentinelMode} - vehicle signal mirrored into settings</li>
 *   <li>{@code camera_parking_capture} / {@code parking_video_state} - the 360
 *       app's own parking capture state</li>
 * </ul>
 *
 * <p>Because the mapping is not documented anywhere, all of them are read and
 * logged verbatim. Every change is written to rec.log so a single lock/unlock
 * cycle is enough to tell which key actually flips.
 */
final class SentrySource {

    static final String K_MODE = "MMI_SENTINEL_MODE";
    static final String K_START = "MMI_SENTINEL_START";
    static final String K_AVAILABLE = "MMI_SENTINEL_AVAILABLE";
    static final String K_STR_CAR = "strCarSentinelMode";
    static final String K_PARK_CAP = "camera_parking_capture";
    static final String K_PARK_VID = "parking_video_state";

    private static final String[] KEYS = {
            K_MODE, K_START, K_AVAILABLE, K_STR_CAR, K_PARK_CAP, K_PARK_VID
    };

    /** True when the head unit reports sentry mode as engaged. */
    static volatile boolean on;
    /** Raw values, kept for the UI and the log. -999 = missing / unreadable. */
    static volatile int mode = -999;
    static volatile int start = -999;
    static volatile int available = -999;
    static volatile int strCar = -999;
    static volatile int parkCap = -999;
    static volatile int parkVid = -999;

    private static ContentObserver observer;
    private static Recorder.Log logSink;

    private SentrySource() {
    }

    /** Starts observing. Safe to call repeatedly. */
    static void register(Context c, Recorder.Log log) {
        if (c == null) return;
        logSink = log;
        refresh(c);
        if (observer != null) return;
        observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override
            public void onChange(boolean selfChange) {
                // No context captured on purpose: keep the observer cheap, the
                // service re-registers on every start anyway.
                dirty = true;
            }
        };
        try {
            ContentResolver cr = c.getContentResolver();
            for (String k : KEYS) {
                cr.registerContentObserver(Settings.Global.getUriFor(k), false, observer);
            }
            say("[SENTRY] 开始监听哨兵状态：" + raw());
        } catch (Throwable t) {
            say("[SENTRY] 监听注册失败: " + t);
        }
    }

    static void unregister(Context c) {
        if (observer == null) return;
        try {
            if (c != null) c.getContentResolver().unregisterContentObserver(observer);
        } catch (Throwable ignore) {
        }
        observer = null;
        logSink = null;
    }

    private static volatile boolean dirty;

    /** Called from the service loop; cheap when nothing changed. */
    static void poll(Context c) {
        if (!dirty) return;
        dirty = false;
        refresh(c);
    }

    static void refresh(Context c) {
        if (c == null) return;
        ContentResolver cr = c.getContentResolver();
        int m = read(cr, K_MODE);
        int s = read(cr, K_START);
        int a = read(cr, K_AVAILABLE);
        int sc = read(cr, K_STR_CAR);
        int pc = read(cr, K_PARK_CAP);
        int pv = read(cr, K_PARK_VID);

        boolean changed = m != mode || s != start || a != available
                || sc != strCar || pc != parkCap || pv != parkVid;
        mode = m;
        start = s;
        available = a;
        strCar = sc;
        parkCap = pc;
        parkVid = pv;

        // START alone is not the switch: it already reads 1 while parked and
        // unlocked, so including it would latch sentry mode on forever.
        boolean now = m > 0 || sc > 0 || pc > 0 || pv > 0;
        boolean flipped = now != on;
        on = now;

        if (changed || flipped) {
            say("[SENTRY] " + (on ? "哨兵模式=开" : "哨兵模式=关")
                    + (flipped ? "（状态翻转）" : "  ") + " " + raw());
        }
    }

    private static int read(ContentResolver cr, String key) {
        try {
            String v = Settings.Global.getString(cr, key);
            if (v == null) return -999;
            v = v.trim();
            if (v.isEmpty()) return -999;
            return Integer.parseInt(v);
        } catch (Throwable t) {
            return -999;
        }
    }

    static String raw() {
        return String.format(Locale.US,
                "MODE=%d START=%d AVAIL=%d strCar=%d parkCap=%d parkVid=%d",
                mode, start, available, strCar, parkCap, parkVid);
    }

    static String name() {
        return on ? "哨兵模式开" : "哨兵模式关";
    }

    private static void say(String s) {
        Recorder.Log l = logSink;
        if (l != null) l.say(s);
    }
}
