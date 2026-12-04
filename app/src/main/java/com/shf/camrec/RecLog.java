package com.shf.camrec;

import android.content.Context;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Mirrors the recorder log into a file. logcat's ring buffer is far too small
 * for a recorder that runs for hours, and it silently ate the evidence of the
 * first real run.
 */
final class RecLog {

    private static final long MAX_BYTES = 1024 * 1024;

    private RecLog() {
    }

    static synchronized void write(Context c, String line) {
        if (c == null) return;
        try {
            File f = new File(c.getFilesDir(), "rec.log");
            if (f.length() > MAX_BYTES) f.delete();
            FileWriter fw = new FileWriter(f, true);
            try {
                fw.write(new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                        .format(new Date()));
                fw.write(' ');
                fw.write(line);
                fw.write('\n');
            } finally {
                fw.close();
            }
        } catch (Throwable ignore) {
        }
    }

    static File file(Context c) {
        return new File(c.getFilesDir(), "rec.log");
    }
}
