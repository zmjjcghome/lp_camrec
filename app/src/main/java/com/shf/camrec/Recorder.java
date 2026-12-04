package com.shf.camrec;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Sandbox plumbing shared by the recorder: unpacking the prebuilt QCARCAM
 * client, and the UYVY -> NV12 conversion.
 */
public final class Recorder {

    public static final int SRC_W = 1920;
    public static final int SRC_H = 1300;
    public static final int SRC_ROW = SRC_W * 2;             // 3840 bytes per line
    public static final int FRAME_BYTES = SRC_W * SRC_H * 2; // 4,992,000

    /** 360 composite active area sits in the top-left corner. */
    public static final int DST_W = 1280;
    public static final int DST_H = 720;
    public static final int NV12_SIZE = DST_W * DST_H * 3 / 2;

    private static final String[] LIBS = {
            "libais_client.so", "libmmosal_proprietary.so", "libuhab.so"
    };

    public interface Log {
        void say(String s);
    }

    private Recorder() {
    }

    /**
     * The prebuilt client libs are unpacked next to the binary on purpose:
     * relying on nativeLibraryDir breaks as soon as AGP keeps the .so inside
     * the APK (extractNativeLibs / useLegacyPackaging), which is exactly what
     * bit CamProbe 1.0.0 with "libais_client.so not found".
     */
    static String libPath(Context c) {
        return new File(c.getFilesDir(), "bin").getAbsolutePath()
                + ":/system/lib64:/vendor/lib64:/system/lib";
    }

    static void ensureLibs(Context c) throws Exception {
        File dir = binDir(c);
        for (String so : LIBS) {
            File f = new File(dir, so);
            if (f.exists() && f.length() > 0) continue;
            copyAsset(c, "bin/" + so, f);
            f.setReadable(true, false);
        }
    }

    static File ensureBin(Context c, String name) throws Exception {
        File f = new File(binDir(c), name);
        copyAsset(c, "bin/" + name, f);
        f.setReadable(true, true);
        f.setExecutable(true, false);
        try {
            new ProcessBuilder("/system/bin/chmod", "700", f.getAbsolutePath())
                    .redirectErrorStream(true).start().waitFor();
        } catch (Throwable ignore) {
        }
        return f;
    }

    private static File binDir(Context c) throws Exception {
        File dir = new File(c.getFilesDir(), "bin");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("mkdirs failed: " + dir);
        return dir;
    }

    private static void copyAsset(Context c, String asset, File dst) throws Exception {
        AssetManager am = c.getAssets();
        InputStream in = am.open(asset);
        OutputStream os = new FileOutputStream(dst);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        in.close();
        os.close();
    }

    /**
     * UYVY422 1920x1300 -> NV12 1280x720, top-left crop.
     * UYVY byte order per pixel pair: U  Y0  V  Y1
     */
    static void uyvyToNv12(byte[] src, byte[] dst) {
        uyvyToNv12(src, SRC_ROW, dst);
    }

    /**
     * Same conversion for the zero-copy path, where the ION helper already
     * copied only the active 1280x720 crop (packed row stride 2560).
     */
    static void uyvyToNv12Compact(byte[] src, byte[] dst) {
        uyvyToNv12(src, DST_W * 2, dst);
    }

    private static void uyvyToNv12(byte[] src, int srcRow, byte[] dst) {
        for (int y = 0; y < DST_H; y++) {
            int s = y * srcRow;
            int d = y * DST_W;
            for (int x = 0; x < DST_W; x += 2) {
                int si = s + x * 2;
                dst[d + x] = src[si + 1];
                dst[d + x + 1] = src[si + 3];
            }
        }
        for (int y = 0; y < DST_H; y += 2) {
            int s = y * srcRow;
            int d = DST_W * DST_H + (y >> 1) * DST_W;
            for (int x = 0; x < DST_W; x += 2) {
                int si = s + x * 2;
                dst[d + x] = src[si];
                dst[d + x + 1] = src[si + 2];
            }
        }
    }
}
