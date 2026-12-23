package dev.karadurmus.metergrid.detect;

import java.util.List;

import dev.karadurmus.metergrid.city.Anomaly;
import dev.karadurmus.metergrid.city.City;

/** One silent gateway is one finding, not one per meter behind it. */
final class GatewayWatch {

    private static final double SILENT = 0.2;
    private static final double BACK = 0.8;

    private final City city;
    private final int[] meters;
    private final int[] quiet;
    private final boolean[] down;

    GatewayWatch(City city) {
        this.city = city;
        meters = new int[city.gatewayCount()];
        quiet = new int[city.gatewayCount()];
        down = new boolean[city.gatewayCount()];
        for (int d = 0; d < city.meterCount(); d++) {
            meters[city.gatewayOf(d)]++;
        }
    }

    void evaluate(Snapshot s, boolean report, List<Finding> findings) {
        int[] heard = new int[meters.length];
        for (int d = s.present().nextSetBit(0); d >= 0 && d < city.meterCount(); d = s.present().nextSetBit(d + 1)) {
            heard[city.gatewayOf(d)]++;
        }
        for (int g = 0; g < meters.length; g++) {
            if (meters[g] == 0) {
                continue;
            }
            double share = heard[g] / (double) meters[g];
            quiet[g] = share < SILENT ? quiet[g] + 1 : 0;
            if (quiet[g] >= 2) {
                down[g] = true;
            } else if (share >= BACK) {
                down[g] = false;
            }
            if (report && down[g]) {
                findings.add(new Finding(Anomaly.GATEWAY, g, heard[g], meters[g]));
            }
        }
    }
}
