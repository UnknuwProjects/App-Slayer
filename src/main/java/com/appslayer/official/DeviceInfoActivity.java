package com.appslayer.official;

import android.app.ActionBar;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaDrm;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.TrafficStats;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MenuItem;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

// Device Info as a gaming console: a hero ring gauge with the
// live CPU load (or CPU temperature when load cannot be read), a
// load sparkline, and every reading grouped into cards with meter
// bars. Polling runs only while the screen is visible and the
// reads happen on a worker thread.
//
// Every reading has two paths. The non-root path comes first —
// public APIs and world-readable nodes, the same sources CPU-Z
// uses (GL_RENDERER for the GPU model, os.version for the kernel,
// /proc/stat for load, with a plain `cat` exec retry when a direct
// read is blocked). When the app's root shell is already up, one
// batched root read per poll refreshes the values root can see
// better (devfreq GPU nodes, zram mm_stat, pressure, /proc/stat)
// and those win. Without root the batch simply never answers and
// the non-root values stand. Nothing is ever invented: a reading
// no path can produce stays "—".
public class DeviceInfoActivity extends Activity {

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SystemStats.CpuLoadTracker cpuTracker = new SystemStats.CpuLoadTracker();
    private LinearLayout body;
    private boolean ticking = false;
    private long lastRxBytes = -1;
    private long lastTxBytes = -1;
    private long lastTrafficTime = 0;
    private double prevUptime = -1;
    private double prevIdle = -1;

    // Text rows by key, updated in place on every tick.
    private final Map<String, TextView> valueViews = new LinkedHashMap<>();
    private TextView sensorListView;

    // Console widgets.
    private GaugeRingView heroGauge;
    private SparklineView sparkline;
    private TextView flankCpuValue;
    private TextView flankGpuValue;
    private LinearLayout cpuCoresBox;
    private TextView[] coreLabels;
    private MeterBarView[] coreBars;
    private boolean cpuCoresBuilt = false;
    private MeterBarView gpuFreqBar;
    private MeterBarView gpuLoadBar;
    private MeterBarView ramBar;
    private MeterBarView zramBar;
    private MeterBarView swapBar;
    private MeterBarView storageBar;
    private GaugeRingView battGauge;
    private TextView battDetailView;
    private final List<Integer> loadHistory = new ArrayList<>();

    // Numeric side of one poll, applied to the widgets on the UI
    // thread together with the text rows.
    private static class Live {
        int aggLoad = -1;
        int[] coreLoads;
        long[] coreCurKhz;
        long[] coreMaxKhz;
        long gpuCurHz = -1;
        long gpuMaxHz = -1;
        Integer gpuLoad;
        double ramFrac = -1;
        double zramFrac = -1;
        double swapFrac = -1;
        double storageFrac = -1;
        int battLevel = -1;
        String battDetail;
        Integer cpuTempC;
        Integer gpuTempC;
    }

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
        fetchGpuModel();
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

    // ----------------------------------------------------------------
    // Layout: cards in the app's card language, console widgets on
    // top. All sections from the old list survive; only the
    // presentation changed.
    // ----------------------------------------------------------------

    private LinearLayout newCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.card_background);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        return card;
    }

    private LinearLayout card(int titleRes) {
        LinearLayout card = newCard();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);
        if (titleRes != 0) {
            TextView title = new TextView(this);
            title.setText(titleRes);
            title.setTextColor(0xFF4CAF50);
            title.setTextSize(13);
            title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            title.setPadding(0, 0, 0, dp(8));
            card.addView(title);
        }
        body.addView(card);
        return card;
    }

    private void row(LinearLayout parent, String key, int labelRes) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(2), 0, dp(2));
        TextView label = new TextView(this);
        label.setText(labelRes);
        label.setTextColor(0xFF9AA0A6);
        label.setTextSize(13);
        label.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView value = new TextView(this);
        value.setTextColor(0xFFFFFFFF);
        value.setTextSize(13);
        value.setText("—");
        value.setGravity(Gravity.END);
        row.addView(label);
        row.addView(value);
        parent.addView(row);
        valueViews.put(key, value);
    }

    // A label/value row with a meter bar under it.
    private MeterBarView meterRow(LinearLayout parent, String key, int labelRes) {
        row(parent, key, labelRes);
        MeterBarView bar = new MeterBarView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(8));
        lp.topMargin = dp(2);
        lp.bottomMargin = dp(6);
        bar.setLayoutParams(lp);
        parent.addView(bar);
        return bar;
    }

    private TextView freeText(LinearLayout parent) {
        TextView view = new TextView(this);
        view.setTextColor(0xFFFFFFFF);
        view.setTextSize(13);
        parent.addView(view);
        return view;
    }

    private LinearLayout flank(int labelRes, TextView[] valueOut) {
        LinearLayout flank = new LinearLayout(this);
        flank.setOrientation(LinearLayout.VERTICAL);
        flank.setGravity(Gravity.CENTER);
        flank.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView label = new TextView(this);
        label.setText(labelRes);
        label.setTextColor(0xFF9AA0A6);
        label.setTextSize(11);
        label.setGravity(Gravity.CENTER);
        TextView value = new TextView(this);
        value.setTextColor(0xFFFFFFFF);
        value.setTextSize(17);
        value.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        value.setGravity(Gravity.CENTER);
        value.setText("—");
        flank.addView(label);
        flank.addView(value);
        valueOut[0] = value;
        return flank;
    }

    private void buildSections() {
        // Hero console card.
        LinearLayout hero = card(0);
        LinearLayout heroRow = new LinearLayout(this);
        heroRow.setOrientation(LinearLayout.HORIZONTAL);
        heroRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView[] cpuFlank = new TextView[1];
        TextView[] gpuFlank = new TextView[1];
        heroRow.addView(flank(R.string.dev_section_cpu, cpuFlank));
        flankCpuValue = cpuFlank[0];
        heroGauge = new GaugeRingView(this);
        heroGauge.setLayoutParams(new LinearLayout.LayoutParams(dp(132), dp(132)));
        heroRow.addView(heroGauge);
        heroRow.addView(flank(R.string.dev_section_gpu, gpuFlank));
        flankGpuValue = gpuFlank[0];
        hero.addView(heroRow);
        sparkline = new SparklineView(this);
        LinearLayout.LayoutParams sparkLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(36));
        sparkLp.topMargin = dp(10);
        sparkline.setLayoutParams(sparkLp);
        hero.addView(sparkline);

        // CPU card: per-core bars first, summary rows under.
        LinearLayout cpuCard = card(R.string.dev_section_cpu);
        cpuCoresBox = new LinearLayout(this);
        cpuCoresBox.setOrientation(LinearLayout.VERTICAL);
        cpuCard.addView(cpuCoresBox);
        row(cpuCard, "governor", R.string.dev_label_governor);
        row(cpuCard, "clusters", R.string.dev_label_clusters);
        row(cpuCard, "tis", R.string.dev_label_time_in_state);

        // GPU card: model big, then freq/load meters.
        LinearLayout gpuCard = card(R.string.dev_section_gpu);
        TextView gpuModel = new TextView(this);
        gpuModel.setTextColor(0xFFFFFFFF);
        gpuModel.setTextSize(16);
        gpuModel.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        gpuModel.setText("—");
        gpuModel.setPadding(0, 0, 0, dp(6));
        gpuCard.addView(gpuModel);
        valueViews.put("gpuModel", gpuModel);
        gpuFreqBar = meterRow(gpuCard, "gpuFreq", R.string.dev_label_gpu_freq);
        gpuLoadBar = meterRow(gpuCard, "gpuLoad", R.string.dev_label_gpu_load);

        // Memory card.
        LinearLayout memCard = card(R.string.dev_section_memory);
        ramBar = meterRow(memCard, "ram", R.string.dev_label_ram);
        zramBar = meterRow(memCard, "zram", R.string.dev_label_zram);
        swapBar = meterRow(memCard, "swap", R.string.dev_label_swap);
        row(memCard, "pressure", R.string.dev_label_pressure);

        // Tiles: storage + display, then network + battery.
        LinearLayout grid1 = gridRow();
        LinearLayout storageTile = tile(grid1, R.string.dev_section_storage, false);
        row(storageTile, "internal", R.string.dev_label_internal);
        storageBar = new MeterBarView(this);
        LinearLayout.LayoutParams storageBarLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(8));
        storageBarLp.topMargin = dp(2);
        storageBarLp.bottomMargin = dp(6);
        storageBar.setLayoutParams(storageBarLp);
        storageTile.addView(storageBar);
        row(storageTile, "external", R.string.dev_label_external);
        LinearLayout displayTile = tile(grid1, R.string.dev_section_display, true);
        row(displayTile, "resolution", R.string.dev_label_resolution);
        row(displayTile, "refresh", R.string.dev_label_refresh);
        row(displayTile, "density", R.string.dev_label_density);
        body.addView(grid1);

        LinearLayout grid2 = gridRow();
        LinearLayout networkTile = tile(grid2, R.string.dev_section_network, false);
        row(networkTile, "throughput", R.string.dev_label_throughput);
        row(networkTile, "wifi", R.string.dev_label_wifi);
        row(networkTile, "linkSpeed", R.string.dev_label_link_speed);
        row(networkTile, "ip", R.string.dev_label_ip);
        LinearLayout batteryTile = tile(grid2, R.string.battery_status, true);
        LinearLayout battRow = new LinearLayout(this);
        battRow.setOrientation(LinearLayout.HORIZONTAL);
        battRow.setGravity(Gravity.CENTER_VERTICAL);
        battGauge = new GaugeRingView(this);
        battGauge.setLayoutParams(new LinearLayout.LayoutParams(dp(64), dp(64)));
        battRow.addView(battGauge);
        battDetailView = new TextView(this);
        battDetailView.setTextColor(0xFFFFFFFF);
        battDetailView.setTextSize(13);
        battDetailView.setPadding(dp(10), 0, 0, 0);
        battDetailView.setText("—");
        battRow.addView(battDetailView);
        batteryTile.addView(battRow);
        body.addView(grid2);

        // Device & System card.
        LinearLayout deviceCard = card(R.string.dev_section_device);
        row(deviceCard, "model", R.string.dev_label_model);
        row(deviceCard, "soc", R.string.dev_label_soc);
        row(deviceCard, "android", R.string.dev_label_android);
        row(deviceCard, "kernel", R.string.dev_label_kernel);
        row(deviceCard, "uptime", R.string.dev_label_uptime);
        row(deviceCard, "fingerprint", R.string.dev_label_fingerprint);

        // Sensors card.
        LinearLayout sensorsCard = card(R.string.dev_section_sensors);
        row(sensorsCard, "sensorCount", R.string.dev_label_sensor_count);
        sensorListView = freeText(sensorsCard);

        // Codecs & DRM card.
        LinearLayout codecCard = card(R.string.dev_section_codec);
        row(codecCard, "codecs", R.string.dev_label_codecs);
        row(codecCard, "drm", R.string.dev_label_drm);
    }

    private LinearLayout gridRow() {
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        grid.setLayoutParams(lp);
        return grid;
    }

    private LinearLayout tile(LinearLayout grid, int titleRes, boolean second) {
        LinearLayout tile = newCard();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        if (second) {
            lp.leftMargin = dp(10);
        }
        tile.setLayoutParams(lp);
        TextView title = new TextView(this);
        title.setText(titleRes);
        title.setTextColor(0xFF4CAF50);
        title.setTextSize(13);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setPadding(0, 0, 0, dp(8));
        tile.addView(title);
        grid.addView(tile);
        return tile;
    }

    private void set(String key, String value) {
        TextView view = valueViews.get(key);
        if (view != null) {
            view.setText(value == null || value.isEmpty() ? "—" : value);
        }
    }

    // ----------------------------------------------------------------
    // Static values (read once).
    // ----------------------------------------------------------------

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
            StatFs fs = new StatFs(Environment.getDataDirectory().getAbsolutePath());
            long total = fs.getTotalBytes();
            long free = fs.getAvailableBytes();
            if (total > 0) {
                storageBar.setFraction(1 - (double) free / total);
            }
        } catch (Exception ignored) {
        }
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
            String level = drm.getPropertyString("securityLevel");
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

    // GPU model from OpenGL (CPU-Z's source), with the sysfs name
    // as fallback. Runs once, off the UI thread.
    private void fetchGpuModel() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String[] gl = GpuGlReader.fetch();
                String name = gl[1] != null ? gl[1] : SystemStats.getGpuName();
                final String model = name;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        set("gpuModel", model);
                    }
                });
            }
        }).start();
    }

    // ----------------------------------------------------------------
    // Live values (one poll per second while visible).
    // ----------------------------------------------------------------

    private void refreshLive() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final Map<String, String> out = new LinkedHashMap<>();
                final Live live = new Live();
                collectLive(out, live);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        for (Map.Entry<String, String> e : out.entrySet()) {
                            set(e.getKey(), e.getValue());
                        }
                        applyLive(live);
                    }
                });
            }
        }).start();
    }

    private void collectLive(Map<String, String> out, Live live) {
        // One batched root read for the whole poll; null when the
        // root shell is not up, in which case every reading below
        // keeps its non-root value.
        String batch = SystemStats.readDeviceRootBatch();

        // Kernel: /proc/version, then os.version (CPU-Z's source),
        // then osrelease; a `cat` retry and the root read can still
        // rescue /proc/version itself.
        String kernel = PureCalc.pickKernelVersion(readWholeFile("/proc/version"),
                System.getProperty("os.version"),
                readWholeFile("/proc/sys/kernel/osrelease"));
        if (kernel == null) {
            kernel = PureCalc.pickKernelVersion(
                    readViaCat("/proc/version", 4096), null, null);
        }
        String rootKernel = PureCalc.keyedValue(batch, "KERN");
        if (rootKernel != null) {
            kernel = PureCalc.pickKernelVersion(rootKernel, null, null);
        }
        out.put("kernel", kernel);
        long upSeconds = SystemClock.elapsedRealtime() / 1000;
        out.put("uptime", String.format(Locale.US, "%d:%02d:%02d",
                upSeconds / 3600, (upSeconds % 3600) / 60, upSeconds % 60));

        // CPU load: /proc/stat direct, then via `cat`, then from
        // the root batch — the first source that answers feeds the
        // tracker, so the delta state is never mixed.
        int cores = Runtime.getRuntime().availableProcessors();
        List<long[]> statLines = PureCalc.parseProcStat(readWholeFile("/proc/stat"));
        if (statLines == null) {
            statLines = PureCalc.parseProcStat(readViaCat("/proc/stat", 16384));
        }
        int[] loads = null;
        if (statLines != null) {
            loads = cpuTracker.perCoreLoadFromLines(statLines);
        } else if (batch != null) {
            List<long[]> rootLines = PureCalc.parseProcStat(batch);
            if (rootLines != null) {
                loads = cpuTracker.perCoreLoadFromLines(rootLines);
            }
        }
        live.coreLoads = loads;
        int agg = cpuTracker.lastAggregateLoad();
        if (agg < 0) {
            // No /proc/stat from any path: aggregate from the
            // /proc/uptime idle sum instead.
            double[] uptime = PureCalc.parseUptime(readWholeFile("/proc/uptime"));
            if (uptime != null) {
                if (prevUptime >= 0) {
                    agg = PureCalc.aggregateLoadFromUptime(
                            prevUptime, prevIdle, uptime[0], uptime[1], cores);
                }
                prevUptime = uptime[0];
                prevIdle = uptime[1];
            }
        }
        live.aggLoad = agg;

        // Per-core frequencies and the governor.
        long[] curKhz = new long[cores];
        long[] maxKhz = new long[cores];
        for (int i = 0; i < cores; i++) {
            String base = "/sys/devices/system/cpu/cpu" + i + "/cpufreq/";
            Long cur = PureCalc.parseRawLong(readFile(base + "scaling_cur_freq"));
            Long max = PureCalc.parseRawLong(readFile(base + "cpuinfo_max_freq"));
            curKhz[i] = cur != null ? cur : 0;
            maxKhz[i] = max != null ? max : -1;
        }
        live.coreCurKhz = curKhz;
        live.coreMaxKhz = maxKhz;
        String governor = null;
        for (int i = 0; i < cores && governor == null; i++) {
            governor = PureCalc.cleanNodeText(readFile(
                    "/sys/devices/system/cpu/cpu" + i + "/cpufreq/scaling_governor"));
        }
        for (int p = 0; p < cores && governor == null; p++) {
            governor = PureCalc.cleanNodeText(readFile(
                    "/sys/devices/system/cpu/cpufreq/policy" + p + "/scaling_governor"));
        }
        if (governor == null) {
            governor = PureCalc.cleanNodeText(readViaCat(
                    "/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor", 256));
        }
        if (governor == null) {
            governor = PureCalc.cleanNodeText(readViaCat(
                    "/sys/devices/system/cpu/cpufreq/policy0/scaling_governor", 256));
        }
        String rootGovernor = PureCalc.keyedValue(batch, "GOV");
        if (rootGovernor != null) {
            governor = rootGovernor;
        }
        out.put("governor", governor);
        int[][] clusters = PureCalc.groupCoresByMaxFreq(maxKhz);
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
            long max = clusters[g].length > 0 ? maxKhz[clusters[g][0]] : -1;
            clusterText.append(getString(R.string.dev_cluster_line, g + 1,
                    members.toString(), max > 0 ? (int) (max / 1000) : 0));
        }
        out.put("clusters", clusterText.toString());
        String tis = PureCalc.summarizeTimeInState(readWholeFile(
                "/sys/devices/system/cpu/cpu0/cpufreq/stats/time_in_state"), 3);
        if (tis.isEmpty()) {
            tis = PureCalc.summarizeTimeInState(readWholeFile(
                    "/sys/devices/system/cpu/cpufreq/policy0/stats/time_in_state"), 3);
        }
        out.put("tis", tis);

        // GPU: devfreq discovery non-root; the root batch's devfreq
        // rows and GED load win when they answer (SELinux hides
        // those nodes from the app process on MTK).
        long[] gpuFreqs = SystemStats.readGpuFreqs();
        live.gpuCurHz = gpuFreqs[0];
        live.gpuMaxHz = gpuFreqs[1];
        live.gpuLoad = SystemStats.readGpuLoadPercent();
        if (batch != null) {
            List<String[]> rows = PureCalc.parseDevfreqRows(batch);
            int pick = PureCalc.pickGpuDevfreqRow(rows);
            if (pick >= 0) {
                Long cur = PureCalc.parseRawLong(rows.get(pick)[2]);
                Long max = PureCalc.parseRawLong(rows.get(pick)[3]);
                if (cur != null && cur > 0) {
                    live.gpuCurHz = cur;
                }
                if (max != null && max > 0) {
                    live.gpuMaxHz = max;
                }
                Integer rowLoad = PureCalc.parseGpuLoadValue(rows.get(pick)[5]);
                if (rowLoad != null) {
                    live.gpuLoad = rowLoad;
                }
            }
            Integer ged = PureCalc.parseGpuLoadValue(PureCalc.keyedValue(batch, "GED"));
            if (ged == null) {
                ged = PureCalc.parseGpuLoadValue(PureCalc.keyedValue(batch, "GEDL"));
            }
            if (ged != null) {
                live.gpuLoad = ged;
            }
        }
        out.put("gpuFreq", live.gpuCurHz > 0
                ? (live.gpuCurHz / 1000000) + " MHz" : "—");
        out.put("gpuLoad", live.gpuLoad != null ? live.gpuLoad + "%" : "—");

        // Memory.
        Map<String, Long> mem = readMeminfo();
        Long memTotal = mem.get("MemTotal");
        Long memAvail = mem.get("MemAvailable");
        if (memTotal != null && memAvail != null && memTotal > 0) {
            out.put("ram", getString(R.string.dev_free_of,
                    formatGb(memAvail * 1024), formatGb(memTotal * 1024)));
            live.ramFrac = 1 - memAvail / (double) memTotal;
        }
        // ZRAM: /proc/swaps + disksize non-root (mm_stat when it
        // reads); the root mm_stat is the accurate one and wins.
        long[] swaps = PureCalc.parseProcSwaps(readWholeFile("/proc/swaps"));
        Long diskSize = PureCalc.parseRawLong(readFile("/sys/block/zram0/disksize"));
        if (diskSize == null) {
            diskSize = PureCalc.parseRawLong(
                    readViaCat("/sys/block/zram0/disksize", 128));
        }
        long[] mm = PureCalc.parseMmStat(readWholeFile("/sys/block/zram0/mm_stat"));
        if (mm == null) {
            mm = PureCalc.parseMmStat(readViaCat("/sys/block/zram0/mm_stat", 1024));
        }
        long zramTotal = diskSize != null && diskSize > 0 ? diskSize
                : swaps != null ? swaps[0] * 1024 : -1;
        long zramUsed = swaps != null ? swaps[1] * 1024
                : mm != null ? mm[2] : -1;
        if (batch != null) {
            long[] rootMm = PureCalc.parseMmStat(PureCalc.keyedValue(batch, "MMSTAT"));
            Long rootDisk = PureCalc.parseRawLong(PureCalc.keyedValue(batch, "ZDS"));
            if (rootMm != null && rootDisk != null && rootDisk > 0) {
                zramTotal = rootDisk;
                zramUsed = rootMm[2];
            }
        }
        if (zramTotal > 0 && zramUsed >= 0) {
            out.put("zram", formatGb(zramUsed) + " / " + formatGb(zramTotal)
                    + " (" + Math.round(zramUsed * 100.0d / zramTotal) + "%)");
            live.zramFrac = zramUsed / (double) zramTotal;
        }
        Long swapTotal = mem.get("SwapTotal");
        Long swapFree = mem.get("SwapFree");
        if (swapTotal != null && swapFree != null) {
            out.put("swap", getString(R.string.dev_free_of,
                    formatGb(swapFree * 1024), formatGb(swapTotal * 1024)));
            if (swapTotal > 0) {
                live.swapFrac = 1 - swapFree / (double) swapTotal;
            }
        }
        // Pressure: only the parts that actually read are shown.
        Double cpuPsi = PureCalc.parsePressureAvg10(readWholeFile("/proc/pressure/cpu"));
        Double memPsi = PureCalc.parsePressureAvg10(readWholeFile("/proc/pressure/memory"));
        Double ioPsi = PureCalc.parsePressureAvg10(readWholeFile("/proc/pressure/io"));
        if (batch != null) {
            Double rootPsi;
            rootPsi = PureCalc.parsePressureAvg10(PureCalc.keyedValue(batch, "PSIC"));
            if (rootPsi != null) {
                cpuPsi = rootPsi;
            }
            rootPsi = PureCalc.parsePressureAvg10(PureCalc.keyedValue(batch, "PSIM"));
            if (rootPsi != null) {
                memPsi = rootPsi;
            }
            rootPsi = PureCalc.parsePressureAvg10(PureCalc.keyedValue(batch, "PSII"));
            if (rootPsi != null) {
                ioPsi = rootPsi;
            }
        }
        if (cpuPsi != null || memPsi != null || ioPsi != null) {
            StringBuilder psi = new StringBuilder();
            if (cpuPsi != null) {
                psi.append(String.format(Locale.US, "CPU %.2f", cpuPsi));
            }
            if (memPsi != null) {
                if (psi.length() > 0) {
                    psi.append(" · ");
                }
                psi.append(String.format(Locale.US, "Mem %.2f", memPsi));
            }
            if (ioPsi != null) {
                if (psi.length() > 0) {
                    psi.append(" · ");
                }
                psi.append(String.format(Locale.US, "IO %.2f", ioPsi));
            }
            out.put("pressure", psi.toString());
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

        // Battery tile + temperatures for the hero and GPU flank.
        collectBattery(live);
        live.cpuTempC = SystemStats.thermalTempByLabel("cpu");
        live.gpuTempC = SystemStats.thermalTempByLabel("gpu");
    }

    private void collectBattery(Live live) {
        try {
            Intent intent = registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (intent == null) {
                return;
            }
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (level >= 0 && scale > 0) {
                live.battLevel = level * 100 / scale;
            }
            int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            String statusText;
            if (status == BatteryManager.BATTERY_STATUS_FULL
                    || (status == BatteryManager.BATTERY_STATUS_CHARGING
                    && live.battLevel == 100)) {
                statusText = getString(R.string.batt_full);
            } else if (status == BatteryManager.BATTERY_STATUS_CHARGING) {
                statusText = getString(R.string.batt_charging);
            } else if (status == BatteryManager.BATTERY_STATUS_DISCHARGING) {
                statusText = getString(R.string.batt_discharging);
            } else if (status == BatteryManager.BATTERY_STATUS_NOT_CHARGING) {
                statusText = getString(R.string.batt_not_charging);
            } else {
                statusText = getString(R.string.batt_status_unknown);
            }
            int temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1);
            live.battDetail = temp > 0
                    ? String.format(Locale.US, "%.1f°C", temp / 10.0d) + "\n" + statusText
                    : statusText;
        } catch (Exception ignored) {
        }
    }

    private void collectWifi(Map<String, String> out) {
        try {
            WifiManager wifi = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                WifiInfo info = wifi.getConnectionInfo();
                if (info != null) {
                    String ssid = info.getSSID();
                    // SSID needs location permission on modern
                    // Android; the system returns a placeholder
                    // without it. Show the dash instead.
                    if (ssid != null && !"<unknown ssid>".equals(ssid)) {
                        out.put("wifi", ssid.replace("\"", "")
                                + " · " + info.getRssi() + " dBm"
                                + " · " + info.getFrequency() + " MHz");
                    }
                    int linkSpeed = info.getLinkSpeed();
                    if (linkSpeed > 0) {
                        out.put("linkSpeed", linkSpeed + " Mbps");
                    }
                }
            }
        } catch (Exception ignored) {
        }
        if (!out.containsKey("linkSpeed")) {
            // WifiInfo gave nothing usable: the platform's link
            // bandwidth estimate for the active network is the
            // non-root source that remains.
            try {
                ConnectivityManager cm = (ConnectivityManager)
                        getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null && cm.getActiveNetwork() != null) {
                    NetworkCapabilities caps =
                            cm.getNetworkCapabilities(cm.getActiveNetwork());
                    if (caps != null) {
                        String bw = PureCalc.formatLinkBandwidth(
                                caps.getLinkDownstreamBandwidthKbps(),
                                caps.getLinkUpstreamBandwidthKbps());
                        if (bw != null) {
                            out.put("linkSpeed", bw);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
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

    // ----------------------------------------------------------------
    // Widget updates (UI thread).
    // ----------------------------------------------------------------

    private void applyLive(Live live) {
        // Hero gauge: CPU load, or CPU temperature as the living
        // number when load cannot be read at all.
        if (live.aggLoad >= 0) {
            heroGauge.setPercent(live.aggLoad);
            heroGauge.setAccentColor(0xFF4CAF50);
            heroGauge.setCenterText(live.aggLoad + "%",
                    getString(R.string.dev_section_cpu));
            loadHistory.add(live.aggLoad);
            while (loadHistory.size() > 48) {
                loadHistory.remove(0);
            }
            int[] history = new int[loadHistory.size()];
            for (int i = 0; i < history.length; i++) {
                history[i] = loadHistory.get(i);
            }
            sparkline.setValues(history);
        } else if (live.cpuTempC != null) {
            heroGauge.setPercent(Math.min(100, live.cpuTempC));
            heroGauge.setAccentColor(heatColor(live.cpuTempC));
            heroGauge.setCenterText(live.cpuTempC + "°C",
                    getString(R.string.dev_section_cpu));
        } else {
            heroGauge.setPercent(-1);
            heroGauge.setAccentColor(0xFF4CAF50);
            heroGauge.setCenterText("—", getString(R.string.dev_section_cpu));
        }
        // Flanks: fastest current CPU clock, GPU clock or temp.
        long maxCurKhz = 0;
        if (live.coreCurKhz != null) {
            for (long khz : live.coreCurKhz) {
                maxCurKhz = Math.max(maxCurKhz, khz);
            }
        }
        flankCpuValue.setText(maxCurKhz > 0 ? formatFreqKhz(maxCurKhz) : "—");
        if (live.gpuCurHz > 0) {
            flankGpuValue.setText(formatFreqHz(live.gpuCurHz));
        } else if (live.gpuTempC != null) {
            flankGpuValue.setText(live.gpuTempC + "°C");
        } else {
            flankGpuValue.setText("—");
        }
        // CPU core bars.
        if (live.coreCurKhz != null && live.coreMaxKhz != null) {
            if (!cpuCoresBuilt) {
                buildCoreRows(live.coreMaxKhz);
            }
            updateCoreRows(live);
        }
        // GPU + memory meters.
        gpuFreqBar.setFraction(live.gpuMaxHz > 0 && live.gpuCurHz > 0
                ? (double) live.gpuCurHz / live.gpuMaxHz : 0);
        gpuLoadBar.setFraction(live.gpuLoad != null ? live.gpuLoad / 100.0d : 0);
        ramBar.setFraction(live.ramFrac >= 0 ? live.ramFrac : 0);
        zramBar.setFraction(live.zramFrac >= 0 ? live.zramFrac : 0);
        swapBar.setFraction(live.swapFrac >= 0 ? live.swapFrac : 0);
        // Battery tile.
        if (live.battLevel >= 0) {
            battGauge.setPercent(live.battLevel);
            battGauge.setCenterText(live.battLevel + "%", "");
        }
        if (live.battDetail != null) {
            battDetailView.setText(live.battDetail);
        }
    }

    private void buildCoreRows(long[] maxKhz) {
        int cores = maxKhz.length;
        coreLabels = new TextView[cores];
        coreBars = new MeterBarView[cores];
        int[][] clusters = PureCalc.groupCoresByMaxFreq(maxKhz);
        for (int g = 0; g < clusters.length; g++) {
            StringBuilder members = new StringBuilder();
            for (int idx : clusters[g]) {
                if (members.length() > 0) {
                    members.append(",");
                }
                members.append(idx);
            }
            long max = clusters[g].length > 0 ? maxKhz[clusters[g][0]] : -1;
            TextView header = new TextView(this);
            header.setText(getString(R.string.dev_cluster_line, g + 1,
                    members.toString(), max > 0 ? (int) (max / 1000) : 0));
            header.setTextColor(0xFFFFFFFF);
            header.setTextSize(12);
            header.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            header.setPadding(0, dp(6), 0, dp(2));
            cpuCoresBox.addView(header);
            for (int idx : clusters[g]) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setPadding(0, dp(2), 0, dp(2));
                TextView label = new TextView(this);
                label.setTextColor(0xFFFFFFFF);
                label.setTextSize(13);
                label.setLayoutParams(new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1));
                MeterBarView bar = new MeterBarView(this);
                LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                        dp(96), dp(8));
                barLp.gravity = Gravity.CENTER_VERTICAL;
                bar.setLayoutParams(barLp);
                row.addView(label);
                row.addView(bar);
                cpuCoresBox.addView(row);
                coreLabels[idx] = label;
                coreBars[idx] = bar;
            }
        }
        cpuCoresBuilt = true;
    }

    private void updateCoreRows(Live live) {
        for (int i = 0; i < coreLabels.length; i++) {
            if (coreLabels[i] == null) {
                continue;
            }
            int load = live.coreLoads != null && i < live.coreLoads.length
                    ? live.coreLoads[i] : -1;
            coreLabels[i].setText(getString(R.string.dev_core_line, i,
                    live.coreCurKhz[i] > 0 ? (int) (live.coreCurKhz[i] / 1000) : 0,
                    load >= 0 ? load + "%" : "—"));
            double fraction;
            if (load >= 0) {
                fraction = load / 100.0d;
            } else if (live.coreMaxKhz[i] > 0 && live.coreCurKhz[i] > 0) {
                // Load unreadable for this core: the bar shows how
                // high it is clocking instead — never a fake load.
                fraction = (double) live.coreCurKhz[i] / live.coreMaxKhz[i];
            } else {
                fraction = 0;
            }
            coreBars[i].setFraction(fraction);
        }
    }

    private static int heatColor(double tempC) {
        switch (PureCalc.heatBand(tempC)) {
            case 1:
                return 0xFFFFC107;
            case 2:
                return 0xFFFF9800;
            case 3:
                return 0xFFF44336;
            default:
                return 0xFF4CAF50;
        }
    }

    private static String formatFreqKhz(long khz) {
        long mhz = khz / 1000;
        return mhz >= 1000
                ? String.format(Locale.US, "%.2f GHz", mhz / 1000.0d)
                : mhz + " MHz";
    }

    private static String formatFreqHz(long hz) {
        long mhz = hz / 1000000;
        return mhz >= 1000
                ? String.format(Locale.US, "%.2f GHz", mhz / 1000.0d)
                : mhz + " MHz";
    }

    // ----------------------------------------------------------------
    // File readers. Direct reads first; readViaCat is the CPU-Z
    // trick — a plain `cat` child process, no root — for nodes the
    // direct read cannot open on some ROMs.
    // ----------------------------------------------------------------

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

    private static String readViaCat(String path, int maxBytes) {
        Process process = null;
        try {
            process = new ProcessBuilder("/system/bin/cat", path).start();
            InputStream in = process.getInputStream();
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[1024];
            int read;
            while (buffer.size() < maxBytes
                    && (read = in.read(chunk)) != -1) {
                buffer.write(chunk, 0, Math.min(read, maxBytes - buffer.size()));
            }
            process.waitFor();
            String out = buffer.toString("UTF-8").trim();
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }
}
