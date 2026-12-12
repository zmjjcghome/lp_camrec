package com.shf.camrec;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Process;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.Locale;

/**
 * 整个 Android 系统的 CPU / 内存占用。
 *
 * <p>车机只有一个 App 能看到全局负载的地方就是这里：标题栏每秒显示一次，
 * CPU 一旦达到 90% 就写进 rec.log（每 30 秒最多一次，避免刷爆 1 MB 的日志文件）。
 *
 * <p>CPU 优先来自 /proc/stat 的第一行（所有核心汇总）：两次采样之间
 * {@code (总时间增量 - 空闲增量) / 总时间增量}。但 Android 8.0 起 SELinux 的
 * untrusted_app 域禁止普通应用读取 /proc/stat（/proc/loadavg、/proc/vmstat、
 * /proc/uptime 同样被禁），只有 shell / system_server / dumpstate 等系统域能读，
 * 普通 APK 把 targetSdkVersion 降到 27 也拿不到（untrusted_app_25/27 一样没有）。
 * 因此读不到时自动降级：用 {@link Process#getElapsedCpuTime()}（本进程不含子进程，
 * CLOCK_PROCESS_CPUTIME_ID）的增量，按「墙钟时间 × 核心数」换算成占整机的百分比，
 * 标题栏显示「应用 x%」，日志会记录一次降级原因。
 *
 * <p>内存来自 {@link ActivityManager.MemoryInfo}，即系统总内存 / 可用内存，
 * 不需要任何权限。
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

    /** 在线 CPU 核心数：降级读数按「本进程占整机 N 核」换算。 */
    private static final int CPU_CORES =
            Math.max(1, Runtime.getRuntime().availableProcessors());

    private static volatile int cpuPct = -1;   // -1 = 还没采到 / 读取失败
    private static volatile int memPct = -1;
    private static volatile long memUsedBytes;
    private static volatile long memTotalBytes;
    /** true = cpuPct 是本应用进程占比（/proc/stat 不可读时的降级数据）。 */
    private static volatile boolean cpuFromApp;

    private static Context app;
    private static Thread worker;
    private static long lastLogMs;
    private static boolean cpuReadFailedLogged;
    /** 首次读取 /proc/stat 失败的异常摘要，用来在 rec.log 里说明降级原因。 */
    private static String cpuReadError;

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

    /**
     * 标题栏用：「CPU 35% · 内存 62%」，降级时「应用 35% · 内存 62%」，
     * 还没采到时显示 --。
     */
    static String summary() {
        int cpu = cpuPct;
        int mem = memPct;
        String cpuText;
        if (cpu < 0) {
            cpuText = "CPU --";
        } else if (cpuFromApp) {
            cpuText = "应用 " + cpu + "%";
        } else {
            cpuText = "CPU " + cpu + "%";
        }
        return cpuText + " · " + (mem < 0 ? "内存 --" : "内存 " + mem + "%");
    }

    private static void sampleLoop() {
        long prevTotal = -1;
        long prevIdle = -1;
        long prevAppCpuMs = -1;
        long prevAppWallMs = -1;
        while (true) {
            try {
                long[] cpu = readCpuStat();
                if (cpu != null) {
                    if (prevTotal >= 0) {
                        long dTotal = cpu[0] - prevTotal;
                        long dIdle = cpu[1] - prevIdle;
                        if (dTotal > 0) {
                            int pct = (int) Math.round(
                                    (dTotal - dIdle) * 100.0d / dTotal);
                            cpuFromApp = false;
                            cpuPct = clamp(pct);
                            checkCpuThreshold();
                        }
                    }
                    prevTotal = cpu[0];
                    prevIdle = cpu[1];
                    // 下次若又切回降级模式，从新的进程 CPU 基线重新算。
                    prevAppCpuMs = -1;
                    prevAppWallMs = -1;
                } else {
                    if (!cpuReadFailedLogged) {
                        cpuReadFailedLogged = true;
                        log(String.format(Locale.US,
                                "[SYS] /proc/stat 不可读（%s），"
                                        + "CPU 降级显示本应用进程占比（%d 核整机换算）",
                                cpuReadError == null
                                        ? "Android 8+ SELinux 禁止普通应用读取"
                                        : cpuReadError,
                                CPU_CORES));
                    }
                    // Android 8+：untrusted_app 读不了 /proc/stat，用本进程 CPU
                    // 时间（CLOCK_PROCESS_CPUTIME_ID，不含 xp_capture 子进程）
                    // 换算成「占整机 N 核」的百分比，与整机 CPU% 同为 0–100。
                    long appCpuMs = Process.getElapsedCpuTime();
                    long wallMs = SystemClock.elapsedRealtime();
                    if (prevAppCpuMs >= 0 && prevAppWallMs >= 0) {
                        long dCpu = appCpuMs - prevAppCpuMs;
                        long dWall = wallMs - prevAppWallMs;
                        if (dCpu >= 0 && dWall > 0) {
                            int pct = (int) Math.round(
                                    dCpu * 100.0d / (dWall * (double) CPU_CORES));
                            cpuFromApp = true;
                            cpuPct = clamp(pct);
                            checkCpuThreshold();
                        }
                    }
                    prevAppCpuMs = appCpuMs;
                    prevAppWallMs = wallMs;
                    // 系统读数恢复时从新基线开始，避免跨模式比较。
                    prevTotal = -1;
                    prevIdle = -1;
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
            cpuReadError = t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage());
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
        if (cpuFromApp) {
            log(String.format(Locale.US,
                    "[SYS] 本应用 CPU %d%%（≥%d%%，占整机 %d 核）"
                            + " · 内存 %d%%（%.1f / %.1f GB）",
                    pct, CPU_LOG_THRESHOLD, CPU_CORES, memPct,
                    memUsedBytes / 1073741824.0d,
                    memTotalBytes / 1073741824.0d));
        } else {
            log(String.format(Locale.US,
                    "[SYS] 系统 CPU %d%%（≥%d%%）· 内存 %d%%（%.1f / %.1f GB）",
                    pct, CPU_LOG_THRESHOLD, memPct,
                    memUsedBytes / 1073741824.0d,
                    memTotalBytes / 1073741824.0d));
        }
    }

    private static void log(String line) {
        RecLog.write(app, line);
        android.util.Log.i("CamRec", line);
    }

    private static int clamp(int pct) {
        return pct < 0 ? 0 : (pct > 100 ? 100 : pct);
    }

}
