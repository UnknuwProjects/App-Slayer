import com.appslayer.official.PureCalc;

import java.util.List;

// JVM tests for the 6.4.1 Device Info helpers: /proc/stat and
// /proc/uptime load paths, /proc/swaps zram, kernel source picking,
// GL renderer cleanup, link bandwidth formatting, gauge math and
// the root devfreq batch parsing. Realistic MTK-flavoured samples.
public class DeviceInfoCalcTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean ok) {
        if (ok) { passed++; } else { failed++; System.out.println("FAIL " + name); }
    }
    static void eq(String name, Object want, Object got) {
        check(name + " want=" + want + " got=" + got, want == null ? got == null : want.equals(got));
    }
    public static void main(String[] args) {
        // /proc/stat: aggregate + 8 cores, then non-cpu lines stop it.
        String stat = "cpu  1000 10 500 8000 100 0 50 0 0 0\n"
                + "cpu0 500 5 250 4000 50 0 25 0 0 0\n"
                + "cpu1 500 5 250 4000 50 0 25 0 0 0\n"
                + "intr 12345 0 0\n"
                + "ctxt 999\n";
        List<long[]> lines = PureCalc.parseProcStat(stat);
        check("stat lines", lines != null && lines.size() == 3);
        check("stat aggregate first", lines != null && lines.get(0)[3] == 8000);
        eq("stat garbage", null, PureCalc.parseProcStat("hello\nworld\n"));
        eq("stat null", null, PureCalc.parseProcStat(null));
        // Embedded in a larger dump: collection starts mid-text.
        String dump = "DF|/sys/class/devfreq/x|gpu|1|2|3|\n" + stat + "GED|42";
        List<long[]> embedded = PureCalc.parseProcStat(dump);
        check("stat embedded", embedded != null && embedded.size() == 3);

        // /proc/uptime + aggregate fallback.
        double[] up = PureCalc.parseUptime("12345.67 89012.34\n");
        check("uptime parse", up != null && up[0] == 12345.67 && up[1] == 89012.34);
        eq("uptime garbage", null, PureCalc.parseUptime("soon"));
        // 8 cores, 10 s wall: 80 core-seconds, idle grew 60 -> 25% busy.
        eq("uptime load 25", 25, PureCalc.aggregateLoadFromUptime(100, 700, 110, 760, 8));
        // Fully idle.
        eq("uptime load 0", 0, PureCalc.aggregateLoadFromUptime(100, 700, 110, 780, 8));
        // Fully busy.
        eq("uptime load 100", 100, PureCalc.aggregateLoadFromUptime(100, 700, 110, 700, 8));
        eq("uptime load same", -1, PureCalc.aggregateLoadFromUptime(100, 700, 100, 700, 8));
        eq("uptime load no cores", -1, PureCalc.aggregateLoadFromUptime(100, 700, 110, 760, 0));

        // /proc/swaps: zram0 picked, a swapfile ignored.
        String swaps = "Filename\t\t\t\tType\t\tSize\t\tUsed\t\tPriority\n"
                + "/dev/block/zram0\t\t\t\tpartition\t6291452\t\t1048576\t\t-2\n"
                + "/data/swapfile\t\t\t\tfile\t\t1048576\t\t0\t\t-3\n";
        long[] zram = PureCalc.parseProcSwaps(swaps);
        check("swaps zram", zram != null && zram[0] == 6291452 && zram[1] == 1048576);
        eq("swaps no zram", null, PureCalc.parseProcSwaps(
                "Filename Type Size Used Priority\n/data/swapfile file 100 0 -3\n"));
        eq("swaps null", null, PureCalc.parseProcSwaps(null));

        // Kernel picking: /proc/version wins and truncates at 90.
        String longProc = "Linux version 6.1.57-android14-11-g1234567890ab (build@host) "
                + "(Android clang version 17.0.2) #1 SMP PREEMPT Mon Jan 1 00:00:00 UTC 2024";
        String picked = PureCalc.pickKernelVersion(longProc, "6.1.57", "6.1.57");
        check("kernel proc truncated", picked != null && picked.length() == 91
                && picked.endsWith("…"));
        eq("kernel os.version", "5.15.123-android14", PureCalc.pickKernelVersion(
                null, "5.15.123-android14", "5.15.123"));
        eq("kernel empty proc falls through", "5.15.123", PureCalc.pickKernelVersion(
                "  ", null, "5.15.123"));
        eq("kernel none", null, PureCalc.pickKernelVersion(null, "", null));

        // Node text + renderer cleanup.
        eq("node trim", "schedutil", PureCalc.cleanNodeText("  schedutil\n"));
        eq("node empty", null, PureCalc.cleanNodeText(" \n"));
        eq("node null", null, PureCalc.cleanNodeText(null));
        eq("renderer trim", "Mali-G68 MC4", PureCalc.cleanGpuRenderer("  Mali-G68  MC4 "));
        eq("renderer empty", null, PureCalc.cleanGpuRenderer(""));
        eq("renderer null", null, PureCalc.cleanGpuRenderer(null));

        // Link bandwidth.
        eq("link both", "↓ 866 Mbps · ↑ 866 Mbps", PureCalc.formatLinkBandwidth(866000, 866000));
        eq("link decimal", "↓ 433.5 Mbps · ↑ 72.2 Mbps", PureCalc.formatLinkBandwidth(433500, 72200));
        eq("link kbps", "↓ 512 Kbps · ↑ —", PureCalc.formatLinkBandwidth(512, 0));
        eq("link none", null, PureCalc.formatLinkBandwidth(0, -1));

        // Gauge math.
        eq("gauge 0", 0, PureCalc.gaugeLitSegments(0, 48));
        eq("gauge 50", 24, PureCalc.gaugeLitSegments(50, 48));
        eq("gauge 100", 48, PureCalc.gaugeLitSegments(100, 48));
        eq("gauge clamp high", 48, PureCalc.gaugeLitSegments(140, 48));
        eq("gauge clamp low", 0, PureCalc.gaugeLitSegments(-5, 48));
        eq("heat cool", 0, PureCalc.heatBand(30));
        eq("heat warm", 1, PureCalc.heatBand(45));
        eq("heat hot", 2, PureCalc.heatBand(60));
        eq("heat very hot", 3, PureCalc.heatBand(80));

        // Root devfreq batch.
        String batch = "DF|/sys/class/devfreq/13000000.mali|mali_13000000|650000000|950000000|270000000|\n"
                + "DF|/sys/class/devfreq/soc:dvfs|dvfs||0|0|\n"
                + "GED|37\n"
                + "GOV|schedutil\n";
        List<String[]> rows = PureCalc.parseDevfreqRows(batch);
        check("df rows", rows.size() == 2);
        eq("df pick mali", 0, PureCalc.pickGpuDevfreqRow(rows));
        List<String[]> unnamed = PureCalc.parseDevfreqRows(
                "DF|/sys/class/devfreq/a|dvfs|0|0|0|\nDF|/sys/class/devfreq/b|x|500000000|800000000|200000000|\n");
        eq("df pick first with freq", 1, PureCalc.pickGpuDevfreqRow(unnamed));
        eq("df pick none", -1, PureCalc.pickGpuDevfreqRow(PureCalc.parseDevfreqRows("GED|1")));
        eq("keyed gov", "schedutil", PureCalc.keyedValue(batch, "GOV"));
        eq("keyed missing", null, PureCalc.keyedValue(batch, "MMSTAT"));
        eq("keyed empty is missing", null, PureCalc.keyedValue("GOV|\n", "GOV"));

        // GPU load value units.
        eq("gpu load plain", 42, PureCalc.parseGpuLoadValue("42"));
        eq("gpu load per-mille", 45, PureCalc.parseGpuLoadValue("450"));
        eq("gpu load zero", 0, PureCalc.parseGpuLoadValue("0"));
        eq("gpu load too big", null, PureCalc.parseGpuLoadValue("1001"));
        eq("gpu load garbage", null, PureCalc.parseGpuLoadValue("busy"));

        System.out.println("DeviceInfoCalcTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }
}
