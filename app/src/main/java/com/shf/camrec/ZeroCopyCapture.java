package com.shf.camrec;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Zero-copy cam1 consumer for {@code xp_capture --socket}.
 *
 * <p>xp_capture allocates five 4,992,000-byte ION buffers per camera and sends
 * their file descriptors to the first Unix-socket client together with a
 * 240-byte handshake (SCM_RIGHTS, one sendmsg). It then sends one 36-byte
 * message per captured frame:
 *
 * <pre>
 * offset  size  field
 *      0     4  magic (same value as the handshake)
 *      4     4  type (3 = frame ready)
 *      8     4  camera id
 *     12     4  buffer index (0..4)
 *     16     4  format
 *     20     4  width  (1920)
 *     24     4  height (1300)
 *     28     8  timestamp
 * </pre>
 *
 * <p>Handshake: magic, version (2), channels, fd count, then per-channel
 * descriptors. The FDs arrive in channel-major order, five per camera.
 *
 * <p>Only the 1280x720 active 360 area at the top-left of the 1920x1300 UYVY
 * frame is copied out, immediately after the message arrives, so xp_capture
 * can recycle its ION buffer while the recorder converts and encodes the
 * private copy. This removes the 5 MB FIFO write + 5 MB FIFO read per frame
 * and, more importantly, the FIFO backpressure that could stall
 * xp_capture/QCARCAM.
 */
final class ZeroCopyCapture implements FrameSource {

    private static final int HANDOFF_BYTES = 0xF0;      // 240, from xp_capture main.c
    private static final int HANDOFF_VERSION = 2;
    private static final int FRAME_MSG_BYTES = 0x24;    // 36

    private static final int MSG_MAGIC = 0;
    private static final int MSG_TYPE = 4;
    private static final int MSG_CAMERA = 8;
    private static final int MSG_BUFFER = 12;
    private static final int MSG_FORMAT = 16;
    private static final int MSG_WIDTH = 20;
    private static final int MSG_HEIGHT = 24;
    private static final int MSG_TIMESTAMP = 28;
    private static final int MSG_TYPE_FRAME = 3;

    /** Handshake timeout after connect(). */
    private static final int HANDOFF_TIMEOUT_MS = 3000;
    /** Max time to wait for the socket to appear after process start. */
    private static final long CONNECT_TIMEOUT_MS = 15000L;
    /** Frames kept for the worker; the reader drops the oldest when full. */
    private static final int POOL = 3;
    private static final int COMPACT_ROW = Recorder.DST_W * 2;                  // 2560
    private static final int COMPACT_BYTES = Recorder.DST_W * Recorder.DST_H * 2; // 1,843,200

    private final Process proc;
    private final LocalSocket socket;
    private final InputStream in;
    private final File socketFile;
    private final Recorder.Log log;
    private final long[] mapAddr;
    private final FileInputStream[] fdStreams;
    private final int magic;

    /** 1.5.7：映射长度与帧几何以首帧消息为准（不再写死 4,992,000 / 1920x1300）。 */
    private volatile long mapLen;
    private int frameW = -1;
    private int frameH = -1;

    private final byte[] msgBytes = new byte[FRAME_MSG_BYTES];
    private final ByteBuffer msg = ByteBuffer.allocate(FRAME_MSG_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN);
    /** Reader -> worker queue. The reader drops the oldest when full. */
    private final ArrayBlockingQueue<byte[]> ready = new ArrayBlockingQueue<>(POOL);
    /** Worker -> reader recycle pool. */
    private final ArrayBlockingQueue<byte[]> free = new ArrayBlockingQueue<>(POOL);
    /** Serialises the native row copy against unmap in stop(). */
    private final Object mapLock = new Object();
    private final Thread reader;

    private volatile boolean closed;
    private volatile boolean dead;
    /** Volatile so start() can wait for the first successfully copied frame. */
    private volatile int frames;
    private int skipped;
    private long dropped;

    private ZeroCopyCapture(Process proc, LocalSocket socket, InputStream in,
                            File socketFile, Recorder.Log log, long[] mapAddr,
                            FileInputStream[] fdStreams, int magic) {
        this.proc = proc;
        this.socket = socket;
        this.in = in;
        this.socketFile = socketFile;
        this.log = log;
        this.mapAddr = mapAddr;
        this.fdStreams = fdStreams;
        this.magic = magic;
        for (int i = 0; i < POOL; i++) {
            free.add(new byte[COMPACT_BYTES]);
        }
        reader = new Thread(new Runnable() {
            @Override
            public void run() {
                readLoop();
            }
        }, "zerocopy-reader");
        reader.setDaemon(true);
    }

    /** Called after construction so the object is fully published. */
    private void startReader() {
        reader.start();
    }

    static ZeroCopyCapture start(Context c, int cam, int fps, int seconds,
                                 Recorder.Log log) throws Exception {
        Recorder.ensureLibs(c);
        File bin = Recorder.ensureBin(c, "xp_capture");
        File sockFile = new File(c.getFilesDir(), "camrec.sock");
        if (sockFile.exists() && !sockFile.delete() && log != null) {
            log.say("[CAPTURE] 旧 socket 删除失败: " + sockFile);
        }

        Process proc = null;
        LocalSocket sock = null;
        InputStream in = null;
        long[] maps = null;
        FileInputStream[] streams = null;
        FileDescriptor[] fds = null;
        int wrapped = 0;
        ZeroCopyCapture z = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    bin.getAbsolutePath(),
                    "--cam", String.valueOf(cam),
                    "--fps", String.valueOf(fps),
                    "--time", String.valueOf(seconds),
                    "--socket", sockFile.getAbsolutePath());
            pb.directory(new File(c.getFilesDir(), "bin"));
            pb.redirectErrorStream(true);
            pb.environment().put("LD_LIBRARY_PATH", Recorder.libPath(c));
            pb.environment().put("TMPDIR", c.getCacheDir().getAbsolutePath());
            proc = pb.start();
            drainStdout(proc);

            sock = connect(proc, sockFile);
            sock.setSoTimeout(HANDOFF_TIMEOUT_MS);
            in = sock.getInputStream();

            byte[] handoff = new byte[HANDOFF_BYTES];
            fds = readHandoff(in, sock, handoff);
            ByteBuffer hb = ByteBuffer.wrap(handoff).order(ByteOrder.LITTLE_ENDIAN);
            int magic = hb.getInt(MSG_MAGIC);
            int version = hb.getInt(4);
            int channels = hb.getInt(8);
            int nfds = hb.getInt(12);
            if (version != HANDOFF_VERSION) {
                throw new IOException("协议版本 " + version + "，期望 " + HANDOFF_VERSION);
            }
            if (channels != 1) {
                throw new IOException("当前只支持单通道，服务端 channels=" + channels);
            }
            if (nfds <= 0 || nfds > 16) {
                throw new IOException("非法 FD 数 " + nfds);
            }
            if (fds == null || fds.length < nfds) {
                throw new IOException("只收到 " + (fds == null ? 0 : fds.length)
                        + " 个 FD，期望 " + nfds);
            }
            maps = new long[nfds];
            streams = new FileInputStream[nfds];
            for (int i = 0; i < nfds; i++) {
                // 1.5.7 通道可切换：先只接管 fd，mmap 等首帧消息拿到真实
                // w/h 再做（写死 4,992,000 的映射长度在其它通道上可能超长失败）。
                streams[i] = new FileInputStream(fds[i]);
                wrapped++;
            }
            // Close any fds beyond what the handshake declared.
            for (int i = nfds; i < fds.length; i++) {
                closeFdQuietly(fds[i]);
            }
            wrapped = fds.length;
            // The reader thread uses a blocking recvmsg; frame absence is
            // signalled by the ready-queue timeout in nextFrame(), not by an
            // ambiguous EAGAIN from LocalSocket.
            sock.setSoTimeout(0);

            if (log != null) {
                log.say("[CAPTURE] 零拷贝已连接: " + sockFile.getName()
                        + " cam=" + cam + " fds=" + nfds
                        + "（ION FD，无 FIFO；首帧再定几何）");
            }
            ZeroCopyCapture zc = new ZeroCopyCapture(proc, sock, in, sockFile, log,
                    maps, streams, magic);
            z = zc;
            zc.startReader();

            // Handshake success is not enough: make sure the first frame
            // actually parses, maps and copies. A protocol/layout mismatch falls
            // back to the FIFO instead of recording a black screen forever.
            long firstDeadline = System.currentTimeMillis() + 2000L;
            while (zc.frames == 0 && System.currentTimeMillis() < firstDeadline
                    && !zc.isDead()) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ie) {
                    break;
                }
            }
            if (zc.frames == 0) {
                zc.stop();
                throw new IOException("零拷贝首帧超时（服务端可能未发送有效帧，或该通道无画面）");
            }
            return zc;
        } catch (Throwable t) {
            if (z != null) z.stop();
            closeQuietly(in);
            closeQuietly(sock);
            if (proc != null) {
                try { proc.destroy(); } catch (Throwable ignore) { }
            }
            unmapQuietly(maps, streams);
            if (fds != null) {
                for (int i = wrapped; i < fds.length; i++) {
                    closeFdQuietly(fds[i]);
                }
            }
            try { sockFile.delete(); } catch (Throwable ignore) { }
            if (t instanceof Exception) throw (Exception) t;
            throw new Exception("零拷贝取流初始化失败", t);
        }
    }

    // ---------------- process / handshake helpers ----------------

    private static LocalSocket connect(Process proc, File sockFile) throws IOException {
        long deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS;
        IOException last = null;
        while (System.currentTimeMillis() < deadline) {
            LocalSocket s = new LocalSocket();
            try {
                s.connect(new LocalSocketAddress(sockFile.getAbsolutePath(),
                        LocalSocketAddress.Namespace.FILESYSTEM));
                return s;
            } catch (IOException e) {
                last = e;
                try { s.close(); } catch (Throwable ignore) { }
                if (!proc.isAlive()) {
                    throw new IOException("xp_capture 启动失败/已退出", e);
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                    throw new IOException("连接被中断", ie);
                }
            }
        }
        throw new IOException("连接 " + sockFile + " 超时", last);
    }

    /**
     * Read the 240-byte handshake and collect the SCM_RIGHTS FDs. The fds are
     * attached to the first recvmsg of the stream, so they must be harvested
     * after every read until the whole iovec has been consumed.
     */
    private static FileDescriptor[] readHandoff(InputStream in, LocalSocket sock,
                                                byte[] out) throws IOException {
        FileDescriptor[] fds = null;
        try {
            int off = 0;
            while (off < out.length) {
                int n = in.read(out, off, out.length - off);
                if (n <= 0) throw new IOException("握手期间 socket 关闭");
                off += n;
                FileDescriptor[] got = sock.getAncillaryFileDescriptors();
                if (got != null && got.length > 0) fds = got;
            }
            return fds;
        } catch (IOException e) {
            if (fds != null) {
                for (FileDescriptor fd : fds) closeFdQuietly(fd);
            }
            throw e;
        }
    }

    /** xp_capture writes its own chatter to stdout; keep the pipe drained. */
    private static void drainStdout(final Process proc) {
        final InputStream ps = proc.getInputStream();
        Thread t = new Thread(new Runnable() {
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
        t.setDaemon(true);
        t.start();
    }

    private static void closeQuietly(InputStream s) {
        if (s != null) {
            try { s.close(); } catch (Throwable ignore) { }
        }
    }

    private static void closeQuietly(LocalSocket s) {
        if (s != null) {
            try { s.close(); } catch (Throwable ignore) { }
        }
    }

    private static void closeFdQuietly(FileDescriptor fd) {
        if (fd != null) {
            try { new FileInputStream(fd).close(); } catch (Throwable ignore) { }
        }
    }

    /**
     * 1.5.7: 映射现在由读线程在首帧消息之后按真实 w/h 建立，并由 {@link #stop()}
     * 按 {@code mapLen} 反映射、随手把 {@code mapAddr} 清零。走到这里时指针
     * 基本已经是 0（映射到一半的情况 ensureMapped 自己清过了），所以这里只清
     * 引用 —— 绝不拿一个猜的长度去 munmap，那会把别的映射踩坏。
     */
    private static void unmapQuietly(long[] maps, FileInputStream[] streams) {
        if (maps != null) {
            for (int i = 0; i < maps.length; i++) maps[i] = 0;
        }
        if (streams != null) {
            for (FileInputStream fis : streams) {
                if (fis != null) {
                    try { fis.close(); } catch (Throwable ignore) { }
                }
            }
        }
    }

    // ---------------- FrameSource ----------------

    @Override
    public byte[] nextFrame(long timeoutMs) {
        if (closed) return null;
        try {
            return ready.poll(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            return null;
        }
    }

    /**
     * Reader thread: always drain the 36-byte socket messages and copy the
     * active crop into a private buffer immediately. The queue never blocks
     * the reader; when the worker is behind, the OLDEST queued frame is
     * dropped. This keeps xp_capture's per-frame send() from ever backing
     * up, which is the whole point of the zero-copy path.
     */
    private void readLoop() {
        try {
            while (!closed) {
                if (!readMessage()) {
                    dead = true;
                    return;
                }

                msg.clear();
                msg.put(msgBytes, 0, FRAME_MSG_BYTES);
                msg.flip();
                int m = msg.getInt(MSG_MAGIC);
                int type = msg.getInt(MSG_TYPE);
                int camera = msg.getInt(MSG_CAMERA);
                int buffer = msg.getInt(MSG_BUFFER);
                int format = msg.getInt(MSG_FORMAT);
                int w = msg.getInt(MSG_WIDTH);
                int h = msg.getInt(MSG_HEIGHT);
                long ts = msg.getLong(MSG_TIMESTAMP);

                if (m != magic || type != MSG_TYPE_FRAME
                        || buffer < 0 || buffer >= mapAddr.length
                        || w < Recorder.DST_W || h < Recorder.DST_H) {
                    skipped++;
                    if (skipped == 1 && log != null) {
                        log.say("[CAPTURE] 忽略异常帧消息 magic=0x"
                                + Integer.toHexString(m) + " type=" + type
                                + " cam=" + camera + " buf=" + buffer
                                + " " + w + "x" + h + "（至少要 "
                                + Recorder.DST_W + "x" + Recorder.DST_H + "）");
                    }
                    continue;
                }
                // 1.5.7 通道可切换：几何以首帧消息为准（默认通道是 1920x1300，
                // 别的通道可能是 1280x720 之类），所以 ION/mmap 放到这里按真实
                // 大小做，copyRows 的行宽也跟着通道走。
                if (!ensureMapped(w, h, format)) {
                    if (!closed) dead = true;
                    return;
                }

                byte[] dst = acquireForCopy();
                synchronized (mapLock) {
                    if (closed) {
                        free.offer(dst);
                        return;
                    }
                    long addr = mapAddr[buffer];
                    if (addr <= 0) {
                        free.offer(dst);
                        dead = true;
                        return;
                    }
                    int rc = IonMapper.copyRows(addr, dst, Recorder.DST_H,
                            w * 2, COMPACT_ROW, COMPACT_ROW);
                    if (rc != 0) {
                        free.offer(dst);
                        dead = true;
                        return;
                    }
                }

                if (ready.remainingCapacity() == 0) {
                    byte[] stale = ready.poll();
                    if (stale != null) {
                        free.offer(stale);
                        noteDrop();
                    }
                }
                if (!ready.offer(dst)) {
                    free.offer(dst);
                    continue;
                }

                frames++;
                if (frames == 1 && log != null) {
                    log.say("[CAPTURE] 零拷贝首帧: cam=" + camera + " buf=" + buffer
                            + " format=" + format + " " + w + "x" + h + " ts=" + ts);
                }
            }
        } catch (Throwable t) {
            if (!closed) dead = true;
        }
    }

    /**
     * 1.5.7 首帧到达后才知道这一路通道的真实几何：按 w*h*2 逐个 mmap ION fd。
     *
     * <p>为什么不在握手时就映射：原来的代码按默认通道写死 4,992,000 字节，
     * 换到 1280x720 之类的通道时 ION 会拒绝「映射长度大于缓冲区」，取流直接失败。
     * 现在映射长度随通道走，只有 w/h 变小到裁不出 1280x720 才拒绝。
     */
    private boolean ensureMapped(int w, int h, int format) throws IOException {
        if (mapLen > 0) {
            if (w != frameW || h != frameH) {
                skipped++;
                if (skipped == 1 && log != null) {
                    log.say("[CAPTURE] 帧几何从 " + frameW + "x" + frameH
                            + " 变成 " + w + "x" + h + "，按首帧继续取流");
                }
            }
            return true;
        }
        final long bytes = (long) w * h * 2L;
        synchronized (mapLock) {
            if (closed) return false;
            for (int i = 0; i < mapAddr.length; i++) {
                long addr = IonMapper.mapFd(fdStreams[i].getFD(), bytes);
                if (addr <= 0) {
                    for (int j = 0; j < i; j++) {
                        long a = mapAddr[j];
                        mapAddr[j] = 0;
                        if (a > 0) {
                            try { IonMapper.unmap(a, bytes); } catch (Throwable ignore) { }
                        }
                    }
                    if (log != null) {
                        log.say("[CAPTURE] mmap ION fd[" + i + "] 失败（"
                                + w + "x" + h + "=" + bytes + "B）");
                    }
                    return false;
                }
                mapAddr[i] = addr;
            }
            frameW = w;
            frameH = h;
            mapLen = bytes;
        }
        if (log != null) {
            log.say("[CAPTURE] 首帧几何 " + w + "x" + h + " format=" + format
                    + " 每帧=" + bytes + "B，已映射 " + mapAddr.length + " 个 ION FD");
        }
        return true;
    }

    /** Read exactly one frame message; false on EOF. */
    private boolean readMessage() throws IOException {
        int off = 0;
        while (off < FRAME_MSG_BYTES) {
            int n = in.read(msgBytes, off, FRAME_MSG_BYTES - off);
            if (n <= 0) return false;
            off += n;
        }
        return true;
    }

    /** Take a copy buffer; if none is free, recycle the oldest queued frame. */
    private byte[] acquireForCopy() throws InterruptedException {
        if (free.isEmpty()) {
            byte[] stale = ready.poll();
            if (stale != null) {
                free.offer(stale);
                noteDrop();
            }
        }
        return free.take();
    }

    private void noteDrop() {
        long n = ++dropped;
        if (log != null && (n == 1 || (n % 2000) == 0)) {
            log.say("[CAPTURE] 零拷贝录制侧落后，已丢弃 " + n
                    + " 帧（读线程继续排空 socket）");
        }
    }

    @Override
    public void recycle(byte[] frame) {
        if (frame != null && frame.length == COMPACT_BYTES) {
            free.offer(frame);
        }
    }

    @Override
    public boolean isDead() {
        return dead || closed || !proc.isAlive();
    }

    @Override
    public boolean isCompact() {
        return true;
    }

    @Override
    public void stop() {
        closed = true;
        closeQuietly(in);
        closeQuietly(socket);
        reader.interrupt();
        try {
            reader.join(300);
        } catch (InterruptedException ignore) {
        }
        try { proc.destroy(); } catch (Throwable ignore) { }
        try { socketFile.delete(); } catch (Throwable ignore) { }

        synchronized (mapLock) {
            long len = mapLen;
            mapLen = 0;
            for (int i = 0; i < mapAddr.length; i++) {
                long a = mapAddr[i];
                mapAddr[i] = 0;
                if (a > 0 && len > 0) {
                    try { IonMapper.unmap(a, len); } catch (Throwable ignore) { }
                }
            }
        }
        if (fdStreams != null) {
            for (FileInputStream fis : fdStreams) {
                if (fis != null) {
                    try { fis.close(); } catch (Throwable ignore) { }
                }
            }
        }
    }
}
