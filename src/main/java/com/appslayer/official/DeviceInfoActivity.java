package com.appslayer.official;

import android.app.ActionBar;
import android.app.Activity;
import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaDrm;
import android.net.TrafficStats;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.SystemClock;
import android.view.MenuItem;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

// Device Info: a read-only system summary plus the live CPU, GPU
// and network figures. Everything is read from public APIs and the
// usual sysfs/procfs nodes; polling runs only while this screen is
// visible (started in onResume, stopped in onPause), and the reads
// happen on a worker thread so the UI never blocks on file I/O.
public class DeviceInfoActivity extends Activity {

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SystemStats.CpuLoadTracker cpuTracker = new SystemStats.CpuLoadTracker();
    private LinearLayout body;
    private boolean ticking = false;
    private long lastRxBytes = -1;
    private long lastTxBytes = -1;
    private long lastTrafficTime = 0;

    // Section -> rows (label -> value view), rebuilt once; values
    // are updated in place on every tick.
    private final Map<String, TextView> valueViews = new LinkedHashMap<>();
    private TextView cpuRowsView;
    private TextView sensorListView;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!ticking) {
                return;
            }
            refreshLive();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        setTitle(getString(R.string.dev_title));
        ActionBar actionBar = getActionBar();
        if (actionBar != null) {
            actionBar.setDisplayHomeAsUpEnabled(true);
        }
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF121212);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(12), dp(16), dp(16));
        scroll.addView(body);
        setContentView(scroll);
        buildSections();
        fillStatic();
    }

    @Override
    protected void onResume() {
        super.onResume();
        ticking = true;
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        ticking = false;
        handler.removeCallbacks(tick);
        super.onPause();
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }

    private void section(int titleRes) {
        TextView title = new TextView(this);
        title.setText(titleRes);
        title.setTextColor(0xFF4CAF50);
        title.setTextSize(15);
        title.setPadding(0, dp(14), 0, dp(4));
        body.addView(title);
    }

    private void row(String key, int labelRes) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView label = new TextView(this);
        label.setText(labelRes);
        label.setTextColor(0xFF9AA0A6);
        label.setTextSize(13);
        label.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView value = new TextView(this);
        value.setTextColor(0xFFFFFFFF);
        value.setTextSize(13);
        value.setText("—");
        row.addView(label);
        row.addView(value);
        body.addView(row);
        valueViews.put(key, value);
    }

    private TextView freeText() {
        TextView view = new TextView(this);
        view.setTextColor(0xFFFFFFFF);
        view.setTextSize(13);
        body.addView(view);
        return view;
    }

    private void buildSections() {
        section(R.string.dev_section_device);
        row("model", R.string.dev_label_model);
        row("soc", R.string.dev_label_soc);
        row("android", R.string.dev_label_android);
        row("kernel", R.string.dev_label_kernel);
        row("uptime", R.string.dev_label_uptime);
        row("fingerprint", R.string.dev_label_fingerprint);
        section(R.string.dev_section_cpu);
        row("governor", R.string.dev_label_governor);
        row("clusters", R.string.dev_label_clusters);
        row("tis", R.string.dev_label_time_in_state);
        cpuRowsView = freeText();
        section(R.string.dev_section_gpu);
        row("gpuModel", R.string.dev_label_gpu_model);
        row("gpuFreq", R.string.dev_label_gpu_freq);
        row("gpuLoad", R.string.dev_label_gpu_load);
        section(R.string.dev_section_memory);
        row("ram", R.string.dev_label_ram);
        row("zram", R.string.dev_label_zram);
        row("swap", R.string.dev_label_swap);
        row("pressure", R.string.dev_label_pressure);
        section(R.string.dev_section_storage);
        row("internal", R.string.dev_label_internal);
        row("external", R.string.dev_label_external);
        section(R.string.dev_section_display);
        row("resolution", R.string.dev_label_resolution);
        row("refresh", R.string.dev_label_refresh);
        row("density", R.string.dev_label_density);
        section(R.string.dev_section_network);
        row("throughput", R.string.dev_label_throughput);
        row("wifi", R.string.dev_label_wifi);
        row("linkSpeed", R.string.dev_label_link_speed);
        row("ip", R.string.dev_label_ip);
        section(R.string.dev_section_sensors);
        row("sensorCount", R.string.dev_label_sensor_count);
        sensorListView = freeText();
        section(R.string.dev_section_codec);
        row("codecs", R.string.dev_label_codecs);
        row("drm", R.string.dev_label_drm);
    }

    private void set(String key, String value) {
        TextView view = valueViews.get(key);
        if (view != null) {
            view.setText(value == null || value.isEmpty() ? "—" : value);
        }
    }

    private void fillStatic() {
        set("model", Build.BRAND + " " + Build.MODEL + " (" + Build.DEVICE + ")");
        set("android", Build.VERSION.RELEASE + " · SDK " + Build.VERSION.SDK_INT
                + " · " + Build.VERSION.SECURITY_PATCH);
        String fingerprint = Build.FINGERPRINT;
        set("fingerprint", fingerprint.length() > 64
                ? fingerprint.substring(0, 64) + "…" : fingerprint);
        set("soc", socModel());
        // Display
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        set("resolution", dm.widthPixels + " × " + dm.heightPixels);
        set("density", dm.densityDpi + " dpi");
        try {
            android.view.Display display = getWindowManager().getDefaultDisplay();
            set("refresh", String.format(Locale.US, "%.0f Hz", display.getRefreshRate()));
        } catch (Exception ignored) {
        }
        // Storage
        set("internal", storageText(Environment.getDataDirectory()));
        try {
            File ext = Environment.getExternalStorageDirectory();
            set("external", storageText(ext));
        } catch (Exception ignored) {
        }
        // Sensors
        try {
            SensorManager manager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
            List<Sensor> sensors = manager != null
                    ? manager.getSensorList(Sensor.TYPE_ALL) : new ArrayList<Sensor>();
            set("sensorCount", String.valueOf(sensors.size()));
            StringBuilder sb = new StringBuilder();
            for (Sensor sensor : sensors) {
                if (sb.length() > 0) {
                    sb.append("\n");
                }
                sb.append(sensor.getName()).append(" · ").append(sensor.getVendor());
            }
            sensorListView.setText(sb.toString());
        } catch (Exception ignored) {
        }
        // Codecs (count + a short name summary) and Widevine level.
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.ALL_CODECS);
            MediaCodecInfo[] infos = list.getCodecInfos();
            set("codecs", String.valueOf(infos.length));
        } catch (Exception ignored) {
        }
        set("drm", widevineLevel());
    }

    private String socModel() {
        if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != null
                && !Build.SOC_MODEL.isEmpty() && !"unknown".equalsIgnoreCase(Build.SOC_MODEL)) {
            return Build.SOC_MODEL;
        }
        String platform = systemProperty("ro.board.platform");
        return platform != null && !platform.isEmpty() ? platform : "—";
    }

    private static String systemProperty(String key) {
        try {
            Class<?> cls = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = cls.getMethod("get", String.class);
            Object value = get.invoke(null, key);
            return value != null ? value.toString() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private String widevineLevel() {
        try {
            UUID widevine = new UUID(0xEDEF8BA979D64ACEL, 0xA3C827DCD51D21EDL);
            if (!MediaDrm.isCryptoSchemeSupported(widevine)) {
                return "—";
            }
            MediaDrm drm = new MediaDrm(widevine);
            String level = drm.getPropertyString(MediaDrm.PROPERTY_SECURITY_LEVEL);
            drm.release();
            return level != null ? level.toUpperCase(Locale.US) : "—";
        } catch (Exception e) {
            return "—";
        }
    }

    private String storageText(File path) {
        try {
            StatFs fs = new StatFs(path.getAbsolutePath());
            long total = fs.getTotalBytes();
            long free = fs.getAvailableBytes();
            return getString(R.string.dev_free_of, formatGb(free), formatGb(total));
        } catch (Exception e) {
            return "—";
        }
    }

    private static String formatGb(long bytes) {
        return String.format(Locale.US, "%.1f GB", bytes / 1073741824.0d);
    }

    private void refreshLive() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final Map<String, String> out = new LinkedHashMap<>();
                collectLive(out);
                final String cpuRows = out.remove("__cpuRows");
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        for (Map.Entry<String, String> e : out.entrySet()) {
                            set(e.getKey(), e.getValue());
                        }
                        if (cpuRows != null) {
                            cpuRowsView.setText(cpuRows);
                        }
                    }
                });
            }
        }).start();
    }

    private void collectLive(Map<String, String> out) {
        String kernel = readWholeFile("/proc/version");
        if (kernel != null && kernel.length() > 90) {
            kernel = kernel.substring(0, 90) + "…";
        }
        out.put("kernel", kernel);
        long upSeconds = SystemClock.elapsedRealtime() / 1000;
        out.put("uptime", String.format(Locale.US, "%d:%02d:%02d",
                upSeconds / 3600, (upSeconds % 3600) / 60, upSeconds % 60));
        // CPU
        int cores = Runtime.getRuntime().availableProcessors();
        long[] maxFreq = new long[cores];
        StringBuilder cpuRows = new StringBuilder();
        int[] loads = cpuTracker.perCoreLoad();
        String governor = null;
        for (int i = 0; i < cores; i++) {
            String base = "/sys/devices/system/cpu/cpu" + i + "/cpufreq/";
            Long cur = PureCalc.parseRawLong(readFile(base + "scaling_cur_freq"));
            Long max = PureCalc.parseRawLong(readFile(base + "cpuinfo_max_freq"));
            maxFreq[i] = max != null ? max : -1;
            if (governor == null) {
                governor = readFile(base + "scaling_governor");
            }
            if (cpuRows.length() > 0) {
                cpuRows.append("\n");
            }
            cpuRows.append(getString(R.string.dev_core_line, i,
                    cur != null ? (int) (cur / 1000) : 0,
                    loads != null && i < loads.length && loads[i] >= 0
                            ? loads[i] + "%" : "—"));
        }
        out.put("__cpuRows", cpuRows.toString());
        out.put("governor", governor);
        int[][] clusters = PureCalc.groupCoresByMaxFreq(maxFreq);
        StringBuilder clusterText = new StringBuilder();
        for (int g = 0; g < clusters.length; g++) {
            if (g > 0) {
                clusterText.append("\n");
            }
            StringBuilder members = new StringBuilder();
            for (int idx : clusters[g]) {
                if (members.length() > 0) {
                    members.append(",");
                }
                members.append(idx);
            }
            long max = clusters[g].length > 0 ? maxFreq[clusters[g][0]] : -1;
            clusterText.append(getString(R.string.dev_cluster_line, g + 1,
                    members.toString(), max > 0 ? (int) (max / 1000) : 0));
        }
        out.put("clusters", clusterText.toString());
        out.put("tis", PureCalc.summarizeTimeInState(
                readWholeFile("/sys/devices/system/cpu/cpu0/cpufreq/stats/time_in_state"), 3));
        // GPU
        long[] gpuFreqs = SystemStats.readGpuFreqs();
        out.put("gpuModel", SystemStats.getGpuName());
        out.put("gpuFreq", gpuFreqs[0] > 0 ? (gpuFreqs[0] / 1000000) + " MHz" : "—");
        Integer gpuLoad = SystemStats.readGpuLoadPercent();
        out.put("gpuLoad", gpuLoad != null ? gpuLoad + "%" : "—");
        // Memory
        Map<String, Long> mem = readMeminfo();
        Long memTotal = mem.get("MemTotal");
        Long memAvail = mem.get("MemAvailable");
        if (memTotal != null && memAvail != null) {
            out.put("ram", getString(R.string.dev_free_of,
                    formatGb(memAvail * 1024), formatGb(memTotal * 1024)));
        }
        long[] mm = PureCalc.parseMmStat(readWholeFile("/sys/block/zram0/mm_stat"));
        if (mm != null && mm[0] > 0) {
            out.put("zram", formatGb(mm[2]) + " / " + formatGb(mm[0])
                    + " (" + Math.round(mm[1] * 100.0d / mm[0]) + "%)");
        }
        Long swapTotal = mem.get("SwapTotal");
        Long swapFree = mem.get("SwapFree");
        if (swapTotal != null && swapFree != null) {
            out.put("swap", getString(R.string.dev_free_of,
                    formatGb(swapFree * 1024), formatGb(swapTotal * 1024)));
        }
        Double cpuPsi = PureCalc.parsePressureAvg10(readWholeFile("/proc/pressure/cpu"));
        Double memPsi = PureCalc.parsePressureAvg10(readWholeFile("/proc/pressure/memory"));
        Double ioPsi = PureCalc.parsePressureAvg10(readWholeFile("/proc/pressure/io"));
        if (cpuPsi != null || memPsi != null || ioPsi != null) {
            out.put("pressure", String.format(Locale.US, "CPU %.2f · Mem %.2f · IO %.2f",
                    cpuPsi != null ? cpuPsi : 0, memPsi != null ? memPsi : 0,
                    ioPsi != null ? ioPsi : 0));
        }
        // Network throughput from TrafficStats deltas.
        long rx = TrafficStats.getTotalRxBytes();
        long tx = TrafficStats.getTotalTxBytes();
        long now = System.currentTimeMillis();
        if (lastRxBytes >= 0 && now > lastTrafficTime) {
            double seconds = (now - lastTrafficTime) / 1000.0d;
            long down = Math.round((rx - lastRxBytes) / seconds);
            long up = Math.round((tx - lastTxBytes) / seconds);
            out.put("throughput", PureCalc.formatBytesPerSec(down)
                    + " / " + PureCalc.formatBytesPerSec(up));
        }
        lastRxBytes = rx;
        lastTxBytes = tx;
        lastTrafficTime = now;
        collectWifi(out);
        out.put("ip", localIp());
    }

    private void collectWifi(Map<String, String> out) {
        try {
            WifiManager wifi = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) {
                return;
            }
            WifiInfo info = wifi.getConnectionInfo();
            if (info == null) {
                return;
            }
            String ssid = info.getSSID();
            // SSID needs location permission on modern Android; the
            // system returns a placeholder without it. Show the dash
            // instead of the placeholder.
            if (ssid != null && !"<unknown ssid>".equals(ssid)) {
                out.put("wifi", ssid.replace("\"", "") + " · " + info.getRssi() + " dBm"
                        + " · " + info.getFrequency() + " MHz");
            }
            out.put("linkSpeed", info.getLinkSpeed() + " Mbps");
        } catch (Exception ignored) {
        }
    }

    private String localIp() {
        try {
            List<NetworkInterface> ifaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface iface : ifaces) {
                for (java.net.InetAddress addr : Collections.list(iface.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "—";
    }

    private Map<String, Long> readMeminfo() {
        Map<String, Long> out = new LinkedHashMap<>();
        try {
            BufferedReader reader = new BufferedReader(new FileReader("/proc/meminfo"));
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.split(":");
                if (parts.length == 2) {
                    Long value = PureCalc.parseRawLong(parts[1].replace("kB", "").trim());
                    if (value != null) {
                        out.put(parts[0].trim(), value);
                    }
                }
            }
            reader.close();
        } catch (Exception ignored) {
        }
        return out;
    }

    private static String readFile(String path) {
        try {
            BufferedReader reader = new BufferedReader(new FileReader(path));
            String line = reader.readLine();
            reader.close();
            return line != null ? line.trim() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String readWholeFile(String path) {
        try {
            StringBuilder sb = new StringBuilder();
            BufferedReader reader = new BufferedReader(new FileReader(path));
            String line;
            while ((line = reader.readLine()) != null) {
                if (sb.length() > 0) {
                    sb.append("\n");
                }
                sb.append(line);
            }
            reader.close();
            String out = sb.toString().trim();
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;
        }
    }
}
