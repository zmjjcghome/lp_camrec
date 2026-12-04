package com.shf.camrec;

import android.content.Context;

/**
 * 1.5.0 - which items are burned into the picture.
 *
 * The user asked for the overlay to be switchable: in the 12-card UI, card 8
 * controls 速度 / 时间 / 坐标 for the driving view and card 7 controls 时间 /
 * 坐标 for the sentry quad view. Those are two independent sets - a clip
 * recorded while driving never carries sentry labels, so one shared flag would
 * be wrong.
 *
 * Kept as plain volatile statics (like RecService.gateEnabled) so the recorder
 * worker reads them without touching SharedPreferences on every frame; the UI
 * writes both the static and the preference.
 */
final class OsdPrefs {

    static final String PREF = "camrec";
    static final String K_DRIVE_SPEED = "osd_drive_speed";
    static final String K_DRIVE_TIME = "osd_drive_time";
    static final String K_DRIVE_GPS = "osd_drive_gps";
    static final String K_SENTRY_TIME = "osd_sentry_time";
    static final String K_SENTRY_GPS = "osd_sentry_gps";

    /** 行车（非四宫格）左下信息条。 */
    static volatile boolean driveSpeed = true;
    static volatile boolean driveTime = true;
    static volatile boolean driveGps = true;
    /** 哨兵四宫格前视格底部那一行。方位标签是固定的，不做开关。 */
    static volatile boolean sentryTime = true;
    static volatile boolean sentryGps = true;

    private OsdPrefs() {
    }

    static void load(Context c) {
        android.content.SharedPreferences p =
                c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        driveSpeed = p.getBoolean(K_DRIVE_SPEED, true);
        driveTime = p.getBoolean(K_DRIVE_TIME, true);
        driveGps = p.getBoolean(K_DRIVE_GPS, true);
        sentryTime = p.getBoolean(K_SENTRY_TIME, true);
        sentryGps = p.getBoolean(K_SENTRY_GPS, true);
    }

    static void set(Context c, String key, boolean v) {
        switch (key) {
            case K_DRIVE_SPEED: driveSpeed = v; break;
            case K_DRIVE_TIME: driveTime = v; break;
            case K_DRIVE_GPS: driveGps = v; break;
            case K_SENTRY_TIME: sentryTime = v; break;
            case K_SENTRY_GPS: sentryGps = v; break;
            default: return;
        }
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putBoolean(key, v).apply();
    }

    static boolean get(String key) {
        switch (key) {
            case K_DRIVE_SPEED: return driveSpeed;
            case K_DRIVE_TIME: return driveTime;
            case K_DRIVE_GPS: return driveGps;
            case K_SENTRY_TIME: return sentryTime;
            case K_SENTRY_GPS: return sentryGps;
            default: return false;
        }
    }

    /** Chinese label for the log line. */
    static String name(String key) {
        switch (key) {
            case K_DRIVE_SPEED: return "行车·速度";
            case K_DRIVE_TIME: return "行车·时间";
            case K_DRIVE_GPS: return "行车·坐标";
            case K_SENTRY_TIME: return "哨兵·时间";
            case K_SENTRY_GPS: return "哨兵·坐标";
            default: return key;
        }
    }
}
