package com.appslayer.official;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.telephony.CellInfo;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoNr;
import android.telephony.CellInfoWcdma;
import android.telephony.CellSignalStrength;
import android.telephony.SignalStrength;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.util.List;
import java.util.Locale;

public class SystemStats {

    private static volatile String lastFpsString = "FPS: ...";
    private static boolean fpsMonitorRunning = false;

    // CPU min/max frequencies never change at runtime, so they are read
    // once and cached. Only scaling_cur_freq is read on every tick.
    private static int[] cachedMinFreq;
    private static int[] cachedMaxFreq;

    // Latest signal strength, fed by a PhoneStateListener in
    // FloatingOverlayService. Read as a fallback-free cache so the
    // overlay does not have to poll telephony on every tick.
    public static volatile int cachedSignalDbm = -200;
    public static volatile long cachedSignalTime = 0;

    public static void updateCachedSignalDbm(int dbm) {
        cachedSignalDbm = dbm;
        cachedSignalTime = System.currentTimeMillis();
    }

    // Signal level (0..4) from the same listener, cached alongside
    // the dBm value. The percent shown to the user comes from this
    // level — the platform's own scale — not from a linear dBm
    // formula.
    public static volatile int cachedSignalLevel = -1;

    public static void updateCachedSignalLevel(int level) {
        cachedSignalLevel = level;
    }

    // ------------------------------------------------------------------
    // One root shell for the whole process lifetime. The old code ran
    // "su -c ..." for every FPS and battery reading, which meant a new
    // root shell (plus a full dumpsys) about once a second. Now the
    // shell is opened once and commands are written to it; if it dies
    // it is restarted, and if it cannot be opened we back off instead
    // of hammering exec.
    // ------------------------------------------------------------------
    private static class PersistentShell {
        private static Process process;
        private static DataOutputStream stdin;
        private static BufferedReader stdout;
        private static long lastOpenFailure = 0;
        private static int markerCounter = 0;
        // True only once the shell has answered the open handshake.
        // A `su` process can be alive but useless — stuck at a root
        // prompt nobody approved, or granted to a session that never
        // replies — so "process exists" is not proof of root. An
        // unverified shell is treated as dead and reopened, and
        // reset() lets the app retry on demand: one early failure
        // must not latch for the whole process lifetime (on the
        // user's phone it did, and every shell-backed feature —
        // thermal, FPS, processes, capacities, the log mirror —
        // stayed dead until the app was restarted).
        private static boolean verified = false;
        private static final long OPEN_RETRY_BACKOFF_MS = 10000;
        private static final long HANDSHAKE_TIMEOUT_MS = 4000;

        static synchronized boolean ensureOpen() {
            if (process != null) {
                try {
                    process.exitValue();
                    closeLocked(); // it died, fall through and reopen
                } catch (IllegalThreadStateException e) {
                    if (verified) {
                        return true; // alive and proven to answer
                    }
                    closeLocked(); // alive but never answered: zombie
                }
            }
            long now = System.currentTimeMillis();
            if (now - lastOpenFailure < OPEN_RETRY_BACKOFF_MS) {
                return false;
            }
            try {
                process = Runtime.getRuntime().exec("su");
                stdin = new DataOutputStream(process.getOutputStream());
                stdout = new BufferedReader(new InputStreamReader(process.getInputStream()));
                verified = runHandshake();
                if (!verified) {
                    lastOpenFailure = System.currentTimeMillis();
                    closeLocked();
                    return false;
                }
                return true;
            } catch (Exception e) {
                lastOpenFailure = now;
                closeLocked();
                return false;
            }
        }

        // Writes an echo marker and waits (bounded) for it to come
        // back. The read runs on a helper thread because readLine()
        // has no timeout: a shell stuck at an unapproved root prompt
        // would otherwise block the caller forever.
        private static boolean runHandshake() {
            final String marker = "__APPSLAYER_READY_" + (++markerCounter) + "__";
            try {
                stdin.writeBytes("echo " + marker + "\n");
                stdin.flush();
            } catch (Exception e) {
                return false;
            }
            final boolean[] answered = {false};
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        String line;
                        while ((line = stdout.readLine()) != null) {
                            if (line.trim().equals(marker)) {
                                answered[0] = true;
                                return;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
            reader.setDaemon(true);
            reader.start();
            try {
                reader.join(HANDSHAKE_TIMEOUT_MS);
            } catch (InterruptedException e) {
                return false;
            }
            return answered[0];
        }

        static synchronized boolean isVerified() {
            if (process == null || !verified) {
                return false;
            }
            try {
                process.exitValue();
                return false; // it died since
            } catch (IllegalThreadStateException e) {
                return true;
            }
        }

        // Drops the current shell (if any) and clears the failure
        // backoff, so the next exec opens a fresh one. Called after
        // a successful fresh root grant and by the retry kicks.
        static synchronized void reset() {
            closeLocked();
            lastOpenFailure = 0;
        }

        private static void closeLocked() {
            verified = false;
            try {
                if (stdin != null) stdin.close();
            } catch (Exception ignored) {
            }
            try {
                if (stdout != null) stdout.close();
            } catch (Exception ignored) {
            }
            if (process != null) {
                process.destroy();
            }
            process = null;
            stdin = null;
            stdout = null;
        }

        // Runs one command and returns everything it printed, or null
        // when the shell is unavailable.
        static synchronized String exec(String command) {
            if (!ensureOpen()) {
                return null;
            }
            String marker = "__APPSLAYER_DONE_" + (++markerCounter) + "__";
            try {
                stdin.writeBytes(command + "\n");
                stdin.writeBytes("echo " + marker + "\n");
                stdin.flush();
                StringBuilder out = new StringBuilder();
                String line;
                while ((line = stdout.readLine()) != null) {
                    if (line.trim().equals(marker)) {
                        return out.toString();
                    }
                    out.append(line).append("\n");
                }
                closeLocked(); // shell ended mid-answer
                return null;
            } catch (Exception e) {
                closeLocked();
                return null;
            }
        }
    }

    // Per-core load state for the classic CPU window. It is its own
    // tracker instance, separate from the aggregate tracker behind
    // getCpuUsagePercent(), so the two windows never steal each
    // other's delta interval.
    private static final CpuLoadTracker classicCpuTracker = new CpuLoadTracker();

    // One /proc/stat reader with its own previous snapshot. Each
    // caller that needs load owns an instance; instances never share
    // delta state.
    public static class CpuLoadTracker {
        private long[][] prevPerCore;
        private long[] prevAggregate;
        private int lastAggregate = -1;

        // Per-core load % from a fresh /proc/stat read, or null when
        // no second snapshot exists yet. A core that cannot be
        // compared comes back -1 in its slot; the rest still answer.
        public synchronized int[] perCoreLoad() {
            return perCoreLoadFromLines(readProcStatLines());
        }

        // Same delta logic over counter lines the caller read
        // itself — Device Info feeds this from its fallbacks (a
        // `cat` exec, the root shell) when the direct file read is
        // blocked, so all sources share one delta state.
        public synchronized int[] perCoreLoadFromLines(java.util.List<long[]> lines) {
            if (lines == null || lines.size() < 2) {
                return null;
            }
            long[][] cur = new long[lines.size() - 1][];
            for (int i = 1; i < lines.size(); i++) {
                cur[i - 1] = lines.get(i);
            }
            int[] out = null;
            if (prevPerCore != null && prevPerCore.length == cur.length) {
                out = new int[cur.length];
                for (int i = 0; i < cur.length; i++) {
                    out[i] = PureCalc.cpuLoadPercent(prevPerCore[i], cur[i]);
                }
            }
            if (prevAggregate != null) {
                lastAggregate = PureCalc.cpuLoadPercent(prevAggregate, lines.get(0));
            }
            prevPerCore = cur;
            prevAggregate = lines.get(0);
            return out;
        }

        // Aggregate load % from the most recent per-core snapshot
        // pair, or -1 when no pair exists yet.
        public synchronized int lastAggregateLoad() {
            return lastAggregate;
        }

        public synchronized int aggregateLoad() {
            java.util.List<long[]> lines = readProcStatLines();
            if (lines == null || lines.isEmpty()) {
                return -1;
            }
            long[] cur = lines.get(0);
            int out = prevAggregate == null ? -1
                    : PureCalc.cpuLoadPercent(prevAggregate, cur);
            lastAggregate = out;
            prevAggregate = cur;
            if (lines.size() > 1) {
                long[][] cores = new long[lines.size() - 1][];
                for (int i = 1; i < lines.size(); i++) {
                    cores[i - 1] = lines.get(i);
                }
                prevPerCore = cores;
            }
            return out;
        }
    }

    private static java.util.List<long[]> readProcStatLines() {
        try {
            java.util.List<long[]> lines = new java.util.ArrayList<>();
            BufferedReader reader = new BufferedReader(new FileReader("/proc/stat"));
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("cpu")) {
                    break;
                }
                long[] parsed = PureCalc.parseCpuStatLine(line);
                if (parsed != null) {
                    lines.add(parsed);
                }
            }
            reader.close();
            return lines.isEmpty() ? null : lines;
        } catch (Exception e) {
            return null;
        }
    }

    public static String getCpuFrequency() {
        StringBuilder sb = new StringBuilder();
        int cores = Runtime.getRuntime().availableProcessors();
        if (cachedMinFreq == null || cachedMinFreq.length != cores) {
            cachedMinFreq = new int[cores];
            cachedMaxFreq = new int[cores];
            for (int i = 0; i < cores; i++) {
                String max = readFile("/sys/devices/system/cpu/cpu" + i + "/cpufreq/cpuinfo_max_freq");
                String min = readFile("/sys/devices/system/cpu/cpu" + i + "/cpufreq/cpuinfo_min_freq");
                try {
                    cachedMaxFreq[i] = max != null ? Integer.parseInt(max.trim()) : -1;
                } catch (Exception e) {
                    cachedMaxFreq[i] = -1;
                }
                try {
                    cachedMinFreq[i] = min != null ? Integer.parseInt(min.trim()) : -1;
                } catch (Exception e) {
                    cachedMinFreq[i] = -1;
                }
            }
        }
        int[] loads = classicCpuTracker.perCoreLoad();
        for (int i = 0; i < cores; i++) {
            String cur = readFile("/sys/devices/system/cpu/cpu" + i + "/cpufreq/scaling_cur_freq");
            if (cur == null) {
                continue; // offline core: skip it, keep the others
            }
            try {
                int curFreq = Integer.parseInt(cur.trim());
                sb.append(curFreq / 1000).append(" MHz");
                if (loads != null && i < loads.length && loads[i] >= 0) {
                    sb.append(" · ").append(loads[i]).append("%");
                }
                sb.append("\n");
            } catch (Exception ignored) {
            }
        }
        String gpuInfo = getUniversalGpuInfo();
        if (!gpuInfo.isEmpty()) {
            sb.append(gpuInfo);
        }
        String out = sb.toString().trim();
        return out.isEmpty() ? "n/a" : out;
    }

    // GPU discovery, done once and cached: scan the devfreq class
    // for a GPU node (its name mentions gpu/mali/kgsl/ged), remember
    // the kgsl node when present, and remember which load node
    // answered. Missing paths are never retried per poll.
    private static boolean gpuDiscovered = false;
    private static String gpuDevfreqDir = null;
    private static String gpuLoadPath = null;
    private static String gpuName = null;

    private static synchronized void discoverGpu() {
        if (gpuDiscovered) {
            return;
        }
        gpuDiscovered = true;
        try {
            File dir = new File("/sys/class/devfreq/");
            File[] subs = dir.listFiles();
            if (subs != null) {
                java.util.Arrays.sort(subs, (a, b) -> a.getName().compareTo(b.getName()));
                for (File sub : subs) {
                    String name = sub.getName().toLowerCase(Locale.US);
                    String devName = readFile(sub.getAbsolutePath() + "/name");
                    String hay = name + " " + (devName != null ? devName.toLowerCase(Locale.US) : "");
                    if (hay.contains("gpu") || hay.contains("mali") || hay.contains("kgsl")
                            || hay.contains("ged") || hay.contains("gpufreq")) {
                        gpuDevfreqDir = sub.getAbsolutePath();
                        gpuName = devName != null ? devName.trim() : sub.getName();
                        break;
                    }
                }
                if (gpuDevfreqDir == null && subs.length > 0) {
                    // A lone devfreq node on a phone is the GPU's.
                    for (File sub : subs) {
                        if (readFile(sub.getAbsolutePath() + "/cur_freq") != null) {
                            gpuDevfreqDir = sub.getAbsolutePath();
                            gpuName = sub.getName();
                            break;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        String[] loadCandidates = {
                "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
                "/sys/class/kgsl/kgsl-3d0/devfreq/gpu_load",
                "/sys/kernel/ged/hal/gpu_utilization",
                "/sys/module/ged/parameters/gpu_loading",
        };
        for (String path : loadCandidates) {
            if (readFile(path) != null) {
                gpuLoadPath = path;
                break;
            }
        }
        if (gpuLoadPath == null && gpuDevfreqDir != null) {
            for (String leaf : new String[]{"load", "utilization", "gpu_load"}) {
                String path = gpuDevfreqDir + "/" + leaf;
                if (readFile(path) != null) {
                    gpuLoadPath = path;
                    break;
                }
            }
        }
    }

    public static String getGpuName() {
        discoverGpu();
        if (new File("/sys/class/kgsl/kgsl-3d0").exists()) {
            return "Adreno (kgsl)";
        }
        return gpuName;
    }

    // Current/max/min GPU frequency in Hz as longs (modern GPUs pass
    // 2.147 GHz, which overflows an int in Hz), or -1 where a value
    // could not be read. The first readable path wins for each value.
    public static long[] readGpuFreqs() {
        discoverGpu();
        long cur = -1;
        long max = -1;
        long min = -1;
        java.util.List<String> curPaths = new java.util.ArrayList<>();
        curPaths.add("/sys/class/kgsl/kgsl-3d0/gpuclk");
        curPaths.add("/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq");
        curPaths.add("/sys/kernel/gpu/gpu_clock");
        if (gpuDevfreqDir != null) {
            curPaths.add(gpuDevfreqDir + "/cur_freq");
        }
        curPaths.add("/sys/class/devfreq/gpu/cur_freq");
        for (String path : curPaths) {
            Long v = PureCalc.parseRawLong(readFile(path));
            if (v != null && v > 0) {
                cur = v;
                break;
            }
        }
        java.util.List<String> maxPaths = new java.util.ArrayList<>();
        maxPaths.add("/sys/class/kgsl/kgsl-3d0/max_gpuclk");
        if (gpuDevfreqDir != null) {
            maxPaths.add(gpuDevfreqDir + "/max_freq");
        }
        maxPaths.add("/sys/class/devfreq/gpu/max_freq");
        for (String path : maxPaths) {
            Long v = PureCalc.parseRawLong(readFile(path));
            if (v != null && v > 0) {
                max = v;
                break;
            }
        }
        if (max < 0) {
            Long mhz = PureCalc.parseRawLong(readFile("/sys/class/kgsl/kgsl-3d0/max_clock_mhz"));
            if (mhz != null && mhz > 0 && mhz < 100000) {
                max = mhz * 1000000L;
            }
        }
        java.util.List<String> minPaths = new java.util.ArrayList<>();
        if (gpuDevfreqDir != null) {
            minPaths.add(gpuDevfreqDir + "/min_freq");
        }
        minPaths.add("/sys/class/devfreq/gpu/min_freq");
        for (String path : minPaths) {
            Long v = PureCalc.parseRawLong(readFile(path));
            if (v != null && v > 0) {
                min = v;
                break;
            }
        }
        if (min < 0) {
            String available = readFile("/sys/class/kgsl/kgsl-3d0/gpu_available_frequencies");
            if (available != null && available.contains(" ")) {
                Long v = PureCalc.parseRawLong(available.trim().split("\\s+")[0]);
                if (v != null && v > 0) {
                    min = v;
                }
            }
        }
        return new long[]{cur, max, min};
    }

    // Real GPU load in percent from a busy/utilization node, or null
    // when this GPU exposes none. kgsl's gpubusy file carries two
    // counters (busy and total); their ratio is the load.
    public static Integer readGpuLoadPercent() {
        discoverGpu();
        String busy = readFile("/sys/class/kgsl/kgsl-3d0/gpubusy");
        if (busy != null) {
            String[] parts = busy.trim().split("\\s+");
            if (parts.length >= 2) {
                Long b = PureCalc.parseRawLong(parts[0]);
                Long t = PureCalc.parseRawLong(parts[1]);
                if (b != null && t != null && t > 0) {
                    return (int) Math.max(0, Math.min(100, b * 100 / t));
                }
            }
        }
        if (gpuLoadPath != null) {
            Long v = PureCalc.parseRawLong(readFile(gpuLoadPath));
            if (v != null && v >= 0 && v <= 100) {
                return v.intValue();
            }
            if (v != null && v > 100 && v <= 1000) {
                return (int) (v / 10); // a few drivers report per-mille / 0.1% units
            }
        }
        return null;
    }

    public static String getUniversalGpuInfo() {
        long[] freqs = readGpuFreqs();
        long cur = freqs[0];
        if (cur <= 0) {
            return "";
        }
        Integer load = readGpuLoadPercent();
        if (load != null) {
            return (cur / 1000000) + " MHz · " + load + "% (GPU)";
        }
        // No load node: show the frequency alone. A frequency
        // position is not a load and is not labelled as one.
        return (cur / 1000000) + " MHz (GPU)";
    }

    public static String getCpuGpuTemp() {
        String cpu = readThermalByLabel("cpu");
        String gpu = readThermalByLabel("gpu");
        if (!cpu.isEmpty() && !gpu.isEmpty()) {
            return cpu + " · " + gpu;
        }
        if (!cpu.isEmpty()) {
            return cpu;
        }
        if (!gpu.isEmpty()) {
            return gpu;
        }
        return "n/a";
    }

    public static String getBatteryInfo() {
        Intent batteryIntent = AppContext.get().registerReceiver(null, new IntentFilter("android.intent.action.BATTERY_CHANGED"));
        if (batteryIntent == null) {
            return "n/a";
        }
        int rawLevel = batteryIntent.getIntExtra("level", -1);
        int scale = batteryIntent.getIntExtra("scale", 100);
        int level = rawLevel >= 0 && scale > 0 ? rawLevel * 100 / scale : -1;
        int temp = batteryIntent.getIntExtra("temperature", -1);
        return (level == -1 || temp == -1) ? "n/a" : level + "% · "
                + String.format(Locale.US, "%.1f", temp / 10.0d) + "°C";
    }

    public static String getRamUsage() {
        long total = 0;
        long available = 0;
        long swapTotal = 0;
        long swapFree = 0;
        try {
            BufferedReader reader = new BufferedReader(new FileReader("/proc/meminfo"));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("MemTotal:")) {
                    total = Long.parseLong(line.replaceAll("\\D+", ""));
                } else if (line.startsWith("MemAvailable:")) {
                    available = Long.parseLong(line.replaceAll("\\D+", ""));
                } else if (line.startsWith("SwapTotal:")) {
                    swapTotal = Long.parseLong(line.replaceAll("\\D+", ""));
                } else if (line.startsWith("SwapFree:")) {
                    swapFree = Long.parseLong(line.replaceAll("\\D+", ""));
                }
            }
            reader.close();
            long totalAll = total + swapTotal;
            long freeAll = available + swapFree;
            long usedAll = totalAll - freeAll;
            return String.format(Locale.US, "%.2f GB · %.2f GB (%d%%)",
                    ((float) freeAll) / 1024.0f / 1024.0f,
                    ((float) totalAll) / 1024.0f / 1024.0f,
                    (int) (((float) usedAll) * 100.0f / ((float) totalAll)));
        } catch (Exception e) {
            return "RAM: n/a";
        }
    }

    public static String getSignalVisual() {
        Context context = AppContext.get();
        int dbm = getSignalDbm();
        if (dbm < -150 || dbm > -30) {
            return context != null ? context.getString(R.string.signal_na) : "Sinyal: n/a";
        }
        int level = getSignalLevel();
        int percent = PureCalc.signalLevelPercent(level);
        if (percent >= 0) {
            return context != null
                    ? context.getString(R.string.signal_format, dbm, percent)
                    : "Sinyal: " + dbm + " dBm (" + percent + "%)";
        }
        // No level available: show the raw dBm on its own rather
        // than a percent invented from a linear scale.
        return context != null
                ? context.getString(R.string.signal_dbm_only, dbm)
                : "Sinyal: " + dbm + " dBm";
    }

    // Power-supply current paths, in the order they are tried after
    // BatteryManager. The working path is remembered; paths that did
    // not answer are not retried for a minute (negative caching), so
    // a device with an unusual fuel gauge does not pay a full scan
    // on every poll.
    private static final String[] CURRENT_PATHS = {
            "/sys/class/power_supply/battery/current_now",
            "/sys/class/power_supply/bms/current_now",
            "/sys/class/power_supply/Battery/current_now",
            "/sys/class/power_supply/battery/batt_current_now",
            "/sys/class/power_supply/battery/batt_current",
            "/sys/class/power_supply/battery/batt_current_ua_now",
            "/sys/class/power_supply/main/current_now",
            "/sys/class/power_supply/battery/charger_current",
            "/sys/class/power_supply/bms/batt_current",
            "/sys/class/power_supply/battery/BatteryAverageCurrent",
            "/sys/devices/platform/mt6320-battery/power_supply/battery/current_now",
            "/sys/class/power_supply/battery/current_avg",
            "/sys/class/power_supply/bms/current_avg",
            "/sys/class/power_supply/usb/current_now",
            "/sys/class/power_supply/battery/batt_current_adc",
    };
    private static volatile String workingCurrentPath = null;
    private static volatile long currentPathsRetryAfter = 0;

    // Signed battery current in mA: positive while charging,
    // negative while discharging, exactly as the source reports it
    // (unit detection lives in PureCalc.currentMaFromRaw). Null when
    // no source answers.
    public static Integer readBatteryCurrentSignedMa() {
        Context context = AppContext.get();
        if (context != null) {
            try {
                BatteryManager batteryManager = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
                if (batteryManager != null) {
                    int microAmps = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                    if (microAmps != Integer.MIN_VALUE) {
                        return PureCalc.currentMaFromRaw(microAmps, true);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (workingCurrentPath != null) {
            Long raw = PureCalc.parseRawLong(readFile(workingCurrentPath));
            if (raw != null) {
                return PureCalc.currentMaFromRaw(raw, false);
            }
            workingCurrentPath = null;
            currentPathsRetryAfter = System.currentTimeMillis() + 60000;
        }
        if (System.currentTimeMillis() >= currentPathsRetryAfter) {
            for (String path : CURRENT_PATHS) {
                Long raw = PureCalc.parseRawLong(readFile(path));
                if (raw != null) {
                    workingCurrentPath = path;
                    return PureCalc.currentMaFromRaw(raw, false);
                }
            }
            currentPathsRetryAfter = System.currentTimeMillis() + 60000;
        }
        String out = PersistentShell.exec("cat /sys/class/power_supply/battery/current_now");
        if (out != null && out.trim().length() > 0) {
            Long raw = PureCalc.parseRawLong(out.trim().split("\\s+")[0]);
            if (raw != null) {
                return PureCalc.currentMaFromRaw(raw, false);
            }
        }
        return null;
    }

    // Battery current magnitude in mA. Long-standing callers build
    // the sign from the plug state themselves, so this keeps
    // returning the magnitude — now sourced from the signed reader
    // above, with its unit detection and wider fallback paths.
    public static Integer readBatteryCurrentMa() {
        Integer signed = readBatteryCurrentSignedMa();
        return signed == null ? null : Math.abs(signed);
    }

    // Runs a command on the shared root shell and returns its
    // output, or null when the shell is unavailable. Callers are the
    // FPS recorder (foreground app) and the process monitor (top) —
    // both background work, never per-frame.
    public static String runShellCommand(String command) {
        return PersistentShell.exec(command);
    }

    // Whether the persistent root shell is up and has proven it
    // answers commands. Cheap: spawns nothing.
    public static boolean isShellVerified() {
        return PersistentShell.isVerified();
    }

    // Drops the persistent shell so the next command reopens it.
    // Used right after a fresh root grant.
    public static void resetShell() {
        PersistentShell.reset();
    }

    // Outcome of a fresh `su -c id` probe. Status is one of:
    // "uid0" (root granted), "denied" (su answered but refused, or
    // exited non-zero), "execdenied" (the su process could not even
    // be started — exec error=13, the app is not on the root
    // manager's allow list), "notfound" (no su binary), "timeout"
    // (su never answered — usually a grant prompt nobody approved),
    // "error" (anything else). Detail carries the first output
    // line, for the log and the UI.
    public static class RootProbe {
        public final String status;
        public final String detail;

        RootProbe(String status, String detail) {
            this.status = status;
            this.detail = detail;
        }

        public boolean granted() {
            return "uid0".equals(status);
        }
    }

    // Spawns a brand-new `su -c id` — never the cached persistent
    // shell — so it re-triggers the Magisk/KernelSU grant prompt
    // when the app has not been granted yet. Blocking: call it on a
    // background thread. Bounded at ~20 s so a prompt the user
    // ignores cannot hang the caller.
    public static RootProbe probeRootFresh() {
        Process probe;
        try {
            probe = Runtime.getRuntime().exec(new String[]{"su", "-c", "id"});
        } catch (Exception e) {
            String msg = e.getMessage();
            boolean missing = msg != null
                    && (msg.contains("No such file") || msg.contains("error=2"));
            if (missing) {
                return new RootProbe("notfound", firstLine(msg));
            }
            // error=13 starting the process means su exists but the
            // kernel/root manager will not let this app execute it —
            // the app simply is not granted root. That is a different
            // story from su running and refusing, so it gets its own
            // status and its own wording in the UI.
            boolean execDenied = msg != null
                    && (msg.contains("error=13") || msg.contains("Permission denied"));
            return new RootProbe(execDenied ? "execdenied" : "error", firstLine(msg));
        }
        final Process process = probe;
        final StringBuffer outBuf = new StringBuffer();
        final StringBuffer errBuf = new StringBuffer();
        Thread outReader = pump(process.getInputStream(), outBuf);
        Thread errReader = pump(process.getErrorStream(), errBuf);
        final boolean[] exited = {false};
        final int[] exitCode = {-1};
        Thread waiter = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    exitCode[0] = process.waitFor();
                    exited[0] = true;
                } catch (InterruptedException ignored) {
                }
            }
        });
        waiter.setDaemon(true);
        waiter.start();
        try {
            waiter.join(20000);
        } catch (InterruptedException ignored) {
        }
        if (!exited[0]) {
            try {
                process.destroy();
            } catch (Exception ignored) {
            }
            return new RootProbe("timeout", firstLine(outBuf.toString() + errBuf.toString()));
        }
        try {
            outReader.join(500);
        } catch (Exception ignored) {
        }
        try {
            errReader.join(500);
        } catch (Exception ignored) {
        }
        String combined = outBuf.toString() + "\n" + errBuf.toString();
        if (combined.contains("uid=0")) {
            return new RootProbe("uid0", firstLine(outBuf.toString()));
        }
        String detail = firstLine(errBuf.length() > 0 ? errBuf.toString() : combined);
        if (exitCode[0] > 0) {
            detail = detail.isEmpty() ? "exit " + exitCode[0] : detail + " (exit " + exitCode[0] + ")";
        }
        return new RootProbe("denied", detail);
    }

    private static Thread pump(final java.io.InputStream in, final StringBuffer sink) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(in));
                    String line;
                    while ((line = reader.readLine()) != null) {
                        synchronized (sink) {
                            sink.append(line).append("\n");
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static String firstLine(String text) {
        if (text == null) {
            return "";
        }
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                return trimmed.length() > 120 ? trimmed.substring(0, 120) : trimmed;
            }
        }
        return "";
    }

    private static volatile long lastKickMs = 0;
    private static volatile Boolean lastRootState = null;

    // Retry kick for the persistent shell, called when a service
    // starts and when the main screen comes to the foreground: if
    // the shell never came up, drop the backoff and try once more
    // instead of staying dead for the process lifetime. Throttled
    // to one attempt per 15 s; runs on its own thread.
    public static void kickRootShell() {
        long now = System.currentTimeMillis();
        if (now - lastKickMs < 15000) {
            return;
        }
        lastKickMs = now;
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (isShellVerified()) {
                    noteRootState(true);
                    return;
                }
                PersistentShell.reset();
                String out = PersistentShell.exec("echo APPSLAYER_KICK");
                noteRootState(out != null && out.contains("APPSLAYER_KICK"));
            }
        }).start();
    }

    private static void noteRootState(boolean available) {
        if (lastRootState == null || lastRootState != available) {
            lastRootState = available;
            DiagLog.log("SYS", available
                    ? "root shell is available"
                    : "root shell still unavailable after retry");
        }
    }

    // Reads a file through the shared root shell. Used as the last
    // resort for sysfs nodes a plain read cannot open (SELinux).
    // Returns the trimmed content, or null when unavailable.
    public static String readFileWithRoot(String path) {
        String out = PersistentShell.exec("cat " + path);
        if (out == null) {
            return null;
        }
        String trimmed = out.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    // ------------------------------------------------------------------
    // Device Info root batch: one shell invocation per poll reads
    // the nodes the plain app process cannot open on locked-down
    // ROMs — /proc/stat, the devfreq GPU nodes, the GED load nodes,
    // zram mm_stat, pressure and /proc/version — and prints them
    // with the labels the PureCalc parsers understand. Only runs
    // when the shell is already verified, so this screen never
    // triggers a root prompt of its own; without root it returns
    // null and every reading keeps its non-root value.
    // ------------------------------------------------------------------
    private static final String DEVICE_ROOT_BATCH =
            "head -n 12 /proc/stat 2>/dev/null; "
            + "for d in /sys/class/devfreq/*; do "
            + "echo \"DF|$d|$(cat $d/name 2>/dev/null)|$(cat $d/cur_freq 2>/dev/null)"
            + "|$(cat $d/max_freq 2>/dev/null)|$(cat $d/min_freq 2>/dev/null)"
            + "|$(cat $d/load 2>/dev/null)\"; done; "
            + "echo \"GED|$(cat /sys/kernel/ged/hal/gpu_utilization 2>/dev/null)\"; "
            + "echo \"GEDL|$(cat /sys/module/ged/parameters/gpu_loading 2>/dev/null)\"; "
            + "echo \"GOV|$(cat /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null)\"; "
            + "echo \"MMSTAT|$(cat /sys/block/zram0/mm_stat 2>/dev/null)\"; "
            + "echo \"ZDS|$(cat /sys/block/zram0/disksize 2>/dev/null)\"; "
            + "echo \"KERN|$(cat /proc/version 2>/dev/null)\"; "
            + "echo \"PSIC|$(cat /proc/pressure/cpu 2>/dev/null | tr '\\n' ' ')\"; "
            + "echo \"PSIM|$(cat /proc/pressure/memory 2>/dev/null | tr '\\n' ' ')\"; "
            + "echo \"PSII|$(cat /proc/pressure/io 2>/dev/null | tr '\\n' ' ')\"";

    public static String readDeviceRootBatch() {
        if (!isShellVerified()) {
            return null;
        }
        return PersistentShell.exec(DEVICE_ROOT_BATCH);
    }

    // Which source last answered the charge counter ("BatteryManager"
    // or "dumpsys battery"), or null when none has yet. Read by the
    // diagnosis snapshot; changes are written to the log.
    private static volatile String lastChargeCounterSource = null;
    private static volatile long chargeCounterDumpRetryAfter = 0;

    public static String getLastChargeCounterSource() {
        return lastChargeCounterSource;
    }

    private static void noteChargeCounterSource(String source) {
        if (!source.equals(lastChargeCounterSource)) {
            lastChargeCounterSource = source;
            DiagLog.log("BATT", "charge counter source: " + source);
        }
    }

    // Remaining charge in mAh from BatteryManager's charge counter
    // (microamp-hours). When the ROM does not expose the property,
    // "dumpsys battery" through the root shell prints the same
    // counter on many devices. Null when neither source answers.
    public static Integer readChargeCounterMah() {
        Context context = AppContext.get();
        if (context != null) {
            try {
                BatteryManager batteryManager = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
                if (batteryManager != null) {
                    long microAh = batteryManager.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
                    if (microAh != Long.MIN_VALUE && microAh > 0) {
                        noteChargeCounterSource("BatteryManager");
                        return (int) (microAh / 1000);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (System.currentTimeMillis() < chargeCounterDumpRetryAfter) {
            return null;
        }
        String dump = PersistentShell.exec("dumpsys battery");
        if (dump == null) {
            chargeCounterDumpRetryAfter = System.currentTimeMillis() + 30000;
        }
        if (dump != null) {
            for (String line : dump.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("Charge counter:")) {
                    try {
                        long microAh = Long.parseLong(trimmed.substring("Charge counter:".length()).trim());
                        if (microAh > 0) {
                            noteChargeCounterSource("dumpsys battery");
                            return (int) (microAh / 1000);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        chargeCounterDumpRetryAfter = System.currentTimeMillis() + 30000;
        noteChargeCounterSource("none");
        return null;
    }

    public static String getBatteryCurrent() {
        try {
            Integer currentMa = readBatteryCurrentMa();
            Intent batteryIntent = AppContext.get().registerReceiver(null, new IntentFilter("android.intent.action.BATTERY_CHANGED"));
            if (currentMa != null && batteryIntent != null) {
                int abs = currentMa;
                int level = batteryIntent.getIntExtra("level", -1);
                boolean discharging = false;
                String status;
                Context context = AppContext.get();
                if (batteryIntent.getIntExtra("plugged", 0) != 0) {
                    if (level == 100 && abs <= 85) {
                        status = context.getString(R.string.batt_full);
                    } else if (abs >= 2500) {
                        status = context.getString(R.string.batt_turbo);
                    } else if (abs >= 1500) {
                        status = context.getString(R.string.batt_fast);
                    } else if (abs >= 1000) {
                        status = context.getString(R.string.batt_charging);
                    } else {
                        status = context.getString(R.string.batt_slow);
                    }
                } else {
                    status = context.getString(R.string.batt_discharging);
                    discharging = true;
                }
                return (discharging ? "-" : "") + abs + " mA" + " · " + status;
            }
        } catch (Exception ignored) {
        }
        return "n/a";
    }

    public static int getSignalDbm() {
        // Fresh listener cache wins; no telephony work needed.
        if (System.currentTimeMillis() - cachedSignalTime < 15000 && cachedSignalDbm != -200) {
            return cachedSignalDbm;
        }
        Context context;
        TelephonyManager telephonyManager = null;
        try {
            context = AppContext.get();
            telephonyManager = (TelephonyManager) context.getSystemService("phone");
        } catch (Exception e) {
            Log.e("SystemStats", "Signal error: " + e.getMessage());
            context = null;
        }
        if (telephonyManager == null || context == null) {
            return -200;
        }
        if (Build.VERSION.SDK_INT >= 23 && context.checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") != 0) {
            return -200;
        }
        List<CellInfo> cellInfos = null;
        try {
            cellInfos = telephonyManager.getAllCellInfo();
        } catch (SecurityException e) {
            return -200;
        } catch (Exception e) {
            return -200;
        }
        if (cellInfos != null && !cellInfos.isEmpty()) {
            for (CellInfo cellInfo : cellInfos) {
                if (cellInfo.isRegistered()) {
                    if (cellInfo instanceof CellInfoLte) {
                        return ((CellInfoLte) cellInfo).getCellSignalStrength().getDbm();
                    }
                    if (cellInfo instanceof CellInfoWcdma) {
                        return ((CellInfoWcdma) cellInfo).getCellSignalStrength().getDbm();
                    }
                    if (cellInfo instanceof CellInfoGsm) {
                        return ((CellInfoGsm) cellInfo).getCellSignalStrength().getDbm();
                    }
                    if (Build.VERSION.SDK_INT >= 29 && cellInfo instanceof CellInfoNr) {
                        return ((CellInfoNr) cellInfo).getCellSignalStrength().getDbm();
                    }
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            SignalStrength signalStrength = null;
            try {
                signalStrength = telephonyManager.getSignalStrength();
            } catch (SecurityException e) {
                return -200;
            } catch (Exception e) {
                return -200;
            }
            if (signalStrength != null) {
                for (CellSignalStrength cellSignalStrength : signalStrength.getCellSignalStrengths()) {
                    int dbm = cellSignalStrength.getDbm();
                    if (dbm >= -150 && dbm <= -30) {
                        return dbm;
                    }
                }
            }
        }
        return -200;
    }

    // Signal level 0..4 from TelephonyManager when it can answer,
    // else the listener cache. -1 when neither has one.
    public static int getSignalLevel() {
        if (cachedSignalLevel >= 0
                && System.currentTimeMillis() - cachedSignalTime < 60000) {
            return cachedSignalLevel;
        }
        try {
            Context context = AppContext.get();
            TelephonyManager tm = context != null
                    ? (TelephonyManager) context.getSystemService("phone") : null;
            if (tm != null && Build.VERSION.SDK_INT >= 30) {
                SignalStrength ss = tm.getSignalStrength();
                if (ss != null) {
                    return ss.getLevel();
                }
            }
        } catch (Exception ignored) {
        }
        return cachedSignalLevel;
    }

    private static String readFile(String path) {
        try {
            BufferedReader reader = new BufferedReader(new FileReader(path));
            String line = reader.readLine();
            reader.close();
            return line;
        } catch (Exception e) {
            return null;
        }
    }

    private static String readThermalByLabel(String label) {
        java.util.List<PureCalc.ThermalReading> readings = new java.util.ArrayList<>();
        for (PlainSensor sensor : readPlainThermalSensorsFull()) {
            readings.add(sensor.reading);
        }
        int pick = PureCalc.pickThermalIndex(readings, label);
        if (pick >= 0) {
            PureCalc.ThermalReading r = readings.get(pick);
            if (r.tempC > -30 && r.tempC < 150) {
                return r.tempC + "°C";
            }
        }
        // Plain reads came back empty — SELinux blocks the app from
        // the thermal nodes on some ROMs, while root can read them.
        java.util.List<PureCalc.ThermalReading> shell = getShellThermalReadings();
        int shellPick = PureCalc.pickThermalIndex(shell, label);
        if (shellPick >= 0) {
            PureCalc.ThermalReading r = shell.get(shellPick);
            if (r.tempC > -30 && r.tempC < 150) {
                return r.tempC + "°C";
            }
        }
        return "";
    }

    // ------------------------------------------------------------------
    // Thermal enumeration through the root shell. One batched command
    // dumps every zone's index, type and temp; the result is parsed
    // by PureCalc and cached for a few seconds so the sensor list,
    // the overlay temp and the recorder all share one shell call
    // instead of one per reader.
    // ------------------------------------------------------------------
    private static final String THERMAL_DUMP_COMMAND =
            "for d in /sys/class/thermal/thermal_zone*; do "
                    + "i=${d##*thermal_zone}; "
                    + "t=$(cat $d/type 2>/dev/null); "
                    + "v=$(cat $d/temp 2>/dev/null); "
                    + "echo \"$i|$t|$v\"; done";
    private static final long THERMAL_CACHE_TTL_MS = 10000;
    private static volatile java.util.List<PureCalc.ThermalReading> shellThermalCache;
    private static volatile long shellThermalCacheTime = 0;
    private static volatile int lastShellThermalCount = -1;

    public static synchronized java.util.List<PureCalc.ThermalReading> getShellThermalReadings() {
        long now = System.currentTimeMillis();
        if (shellThermalCache != null && now - shellThermalCacheTime < THERMAL_CACHE_TTL_MS) {
            return shellThermalCache;
        }
        java.util.List<PureCalc.ThermalReading> parsed =
                PureCalc.parseThermalDump(PersistentShell.exec(THERMAL_DUMP_COMMAND));
        shellThermalCache = parsed;
        shellThermalCacheTime = now;
        if (parsed.size() != lastShellThermalCount) {
            lastShellThermalCount = parsed.size();
            DiagLog.log("THERM", "root shell thermal dump: " + parsed.size() + " zones parsed");
        }
        return parsed;
    }

    // Integer temperature for a zone whose type contains the label,
    // from whichever enumeration answers (plain files first, the
    // root shell dump when SELinux blocks the plain reads). Null
    // when no matching zone answers.
    public static Integer thermalTempByLabel(String label) {
        Double value = thermalValueByLabel(label);
        return value == null ? null : (int) Math.round(value);
    }

    // One readable thermal sensor: its zone type and temperature.
    public static class ThermalSensor {
        public final String name;
        public final int tempC;
        public final double tempCDecimal;
        public final int zoneIndex;

        ThermalSensor(String name, int tempC) {
            this(name, tempC, tempC, -1);
        }

        ThermalSensor(String name, int tempC, double tempCDecimal, int zoneIndex) {
            this.name = name;
            this.tempC = tempC;
            this.tempCDecimal = tempCDecimal;
            this.zoneIndex = zoneIndex;
        }
    }

    private static volatile String lastSensorOutcome = null;

    private static void logSensorOutcome(String outcome) {
        if (!outcome.equals(lastSensorOutcome)) {
            lastSensorOutcome = outcome;
            DiagLog.log("THERM", "sensor enumeration: " + outcome);
        }
    }

    // The plain-file thermal enumeration on its own, without the
    // shell fallback, so the function test can report each path's
    // sensor count separately.
    // A plain-file sensor plus its full-precision reading, for the
    // deterministic picker.
    public static class PlainSensor {
        public final ThermalSensor sensor;
        public final PureCalc.ThermalReading reading;

        PlainSensor(ThermalSensor sensor, PureCalc.ThermalReading reading) {
            this.sensor = sensor;
            this.reading = reading;
        }
    }

    public static java.util.List<PlainSensor> readPlainThermalSensorsFull() {
        java.util.List<PlainSensor> out = new java.util.ArrayList<>();
        for (ThermalSensor sensor : readPlainThermalSensors()) {
            out.add(new PlainSensor(sensor,
                    new PureCalc.ThermalReading(sensor.zoneIndex, sensor.name,
                            sensor.tempC, sensor.tempCDecimal)));
        }
        return out;
    }

    public static java.util.List<ThermalSensor> readPlainThermalSensors() {
        java.util.List<ThermalSensor> sensors = new java.util.ArrayList<>();
        File thermalDir = new File("/sys/class/thermal/");
        File[] files = thermalDir.exists() ? thermalDir.listFiles() : null;
        if (files != null) {
            java.util.Arrays.sort(files, (a, b) -> Integer.compare(thermalZoneIndex(a.getName()), thermalZoneIndex(b.getName())));
            for (File zone : files) {
                if (!zone.getName().startsWith("thermal_zone")) {
                    continue;
                }
                String type = readFile(new File(zone, "type").getAbsolutePath());
                String temp = readFile(new File(zone, "temp").getAbsolutePath());
                if (type == null || temp == null) {
                    continue;
                }
                try {
                    int raw = Integer.parseInt(temp.trim());
                    int celsius = PureCalc.thermalToCelsius(raw);
                    if (celsius < -30 || celsius > 150) {
                        continue;
                    }
                    String name = type.trim();
                    if (!name.isEmpty()) {
                        sensors.add(new ThermalSensor(name, celsius,
                                PureCalc.thermalToCelsiusDecimal(raw),
                                thermalZoneIndex(zone.getName())));
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return sensors;
    }

    // Every thermal zone the kernel exposes, sorted by zone index.
    // Zones whose type or temp cannot be read or parsed are skipped,
    // so the list only holds sensors that actually answer. When the
    // plain enumeration finds nothing — SELinux on the user's ROM
    // denies the app every thermal node — the root-shell dump takes
    // over so the list (and everything built on it) still works.
    public static java.util.List<ThermalSensor> getThermalSensors() {
        java.util.List<ThermalSensor> sensors = readPlainThermalSensors();
        if (!sensors.isEmpty()) {
            logSensorOutcome("plain files answered, " + sensors.size() + " sensors");
            return sensors;
        }
        java.util.List<ThermalSensor> fromShell = new java.util.ArrayList<>();
        for (PureCalc.ThermalReading reading : getShellThermalReadings()) {
            fromShell.add(new ThermalSensor(reading.name, reading.tempC));
        }
        logSensorOutcome(fromShell.isEmpty()
                ? "no path answered (plain files blocked, shell dump empty)"
                : "root shell answered, " + fromShell.size() + " sensors");
        return fromShell;
    }

    private static int thermalZoneIndex(String dirName) {
        try {
            return Integer.parseInt(dirName.substring("thermal_zone".length()));
        } catch (Exception e) {
            return Integer.MAX_VALUE;
        }
    }

    // The system thermal status from the Android Thermal API
    // (PowerManager, API 29+) — the non-root thermal source. It is
    // NOT a temperature: it is the platform's own throttling state
    // (PowerManager.THERMAL_STATUS_*), and callers must present it
    // labelled as a status, never dressed up as °C. Returns -1 when
    // the API is unavailable (older Android, no PowerManager).
    // Per-sensor °C stays with the file/shell enumeration above.
    public static int getThermalStatus(Context context) {
        if (Build.VERSION.SDK_INT < 29 || context == null) {
            return -1;
        }
        try {
            android.os.PowerManager powerManager = (android.os.PowerManager)
                    context.getSystemService(Context.POWER_SERVICE);
            if (powerManager == null) {
                return -1;
            }
            return powerManager.getCurrentThermalStatus();
        } catch (Exception e) {
            return -1;
        }
    }

    // String resource naming a PowerManager thermal status value,
    // for the labelled status line. -1 (API unavailable) maps to
    // the "unknown" wording only if a caller still asks.
    public static int thermalStatusStringRes(int status) {
        switch (status) {
            case 1:
                return R.string.thermal_status_light;
            case 2:
                return R.string.thermal_status_moderate;
            case 3:
                return R.string.thermal_status_severe;
            case 4:
                return R.string.thermal_status_critical;
            case 5:
                return R.string.thermal_status_emergency;
            case 6:
                return R.string.thermal_status_shutdown;
            case 0:
                return R.string.thermal_status_normal;
            default:
                return R.string.thermal_status_unknown;
        }
    }

    // Which path produced the latest FPS reading ("SurfaceFlinger",
    // "gfxinfo" or "none"), so the function test can name the path
    // that answered instead of just reporting a number.
    private static volatile String lastFpsSource = "none";

    // Non-root FPS path: FpsCaptureService (MediaProjection) counts
    // distinct presented frames and publishes the latest per-second
    // value here. While a published value is fresh it wins over the
    // shell paths — it measures what is actually on the screen,
    // foreground game included, with no root at all. The shell
    // paths (SurfaceFlinger latency, gfxinfo) remain the fallback
    // whenever no capture is running, and the root enhancement when
    // the capture cannot run.
    private static volatile Double projectionFps = null;
    private static volatile long projectionFpsTimeMs = 0;
    private static final long PROJECTION_FRESH_MS = 2500;

    public static void setProjectionFps(Double value) {
        projectionFps = value;
        projectionFpsTimeMs = value != null ? System.currentTimeMillis() : 0;
    }

    private static Double freshProjectionFps() {
        Double value = projectionFps;
        if (value == null) {
            return null;
        }
        return System.currentTimeMillis() - projectionFpsTimeMs <= PROJECTION_FRESH_MS
                ? value : null;
    }

    public static String getLastFpsSource() {
        if (freshProjectionFps() != null) {
            return "MediaProjection";
        }
        return lastFpsSource;
    }

    public static String getSystemFpsFromSurfaceFlinger() {
        try {
            String output = PersistentShell.exec("dumpsys SurfaceFlinger --latency");
            if (output == null) {
                return getFallbackFps();
            }
            long[] timestamps = new long[128];
            int count = 0;
            String[] lines = output.split("\n");
            for (int li = 1; li < lines.length && count < timestamps.length; li++) {
                String[] parts = lines[li].trim().split("\\s+");
                if (parts.length >= 3 && !"0".equals(parts[1])) {
                    try {
                        timestamps[count++] = Long.parseLong(parts[1]);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            if (count < 2) {
                return getFallbackFps();
            }
            long[] deltas = new long[count - 1];
            for (int i = 1; i < count; i++) {
                deltas[i - 1] = timestamps[i] - timestamps[i - 1];
            }
            // Idle gaps and stale-buffer boundaries are filtered in
            // PureCalc before averaging, so one long pause in the
            // buffer cannot drag the reading down.
            double fps = PureCalc.fpsFromFrameDeltasNs(deltas);
            if (Double.isNaN(fps)) {
                return getFallbackFps();
            }
            lastFpsSource = "SurfaceFlinger";
            return String.format(Locale.US, "FPS: %.1f", fps);
        } catch (Exception e) {
            Log.e("FPS_ERROR", "Gagal ambil FPS", e);
            return getFallbackFps();
        }
    }

    public static void startFpsMonitorThread() {
        if (!fpsMonitorRunning) {
            fpsMonitorRunning = true;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    while (fpsMonitorRunning) {
                        try {
                            lastFpsString = getSystemFpsFromSurfaceFlinger();
                            Thread.sleep(1000);
                        } catch (Exception e) {
                            lastFpsString = "FPS: n/a";
                        }
                    }
                }
            }).start();
        }
    }

    private static String getFallbackFps() {
        try {
            String output = PersistentShell.exec("dumpsys gfxinfo com.appslayer.official");
            if (output == null) {
                lastFpsSource = "none";
                return "FPS: n/a";
            }
            double total = 0;
            int count = 0;
            for (String rawLine : output.split("\n")) {
                String line = rawLine.trim();
                if (line.matches("^\\d+\\.\\d+\\s+\\d+\\.\\d+\\s+\\d+\\.\\d+$")) {
                    String[] parts = line.split("\\s+");
                    total += Double.parseDouble(parts[0]) + Double.parseDouble(parts[1]) + Double.parseDouble(parts[2]);
                    count++;
                }
            }
            if (count == 0) {
                lastFpsSource = "none";
                return "FPS: n/a";
            }
            lastFpsSource = "gfxinfo";
            return String.format(Locale.US, "FPS: %.1f", 1000.0d / (total / count));
        } catch (Exception e) {
            Log.e("FPS_FALLBACK", "Gagal fallback FPS", e);
            lastFpsSource = "none";
            return "FPS: n/a";
        }
    }

    public static String getFps() {
        Double projected = freshProjectionFps();
        if (projected != null) {
            return String.format(Locale.US, "FPS: %.1f", projected);
        }
        return lastFpsString;
    }

    // The latest FPS reading as a number, for the recorder. Null
    // while the sampler has no reading ("FPS: ..." / "FPS: n/a").
    public static Double getFpsValue() {
        Double projected = freshProjectionFps();
        if (projected != null) {
            return projected;
        }
        return PureCalc.parseFpsValue(lastFpsString);
    }

    // CPU temperature with one decimal ("33.5°C"), from the raw
    // millidegree zone value. Null when no CPU zone answers.
    public static String getCpuTempDecimal() {
        Double value = thermalValueByLabel("cpu");
        return value == null ? null : String.format(Locale.US, "%.1f°C", value);
    }

    // Numeric CPU / GPU temperatures for the FPS recorder. Null when
    // no matching zone answers.
    public static Double getCpuTempValue() {
        return thermalValueByLabel("cpu");
    }

    public static Double getGpuTempValue() {
        return thermalValueByLabel("gpu");
    }

    private static Double thermalValueByLabel(String label) {
        java.util.List<PureCalc.ThermalReading> readings = new java.util.ArrayList<>();
        for (ThermalSensor sensor : readPlainThermalSensors()) {
            readings.add(new PureCalc.ThermalReading(sensor.zoneIndex, sensor.name,
                    sensor.tempC, sensor.tempCDecimal));
        }
        int pick = PureCalc.pickThermalIndex(readings, label);
        if (pick >= 0) {
            return readings.get(pick).tempCDecimal;
        }
        java.util.List<PureCalc.ThermalReading> shell = getShellThermalReadings();
        int shellPick = PureCalc.pickThermalIndex(shell, label);
        if (shellPick >= 0) {
            return shell.get(shellPick).tempCDecimal;
        }
        return null;
    }

    // Whether the user has granted this app usage access (the
    // system toggle behind Settings.ACTION_USAGE_ACCESS_SETTINGS).
    // The AppOps mode is the standard check; some ROMs keep
    // reporting MODE_DEFAULT even with the toggle on, so a usage
    // stats query that actually returns rows counts as granted
    // too. Without the grant both probes come back empty — they
    // never prompt and never throw.
    public static boolean hasUsageAccess(Context context) {
        if (context == null) {
            return false;
        }
        try {
            android.app.AppOpsManager ops = (android.app.AppOpsManager)
                    context.getSystemService(Context.APP_OPS_SERVICE);
            if (ops != null && ops.checkOpNoThrow(
                    android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(), context.getPackageName())
                    == android.app.AppOpsManager.MODE_ALLOWED) {
                return true;
            }
        } catch (Exception ignored) {
        }
        try {
            android.app.usage.UsageStatsManager manager =
                    (android.app.usage.UsageStatsManager)
                            context.getSystemService(Context.USAGE_STATS_SERVICE);
            if (manager == null) {
                return false;
            }
            long end = System.currentTimeMillis();
            java.util.List<android.app.usage.UsageStats> stats = manager.queryUsageStats(
                    android.app.usage.UsageStatsManager.INTERVAL_DAILY,
                    end - 24L * 60 * 60 * 1000, end);
            return stats != null && !stats.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    // The foreground app's package without root, from usage stats.
    // Answers only when the user has granted this app usage access
    // in the system settings — without the grant the query simply
    // returns no events (it never throws and never prompts), so
    // this is safe to try first and fall back to the shell. The
    // latest resumed activity in the last ten minutes that is not
    // this app itself wins.
    public static String getForegroundPackageNoRoot(Context context) {
        if (context == null) {
            return null;
        }
        try {
            android.app.usage.UsageStatsManager manager =
                    (android.app.usage.UsageStatsManager)
                            context.getSystemService(Context.USAGE_STATS_SERVICE);
            if (manager == null) {
                return null;
            }
            long end = System.currentTimeMillis();
            android.app.usage.UsageEvents events = manager.queryEvents(end - 10 * 60 * 1000, end);
            if (events == null) {
                return null;
            }
            String own = context.getPackageName();
            String foreground = null;
            android.app.usage.UsageEvents.Event event =
                    new android.app.usage.UsageEvents.Event();
            while (events.hasNextEvent()) {
                events.getNextEvent(event);
                // ACTIVITY_RESUMED (the pre-29 name MOVE_TO_FOREGROUND
                // has the same value, and the constant is inlined).
                if (event.getEventType() == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED) {
                    String pkg = event.getPackageName();
                    if (pkg != null && !pkg.equals(own)) {
                        foreground = pkg;
                    }
                }
            }
            return foreground;
        } catch (Exception e) {
            return null;
        }
    }

    // The foreground app's package, read through the root shell.
    // `dumpsys activity activities` names the top resumed activity
    // on most ROMs; the focused window from `dumpsys window` is the
    // fallback. Best-effort by nature: null when neither answers.
    public static String getForegroundPackage() {
        String pkg = PureCalc.parseForegroundPackage(runShellCommand("dumpsys activity activities"));
        if (pkg != null) {
            return pkg;
        }
        return PureCalc.parseForegroundPackage(runShellCommand("dumpsys window windows"));
    }

    // Top processes by CPU as overlay text ("name 12%" lines), from
    // one `top` snapshot on the root shell. Toybox accepts the -b
    // batch flag; if a ROM's top rejects it, the plain one-shot form
    // is tried before giving up. Null when nothing parses, so the
    // caller keeps the previous text instead of blanking the window.
    public static String getTopProcesses(int limit) {
        String text = PureCalc.formatTopProcesses(
                PureCalc.parseTopProcesses(runShellCommand("top -b -n 1"), limit));
        if (text != null) {
            return text;
        }
        return PureCalc.formatTopProcesses(
                PureCalc.parseTopProcesses(runShellCommand("top -n 1"), limit));
    }

    // The combined single-line chip the FPS window shows:
    // "CPU: 12% GPU: 19% FPS: 0.0 33.5°C" — CPU load, GPU load,
    // current FPS and CPU temperature on one line.
    public static String getCombinedChip() {
        int cpu = getCpuUsagePercent();
        int gpu = getGpuUsagePercent();
        String fps = lastFpsString != null && lastFpsString.startsWith("FPS: ")
                ? lastFpsString.substring("FPS: ".length()) : "...";
        StringBuilder sb = new StringBuilder();
        sb.append("CPU: ").append(cpu >= 0 ? cpu + "%" : "...");
        sb.append(" GPU: ").append(gpu >= 0 ? gpu + "%" : "...");
        sb.append(" FPS: ").append(fps);
        String temp = getCpuTempDecimal();
        if (temp != null) {
            sb.append(" ").append(temp);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Compact values for the mini overlay bar, plus the battery
    // voltage reader the Battery Info power row needs.
    // ------------------------------------------------------------------

    private static final CpuLoadTracker aggregateCpuTracker = new CpuLoadTracker();

    // Real CPU usage in percent, from the delta between two
    // /proc/stat reads on this tracker's own snapshot — other
    // callers (the classic window) hold their own tracker and can
    // no longer steal this interval. -1 until a second sample.
    public static int getCpuUsagePercent() {
        return aggregateCpuTracker.aggregateLoad();
    }

    // Real GPU load in percent from a busy/utilization node. -1
    // when the GPU exposes no load node — a frequency position is
    // not a load and is never reported as one.
    public static int getGpuUsagePercent() {
        Integer load = readGpuLoadPercent();
        return load == null ? -1 : load;
    }

    // Used RAM in percent, computed exactly like getRamUsage()
    // (memory + swap combined). -1 when /proc/meminfo cannot be read.
    public static int getRamUsagePercent() {
        long total = 0;
        long available = 0;
        long swapTotal = 0;
        long swapFree = 0;
        try {
            BufferedReader reader = new BufferedReader(new FileReader("/proc/meminfo"));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("MemTotal:")) {
                    total = Long.parseLong(line.replaceAll("\\D+", ""));
                } else if (line.startsWith("MemAvailable:")) {
                    available = Long.parseLong(line.replaceAll("\\D+", ""));
                } else if (line.startsWith("SwapTotal:")) {
                    swapTotal = Long.parseLong(line.replaceAll("\\D+", ""));
                } else if (line.startsWith("SwapFree:")) {
                    swapFree = Long.parseLong(line.replaceAll("\\D+", ""));
                }
            }
            reader.close();
        } catch (Exception e) {
            return -1;
        }
        long totalAll = total + swapTotal;
        if (totalAll <= 0) {
            return -1;
        }
        long usedAll = totalAll - (available + swapFree);
        return (int) ((usedAll * 100.0f) / totalAll);
    }

    // Battery voltage in millivolts: the sticky broadcast extra first,
    // then the sysfs node (microvolts), then the root shell for nodes
    // a plain read cannot open. Null when no source answers.
    public static Integer readBatteryVoltageMv() {
        Context context = AppContext.get();
        if (context != null) {
            try {
                Intent intent = context.registerReceiver(null, new IntentFilter("android.intent.action.BATTERY_CHANGED"));
                if (intent != null) {
                    int mv = intent.getIntExtra("voltage", -1);
                    if (mv > 0) {
                        return mv;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        String plain = readFile("/sys/class/power_supply/battery/voltage_now");
        Integer mv = voltageMicroToMilli(plain);
        if (mv != null) {
            return mv;
        }
        return voltageMicroToMilli(readFileWithRoot("/sys/class/power_supply/battery/voltage_now"));
    }

    private static Integer voltageMicroToMilli(String microVolts) {
        if (microVolts == null) {
            return null;
        }
        try {
            int uv = Integer.parseInt(microVolts.trim());
            return uv > 0 ? uv / 1000 : null;
        } catch (Exception e) {
            return null;
        }
    }
}
