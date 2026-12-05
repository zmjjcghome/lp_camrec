package com.shf.camrec;

import android.content.Context;

import java.io.File;
import java.io.FileWriter;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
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

    /**
     * Last {@code maxBytes} bytes of the log, cut at a line break so the
     * 「查看日志」window never shows a half line / half UTF-8 char.
     *
     * 主界面每 1.2 秒调用一次，所以这里必须便宜：直接从文件末尾 seek，
     * 只读需要的字节，不解码整个最多 1 MB 的文件。
     */
    static synchronized String tail(Context c, int maxBytes) {
        if (c == null) return "";
        File f = file(c);
        long len = f.length();
        if (len <= 0) return "";
        int want = (int) Math.min(len, Math.max(2048, maxBytes));
        byte[] buf = new byte[want];
        int got = 0;
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(len - want);
            while (got < want) {
                int n = raf.read(buf, got, want - got);
                if (n <= 0) break;
                got += n;
            }
        } catch (Throwable t) {
            return "";
        }
        int from = 0;
        if (len > want) {
            // 起点落在某行中间：跳到第一个换行之后（'\n' 是 ASCII，按字节找安全）。
            from = -1;
            for (int i = 0; i < got; i++) {
                if (buf[i] == '\n') {
                    from = i + 1;
                    break;
                }
            }
            if (from < 0) return "";
        }
        return new String(buf, from, got - from, StandardCharsets.UTF_8);
    }

    /** Empties the log file —— 「查看日志」窗口里的「清空」按钮用。 */
    static synchronized boolean clear(Context c) {
        if (c == null) return false;
        try {
            return file(c).delete();
        } catch (Throwable t) {
            return false;
        }
    }
}
