package com.shf.camrec;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;
import android.util.Log;

import java.util.Locale;

/**
 * Live vehicle speed from GNSS (LocationManager.GPS_PROVIDER).
 *
 * WHY NOT ADB (1.3.0 post-mortem - do not reintroduce):
 * 1.3.0 read the speed by speaking the ADB wire protocol to the head unit's own
 * adbd on 127.0.0.1:5555, because "dumpsys" needs a signature-level DUMP
 * permission that a normal app UID does not have. The catch: an in-app RSA key
 * is an UNKNOWN host to adbd, so adbd raises the system
 * "Allow USB debugging?" dialog (com.android.systemui/UsbDebuggingActivity).
 * That dialog pauses our Activity, but the 1 Hz poller thread keeps reconnecting,
 * so every tap on OK/Cancel was followed by a fresh dialog - an unstoppable
 * pop-up loop. "Always allow" did not settle it on this ROM either.
 *
 * GNSS is the correct source: no shell identity, no authorization dialog, no
 * change to any vehicle setting. Location.getSpeed() is ground speed (m/s) and
 * tracks the speedometer within ~1%. It needs only the normal runtime location
 * permission, granted once in our own UI.
 *
 * STRICT BOUNDARY preserved: this class only READS the location fix. No
 * settings write, no pm/appops/wm, no socket, no root.
 */
public final class SpeedSource {

    private static final String TAG = "CamRec";

    /** km/h; NaN means "no usable fix yet". */
    public static volatile double speed = Double.NaN;
    /** Horizontal accuracy of the last fix, metres. */
    public static volatile float accuracy = Float.NaN;
    /** WGS-84 position of the last fix; NaN = no fix. */
    public static volatile double lat = Double.NaN;
    public static volatile double lon = Double.NaN;
    /** Wall clock of the last accepted fix. */
    public static volatile long lastOkMs;
    /** Number of fixes accepted since start(). */
    public static volatile long samples;
    /** Human-readable channel state for the UI. */
    public static volatile String status = "未启动";
    public static volatile boolean permissionOk;
    public static volatile boolean providerOn;

    private static final Object LOCK = new Object();
    private static int refs;
    private static boolean running;
    private static LocationManager lm;
    private static Listener listener;
    private static Context appCtx;
    private static double prevSpeed = Double.NaN;

    private SpeedSource() {
    }

    /** Reference-counted so the UI and the recorder share ONE GNSS request. */
    public static void acquire(Context c) {
        final Context app = c.getApplicationContext();
        synchronized (LOCK) {
            appCtx = app;
            refs++;
            if (running) return;
            running = true;
            start(app);
        }
    }

    public static void release() {
        synchronized (LOCK) {
            if (refs > 0) refs--;
            if (refs <= 0) {
                refs = 0;
                if (running) {
                    running = false;
                    stop();
                }
            }
        }
    }

    public static boolean hasPermission(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** True when a fresh fix arrived within the last 5 seconds. */
    public static boolean fresh() {
        return lastOkMs > 0 && System.currentTimeMillis() - lastOkMs < 5000;
    }

    public static String speedText() {
        if (!fresh() || Double.isNaN(speed)) return "--";
        return String.format(Locale.US, "%d", (int) Math.round(speed));
    }

    /** e.g. "精度 3.2 m" or "--" when no fix / no accuracy. */
    public static String accuracyText() {
        if (!fresh() || Float.isNaN(accuracy)) return "--";
        return String.format(Locale.US, "%.1f m", accuracy);
    }

    /**
     * The coordinate line burned into the picture: "北纬31.2304 东经121.4737".
     *
     * 4 decimals is ~11 m, which is far finer than the frame size can show and
     * keeps the line inside the 585 px driving strip (5 decimals overflows it).
     * The hemisphere words follow the sign, so the same code is already correct
     * for 南纬 / 西经 - nothing to change when the car leaves the country.
     */
    public static String coordText() {
        if (!fresh() || Double.isNaN(lat) || Double.isNaN(lon)) return "--";
        return String.format(Locale.US, "%s%.4f %s%.4f",
                lat < 0 ? "南纬" : "北纬", Math.abs(lat),
                lon < 0 ? "西经" : "东经", Math.abs(lon));
    }

    // ---------------- internals ----------------

    private static void start(Context app) {
        lm = (LocationManager) app.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) {
            status = "本机无定位服务";
            return;
        }
        if (!hasPermission(app)) {
            permissionOk = false;
            status = "未授予定位权限";
            Log.w(TAG, "no location permission");
            return;
        }
        permissionOk = true;
        try {
            providerOn = lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
        } catch (Throwable t) {
            providerOn = false;
        }

        // Seed with the last known fix so the UI does not sit at "--" for a
        // minute after a warm start. Anything older than 60 s is stale.
        try {
            Location last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last != null && System.currentTimeMillis() - last.getTime() < 60_000L) {
                accept(last);
            }
        } catch (Throwable ignore) {
        }

        try {
            listener = new Listener();
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f,
                    listener, Looper.getMainLooper());
            status = providerOn ? "定位中" : "GPS 已关闭";
            Log.i(TAG, "gnss updates requested, providerOn=" + providerOn);
        } catch (SecurityException se) {
            status = "定位权限被拒绝";
            Log.w(TAG, "requestLocationUpdates denied: " + se);
        } catch (Throwable t) {
            status = "定位启动失败: " + t.getClass().getSimpleName();
            Log.w(TAG, "requestLocationUpdates failed: " + t);
        }
    }

    private static void stop() {
        if (lm != null && listener != null) {
            try {
                lm.removeUpdates(listener);
            } catch (Throwable ignore) {
            }
        }
        listener = null;
        lm = null;
        status = "已停止";
    }

    private static void accept(Location loc) {
        // hasSpeed() is false for cell/wifi fixes and for GPS fixes without a
        // Doppler solution; report NaN rather than a fake 0.
        float v = loc.hasSpeed() ? loc.getSpeed() : Float.NaN;
        double kmh = Float.isNaN(v) ? Double.NaN : v * 3.6d;
        double prev = prevSpeed;
        speed = kmh;
        accuracy = loc.hasAccuracy() ? loc.getAccuracy() : Float.NaN;
        lat = loc.getLatitude();
        lon = loc.getLongitude();
        lastOkMs = System.currentTimeMillis();
        samples++;
        status = "正常";
        if (!Double.isNaN(kmh)) {
            logCrossings(prev, kmh);
            prevSpeed = kmh;
        }
    }

    /** Threshold timeline - the real target is where the AVM source cuts out. */
    private static void logCrossings(double prev, double now) {
        if (Double.isNaN(prev) || appCtx == null) return;
        double[] marks = {10, 30, 50, 55, 60, 65};
        for (double m : marks) {
            if (prev <= m && now > m) {
                RecLog.write(appCtx, String.format(Locale.US,
                        "[SPEED] 上穿 %.0f → %.1f km/h", m, now));
            } else if (prev >= m && now < m) {
                RecLog.write(appCtx, String.format(Locale.US,
                        "[SPEED] 下穿 %.0f → %.1f km/h", m, now));
            }
        }
    }

    private static final class Listener implements LocationListener {

        @Override
        public void onLocationChanged(Location location) {
            if (location != null) accept(location);
        }

        @Override
        public void onStatusChanged(String provider, int st, Bundle extras) {
        }

        @Override
        public void onProviderEnabled(String provider) {
            providerOn = true;
            status = "定位中";
        }

        @Override
        public void onProviderDisabled(String provider) {
            providerOn = false;
            status = "GPS 已关闭";
        }
    }
}
