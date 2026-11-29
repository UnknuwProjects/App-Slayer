import com.appslayer.official.PureCalc;

// JVM tests for the 6.4.0 PureCalc helpers: capacity estimate,
// per-core load, thermal picking, current units, FPS outlier
// filtering, and the Device Info parsers. Realistic sample data.
public class NewCalcTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean ok) {
        if (ok) { passed++; } else { failed++; System.out.println("FAIL " + name); }
    }
    static void eq(String name, Object want, Object got) {
        check(name + " want=" + want + " got=" + got, want == null ? got == null : want.equals(got));
    }
    public static void main(String[] args) {
        // Capacity: 2000 mAh over 50% -> 4000 mAh full estimate.
        eq("cap 2000/50%", 4000, PureCalc.estimateCapacityMah(2000, 50, 4200));
        eq("cap too short", null, PureCalc.estimateCapacityMah(100, 3, 4200));
        eq("cap above design+20%", null, PureCalc.estimateCapacityMah(3000, 50, 4200));
        eq("cap no design", 5000, PureCalc.estimateCapacityMah(2500, 50, 0));
        eq("cap zero delta", null, PureCalc.estimateCapacityMah(0, 50, 4200));

        // Current units: BatteryManager microamps keep sign.
        eq("bm -850mA", -850, PureCalc.currentMaFromRaw(-850000, true));
        eq("bm +2000mA", 2000, PureCalc.currentMaFromRaw(2000000, true));
        // sysfs microamps magnitude.
        eq("sysfs ua", -450, PureCalc.currentMaFromRaw(-450000, false));
        // sysfs milliamps driver.
        eq("sysfs ma", 1200, PureCalc.currentMaFromRaw(1200, false));
        eq("sysfs ma neg", -300, PureCalc.currentMaFromRaw(-300, false));

        // CPU load: prev idle-heavy, cur busy.
        long[] prev = PureCalc.parseCpuStatLine("cpu  100 0 100 800 0 0 0 0 0 0");
        long[] cur  = PureCalc.parseCpuStatLine("cpu  300 0 200 900 0 0 0 0 0 0");
        eq("cpu load 75", 75, PureCalc.cpuLoadPercent(prev, cur));
        eq("cpu load same", -1, PureCalc.cpuLoadPercent(prev, prev));
        eq("cpu parse garbage", null, PureCalc.parseCpuStatLine("hello"));
        long[] core = PureCalc.parseCpuStatLine("cpu3 10 0 5 85 0 0 0 0");
        check("core parse", core != null && core.length >= 5 && core[3] == 85);

        // FPS outliers: 60fps deltas (16.6ms) + one 2s idle gap + one stale 300ms.
        long[] deltas = new long[22];
        for (int i = 0; i < 20; i++) deltas[i] = 16_666_667L;
        deltas[20] = 2_000_000_000L; deltas[21] = 300_000_000L;
        long[] kept = PureCalc.filterFrameDeltasNs(deltas);
        eq("fps kept count", 20, kept.length);
        double fps = PureCalc.fpsFromFrameDeltasNs(deltas);
        check("fps ~60 got=" + fps, fps > 59 && fps < 61);
        check("fps empty NaN", Double.isNaN(PureCalc.fpsFromFrameDeltasNs(new long[0])));

        // Thermal pick: deterministic preference, lowest index on tie.
        java.util.List<PureCalc.ThermalReading> zones = PureCalc.parseThermalDump(
                "5|cpuss-0|45000\n2|cpu-0|44000\n9|gpu-0|40000\n1|battery|33000\n");
        eq("thermal cpu pick", 1, PureCalc.pickThermalIndex(zones, "cpu"));
        eq("thermal gpu pick", 3, PureCalc.pickThermalIndex(zones, "gpu"));
        eq("thermal empty", -1, PureCalc.pickThermalIndex(new java.util.ArrayList<>(), "cpu"));

        // Thermal scaling rule: >=1000 is millidegrees.
        eq("thermal 42500", 42, PureCalc.thermalToCelsius(42500));
        eq("thermal 1000", 1, PureCalc.thermalToCelsius(1000));
        eq("thermal 42", 42, PureCalc.thermalToCelsius(42));
        check("thermal decimal", Math.abs(PureCalc.thermalToCelsiusDecimal(33500) - 33.5) < 0.001);

        // mm_stat: orig 100MB, compressed 40MB, used 45MB.
        long[] mm = PureCalc.parseMmStat("104857600 41943040 47185920 0 50000000 10 0 0");
        check("mmstat", mm != null && mm[0] == 104857600L && mm[1] == 41943040L);
        eq("mmstat garbage", null, PureCalc.parseMmStat("x"));

        // Pressure.
        eq("psi", 0.12, PureCalc.parsePressureAvg10("some avg10=0.12 avg60=0.05 avg300=0.01 total=123\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=10"));
        eq("psi none", null, PureCalc.parsePressureAvg10("nothing"));

        // time_in_state summary: 1.8GHz dominates.
        String tis = "300000 100\n1800000 800\n1400000 100\n";
        eq("tis", "1800 MHz 80% · 300 MHz 10%", PureCalc.summarizeTimeInState(tis, 2));

        // Throughput formatting.
        eq("tp bytes", "512 B/s", PureCalc.formatBytesPerSec(512));
        eq("tp kb", "1.5 KB/s", PureCalc.formatBytesPerSec(1536));
        eq("tp mb", "2.0 MB/s", PureCalc.formatBytesPerSec(2097152));

        // Clusters: 4 little (1.8) + 4 big (2.4) -> 2 groups.
        int[][] groups = PureCalc.groupCoresByMaxFreq(new long[]{1800000,1800000,1800000,1800000,2400000,2400000,2400000,2400000});
        eq("clusters", 2, groups.length);
        eq("cluster big size", 4, groups[1].length);

        // Signal level.
        eq("sig lvl 4", 100, PureCalc.signalLevelPercent(4));
        eq("sig lvl 2", 50, PureCalc.signalLevelPercent(2));
        eq("sig lvl -1", -1, PureCalc.signalLevelPercent(-1));

        System.out.println("NewCalcTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
