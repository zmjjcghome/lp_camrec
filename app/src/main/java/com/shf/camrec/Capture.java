package com.shf.camrec;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Runs the prebuilt QCARCAM client with its output pointed at a named FIFO, so
 * frames arrive as a live stream instead of a 80 MB/s file. Verified on this
 * head unit: xp_capture happily writes to a FIFO, unlike /dev/stdout where its
 * own log text would be interleaved with the frame data.
 *
 * v1.3.0: frame pump. A dedicated reader thread owns the blocking FIFO read;
 * the recorder asks for a frame with a TIMEOUT. That matters because above
 * ~60 km/h the QNX side stops feeding cam1 - with a direct blocking read the
 * whole record loop used to stall and the MP4 simply froze on its last frame.
 * Now a timeout is an explicit "no signal" event the recorder can stamp.
 *
 * Turn-signal fix: the pump must never stall the vendor client. The FIFO pipe
 * holds far less than one 4.99 MB frame, so a blocked reader stops xp_capture
 * in its write and can hold the QCARCAM buffer that the stock 360 view needs
 * when it switches to the blind-spot camera on a turn signal. Frames are
 * therefore dropped locally (oldest first) instead of applying backpressure
 * upstream.
 */
public final class Capture implements FrameSource {

    private static final int POOL = 3;

    private final Process proc;
    private final InputStream in;
    private final File fifo;
    private final Recorder.Log logSink;
    private final ArrayBlockingQueue<byte[]> free = new ArrayBlockingQueue<>(POOL);
    private final ArrayBlockingQueue<byte[]> ready = new ArrayBlockingQueue<>(POOL);
    private final Thread reader;
    private volatile boolean closed;
    private volatile boolean dead;
    /** Frames dropped because the recorder was behind (diagnostics). */
    private volatile long dropped;

    private Capture(Process proc, InputStream in, File fifo, Recorder.Log log) {
        this.proc = proc;
        this.in = in;
        this.fifo = fifo;
        this.logSink = log;
        for (int i = 0; i < POOL; i++) free.add(new byte[Recorder.FRAME_BYTES]);
        reader = new Thread(new Runnable() {
            @Override
            public void run() {
                pump();
            }
        }, "capture-reader");
        reader.setDaemon(true);
        reader.start();
    }

    public static Capture start(Context c, int cam, int fps, int seconds,
                                final Recorder.Log log) throws Exception {
        Recorder.ensureLibs(c);
        File bin = Recorder.ensureBin(c, "xp_capture");
        File fifo = new File(c.getFilesDir(), "feed.fifo");
        if (fifo.exists()) fifo.delete();

        Process mk = new ProcessBuilder("/system/bin/mkfifo", fifo.getAbsolutePath())
                .redirectErrorStream(true).start();
        if (mk.waitFor() != 0) throw new Exception("mkfifo failed");

        ProcessBuilder pb = new ProcessBuilder(
                bin.getAbsolutePath(),
                "--cam", String.valueOf(cam),
                "--fps", String.valueOf(fps),
                "--time", String.valueOf(seconds),
                "--record", fifo.getAbsolutePath());
        pb.directory(new File(c.getFilesDir(), "bin"));
        pb.redirectErrorStream(true);
        pb.environment().put("LD_LIBRARY_PATH", Recorder.libPath(c));
        pb.environment().put("TMPDIR", c.getCacheDir().getAbsolutePath());
        Process p = pb.start();

        // stdout carries the client's own chatter; if nobody drains it the pipe
        // fills up and the capture process blocks mid-stream.
        final InputStream ps = p.getInputStream();
        Thread pump = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] b = new byte[4096];
                try {
                    while (ps.read(b) >= 0) {
                        // discard
                    }
                } catch (IOException ignore) {
                }
            }
        }, "capture-log");
        pump.setDaemon(true);
        pump.start();

        // Opening the FIFO for read blocks until a writer shows up. If the client
        // dies before that (camera busy, bad params) we would hang forever, so a
        // guard thread pokes the FIFO with a throwaway O_RDWR handle: that wakes
        // the pending reader, which then sees EOF and the caller can retry.
        final InputStream[] box = new InputStream[1];
        Thread opener = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    box[0] = new FileInputStream(fifo);
                } catch (Throwable ignore) {
                }
            }
        }, "capture-open");
        opener.setDaemon(true);
        opener.start();

        Thread guard = new Thread(new Runnable() {
            @Override
            public void run() {
                long deadline = System.currentTimeMillis() + 12000;
                while (System.currentTimeMillis() < deadline) {
                    if (box[0] != null) return;
                    if (!p.isAlive()) {
                        try {
                            new java.io.RandomAccessFile(fifo, "rw").close();
                        } catch (Throwable ignore) {
                        }
                        return;
                    }
                    try {
                        Thread.sleep(150);
                    } catch (InterruptedException ignore) {
                        return;
                    }
                }
            }
        }, "capture-guard");
        guard.setDaemon(true);
        guard.start();

        try {
            opener.join(13000);
        } catch (InterruptedException ignore) {
        }
        if (box[0] == null) {
            try { p.destroy(); } catch (Throwable ignore) {}
            try { fifo.delete(); } catch (Throwable ignore) {}
            throw new Exception("FIFO 未能在 13 秒内打开（xp_capture 启动失败？）");
        }

        log.say("capture started, cam=" + cam + " fifo=" + fifo.getAbsolutePath());
        if (cam != 1) {
            log.say("[CAPTURE] 注意：FIFO 回退按 1920x1300 分帧，通道 " + cam
                    + " 若尺寸不同可能对不齐（零拷贝路径会按首帧自适应）");
        }
        return new Capture(p, new BufferedInputStream(box[0], 1 << 20), fifo, log);
    }

    // ---------------- frame pump ----------------

    private void pump() {
        while (!closed) {
            byte[] b;
            try {
                b = acquireForRead();
            } catch (InterruptedException e) {
                return;
            }
            try {
                if (!readFull(b)) {
                    dead = true;
                    return;
                }
            } catch (Throwable t) {
                dead = true;
                return;
            }
            // Never block on ready.put. If the recorder is behind, discard the
            // OLDEST queued frame and recycle it. A blocked pump immediately
            // stops draining the FIFO (the pipe holds less than one frame),
            // which blocks xp_capture mid-write and can hold the QCARCAM buffer
            // the stock 360 view is waiting for. Dropping our own frame is the
            // lesser evil; the encoder already drops when it has no input.
            if (ready.remainingCapacity() == 0) {
                byte[] stale = ready.poll();
                if (stale != null) {
                    free.offer(stale);
                    noteDrop();
                }
            }
            if (!ready.offer(b)) free.offer(b);
        }
    }

    /** Take a free frame; if none is left, recycle the oldest queued one. */
    private byte[] acquireForRead() throws InterruptedException {
        if (free.isEmpty()) {
            byte[] stale = ready.poll();
            if (stale != null) {
                free.offer(stale);
                noteDrop();
            }
        }
        return free.take();
    }

    /**
     * Log the first drop and then every 2000 so rec.log can prove whether the
     * non-blocking policy is doing its job without flooding a 1 MB file.
     */
    private void noteDrop() {
        long n = ++dropped;
        Recorder.Log l = logSink;
        if (l != null && (n == 1 || (n % 2000) == 0)) {
            l.say("[CAPTURE] 录制侧落后，已丢弃 " + n
                    + " 帧（保持 FIFO 排空，保护 360 管线）");
        }
    }

    private boolean readFull(byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    /** True when no complete frame arrived within the timeout (i.e. no signal). */
    public byte[] nextFrame(long timeoutMs) {
        try {
            return ready.poll(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            return null;
        }
    }

    @Override
    public boolean isCompact() {
        return false;
    }

    public void recycle(byte[] b) {
        if (b != null) free.offer(b);
    }

    /** Stream ended for good (EOF or client exited) - caller should reconnect. */
    public boolean isDead() {
        return dead || !proc.isAlive();
    }

    public void stop() {
        closed = true;
        try { in.close(); } catch (Throwable ignore) {}
        try { reader.interrupt(); } catch (Throwable ignore) {}
        try { proc.destroy(); } catch (Throwable ignore) {}
        try { fifo.delete(); } catch (Throwable ignore) {}
    }
}
