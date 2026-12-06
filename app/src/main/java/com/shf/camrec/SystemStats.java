package com.shf.camrec;

import android.app.ActivityManager;
import android.content.Context;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.Locale;

/**
 * 整个 Android 系统的 CPU / 内存占用（不是本进程）。
 *
 * <p>车机只有一个 App 能看到全局负载的地方就是这里：标题栏每秒显示一次，
 * CPU 一旦达到 90% 就写进 rec.log（每 30 秒最多一次，避免刷爆 1 MB 的日志文件）。
 *
 * <p>CPU 来自 /proc/stat 的第一行（所有核心汇总）：两次采样之间
 * {@code (总时间增量 - 空闲增量) / 总时间增量}。内存来自
 * {@link ActivityManager.MemoryInfo}，即系统总内存 / 可用内存，不需要任何权限。
 *
 * <p>采样线程是进程级单例：MainActivity 和 RecService 都会调用
 * {@link #start(Context)}，重复调用不会起第二个线程。线程是 daemon，
 * 进程结束时自动消失。
 */
final class SystemStats {

    /** CPU 达到该百分比就记录日志（用户要求「超过 90」）。 */
    static final int CPU_LOG_THRESHOLD = 90;
    /** 采样间隔：2 秒足够平滑，也不额外增加负载。 */
    private static final long SAMPLE_MS = 2_000L;
    /** 持续高负载时，最多每 30 秒写一条日志。 */
    private static final long LOG_INTERVAL_MS = 30_000L;

    private static volatile int cpuPct = -1;   // -1 = 还没采到 / 读取失败
    private static volatile int memPct = -1;
    private static volatile long memUsedBytes;
    private static volatile long memTotalBytes;

    private static Context app;
    private static Thread worker;
    private static long lastLogMs;
    private static boolean cpuReadFailedLogged;

    private SystemStats() {
    }

    /** 启动进程级采样线程；重复调用无副作用。 */
    static synchronized void start(Context c) {
        if (c == null) return;
        if (app == null) app = c.getApplicationContext();
        if (worker != null) return;
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                sampleLoop();
            }
        }, "sys-stats");
        worker.setDaemon(true);
        worker.start();
    }

    static int cpuPercent() {
        return cpuPct;
    }

    static int memPercent() {
        return memPct;
    }

    /** 标题栏用：「CPU 35% · 内存 62%」，还没采到时显示 --。 */
    static String summary() {
        int cpu = cpuPct;
        int mem = memPct;
        return (cpu < 0 ? "CPU --" : "CPU " + cpu + "%")
                + " · "
                + (mem < 0 ? "内存 --" : "内存 " + mem + "%");
    }

    private static void sampleLoop() {
        long prevTotal = -1;
        long prevIdle = -1;
        while (true) {
            try {
                long[] cpu = readCpuStat();
                if (cpu == null) {
                    if (!cpuReadFailedLogged) {
                        cpuReadFailedLogged = true;
                        log("[SYS] 读取 /proc/stat 失败，系统 CPU 占用显示 --");
                    }
                } else {
                    if (prevTotal >= 0) {
                        long dTotal = cpu[0] - prevTotal;
                        long dIdle = cpu[1] - prevIdle;
                        if (dTotal > 0) {
                            int pct = (int) Math.round(
                                    (dTotal - dIdle) * 100.0d / dTotal);
                            cpuPct = clamp(pct);
                            checkCpuThreshold();
                        }
                    }
                    prevTotal = cpu[0];
                    prevIdle = cpu[1];
                }
                readMemory();
                Thread.sleep(SAMPLE_MS);
            } catch (InterruptedException ie) {
                return;
            } catch (Throwable t) {
                // 采样线程绝不能因为一次读取异常就退出。
                try {
                    Thread.sleep(SAMPLE_MS);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    /**
     * 读取 /proc/stat 第一行的 cpu 汇总。
     *
     * @return {总时间, 空闲时间}；读不到返回 null。
     */
    private static long[] readCpuStat() {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader("/proc/stat"));
            String line = br.readLine();
            if (line == null || !line.startsWith("cpu")) return null;
            String[] f = line.trim().split("\\s+");
            long total = 0;
            long idle = 0;
            // f[0]="cpu"; f[1..8] = user/nice/system/idle/iowait/irq/softirq/steal。
            // guest/guest_nice 已包含在 user 里，再相加会重复计算，故只取到 steal。
            int upto = Math.min(f.length, 9);
            for (int i = 1; i < upto; i++) {
                long v = Long.parseLong(f[i]);
                total += v;
                if (i == 4 || i == 5) idle += v;   // idle + iowait
            }
            return new long[]{total, idle};
        } catch (Throwable t) {
            return null;
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /** 系统内存：总内存 - 可用内存 = 已用（ActivityManager 不需要权限）。 */
    private static void readMemory() {
        try {
            Object svc = app == null ? null : app.getSystemService(Context.ACTIVITY_SERVICE);
            if (!(svc instanceof ActivityManager)) return;
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            ((ActivityManager) svc).getMemoryInfo(mi);
            if (mi.totalMem <= 0) return;
            memTotalBytes = mi.totalMem;
            memUsedBytes = mi.totalMem - mi.availMem;
            memPct = clamp((int) Math.round(
                    memUsedBytes * 100.0d / memTotalBytes));
        } catch (Throwable ignore) {
        }
    }

    private static void checkCpuThreshold() {
        int pct = cpuPct;
        if (pct < CPU_LOG_THRESHOLD) {
            // 回到阈值以下：下次再冲上 90% 立刻记录，不必等 30 秒。
            lastLogMs = 0;
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastLogMs < LOG_INTERVAL_MS) return;
        lastLogMs = now;
        log(String.format(Locale.US,
                "[SYS] 系统 CPU %d%%（≥%d%%）· 内存 %d%%（%.1f / %.1f GB）",
                pct, CPU_LOG_THRESHOLD, memPct,
                memUsedBytes / 1073741824.0d,
                memTotalBytes / 1073741824.0d));
    }

    private static void log(String line) {
        RecLog.write(app, line);
        android.util.Log.i("CamRec", line);
    }

    private static int clamp(int pct) {
        return pct < 0 ? 0 : (pct > 100 ? 100 : pct);
    }

}
