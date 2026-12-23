package dev.karadurmus.metergrid.detect;

import java.util.Arrays;
import java.util.List;

import dev.karadurmus.metergrid.city.Anomaly;
import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.city.MeterKind;

/**
 * Streaming statistics for every meter, a few numbers each. A meter is judged against its neighbours behind the same
 * gateway: dividing by their median takes the daily curve and the weather out of the signal, so what is left is how
 * this meter differs from its own usual self.
 */
final class MeterRules {

    /** How long a spike stays reported after the last outlier, in windows. */
    private static final int SPIKE_HOLD = 16;
    private static final double LEVEL_ALPHA = 0.04;
    private static final double WINDOW_HOURS = 0.25;

    private final City city;
    private final Thresholds t;
    private final float[] level;
    private final float[] spread;
    private final int[] samples;
    private final int[] lastRate;
    private final long[] lastRegister;
    private final int[] same;
    private final int[] exporting;
    private final int[] exportingUnexplained;
    private final int[] spikeHold;
    private final double[] spikeValue;
    private final int[] candidate;
    private final int[] sinceSurge;
    private final float[] battery;
    private final float[] usualOffset;

    MeterRules(City city, Thresholds thresholds) {
        this.city = city;
        this.t = thresholds;
        int n = city.meterCount();
        level = new float[n];
        spread = new float[n];
        samples = new int[n];
        lastRate = new int[n];
        lastRegister = new long[n];
        same = new int[n];
        exporting = new int[n];
        exportingUnexplained = new int[n];
        spikeHold = new int[n];
        spikeValue = new double[n];
        candidate = new int[n];
        sinceSurge = new int[n];
        Arrays.fill(sinceSurge, SPIKE_HOLD + 1);
        battery = new float[n];
        usualOffset = new float[n];
    }

    /** Medians behind one gateway in this window. */
    private record Neighbours(double watts, double litres, double millivolts) {
    }

    private Neighbours[] neighbours(Snapshot s) {
        int gateways = city.gatewayCount();
        int[][] values = new int[gateways * 2][];
        int[] used = new int[gateways * 2];
        int[][] millivolts = new int[gateways][];
        for (int d = s.present().nextSetBit(0); d >= 0 && d < city.meterCount(); d = s.present().nextSetBit(d + 1)) {
            int key = city.gatewayOf(d) * 2 + (city.kind(d) == MeterKind.WATER ? 1 : 0);
            if (values[key] == null) {
                values[key] = new int[64];
            } else if (used[key] == values[key].length) {
                values[key] = Arrays.copyOf(values[key], used[key] * 2);
            }
            if (key % 2 == 1) {
                int g = key / 2;
                millivolts[g] = millivolts[g] == null ? new int[64] : millivolts[g].length == used[key]
                        ? Arrays.copyOf(millivolts[g], used[key] * 2) : millivolts[g];
                millivolts[g][used[key]] = s.battery()[d];
            }
            values[key][used[key]++] = Math.abs(s.rate()[d]);
        }
        Neighbours[] medians = new Neighbours[gateways];
        for (int g = 0; g < gateways; g++) {
            medians[g] = new Neighbours(median(values[g * 2], used[g * 2]), median(values[g * 2 + 1], used[g * 2 + 1]),
                    median(millivolts[g], used[g * 2 + 1]));
        }
        return medians;
    }

    private static double median(int[] values, int count) {
        if (count == 0) {
            return 0;
        }
        Arrays.sort(values, 0, count);
        return values[count / 2];
    }

    void evaluate(Snapshot s, long hour, boolean report, List<Finding> findings) {
        Neighbours[] medians = neighbours(s);
        for (int d = 0; d < city.meterCount(); d++) {
            if (s.present().get(d)) {
                boolean water = city.kind(d) == MeterKind.WATER;
                update(d, s, water, medians[city.gatewayOf(d)], hour);
            }
            if (report) {
                report(d, findings);
            }
        }
    }

    private void update(int d, Snapshot s, boolean water, Neighbours near, long hour) {
        int rate = s.rate()[d];
        long register = s.register()[d];
        boolean known = samples[d] > 0;

        boolean unchanged = known && rate == lastRate[d] && register == lastRegister[d];
        long advanced = known ? register - lastRegister[d] : 0;
        same[d] = unchanged ? same[d] + 1 : 0;
        lastRate[d] = rate;
        lastRegister[d] = register;

        double floor = water ? 8 : 150;
        double relative = Math.abs(rate) / Math.max(water ? near.litres() : near.watts(), floor);
        if (!water) {
            spike(d, rate, advanced, relative, known);
            boolean export = rate < -50;
            boolean daylight = hour >= 6 && hour < 20;
            if (export && !(daylight && city.registeredSolar(d))) {
                exporting[d]++;
                // A home battery nobody registered feeds in during the evening; wiring is wrong at any hour.
                exportingUnexplained[d] += hour >= 17 && hour < 23 ? 0 : 1;
            } else if (rate > 50) {
                exporting[d] = 0;
                exportingUnexplained[d] = 0;
            }
        } else {
            // Against the neighbours, so that a cold night, which drains every battery, cancels out, and against the
            // meter's own usual offset, so that an old battery that has always read low does not count.
            float offset = (float) (s.battery()[d] - near.millivolts());
            battery[d] = known ? battery[d] + 0.15f * (offset - battery[d]) : offset;
            if (samples[d] < t.warmupWindows()) {
                usualOffset[d] += (offset - usualOffset[d]) / (samples[d] + 1);
            }
        }

        // An outlier must not teach the baseline that outliers are normal.
        double clipped = known ? Math.min(relative, level[d] + 4 * spread[d] + 1) : relative;
        double alpha = Math.max(LEVEL_ALPHA, 1.0 / (samples[d] + 1));
        spread[d] += (float) (alpha * (Math.abs(clipped - level[d]) - spread[d]) * (known ? 1 : 0));
        level[d] += (float) (alpha * (clipped - level[d]));
        samples[d]++;
    }

    /**
     * Two kinds of evidence for a value that cannot be believed. A surge that the register does not back up is wrong
     * however rare or common such values are. One that the register does follow has to be far outside this meter's
     * habits, gone by the next window, and happen again within hours: a car charger is large too but stays, and a
     * single quick top-up does not repeat.
     */
    private void spike(int d, int rate, long advanced, double relative, boolean known) {
        boolean large = rate >= t.spikeMinWatts();
        boolean unbacked = known && large && advanced < rate * WINDOW_HOURS * 0.5;
        boolean vanished = candidate[d] > 0 && rate < candidate[d] / 2;
        boolean repeated = vanished && sinceSurge[d] <= SPIKE_HOLD;
        if (unbacked || repeated) {
            spikeValue[d] = unbacked ? rate : candidate[d];
            spikeHold[d] = SPIKE_HOLD;
        } else if (spikeHold[d] > 0) {
            spikeHold[d]--;
        }
        sinceSurge[d] = vanished ? 0 : Math.min(sinceSurge[d] + 1, SPIKE_HOLD + 1);
        boolean unusual = large && samples[d] >= t.warmupWindows()
                && (relative - level[d]) / (1.25 * spread[d] + 0.5) > t.spikeZ();
        candidate[d] = unusual && !unbacked && rate >= t.spikeAloneWatts() ? rate : 0;
    }

    private void report(int d, List<Finding> findings) {
        boolean frozenWithFlow = Math.abs(lastRate[d]) >= 20 && same[d] >= t.stuckWindows();
        // A silent water meter at night is normal, so only electricity is expected to keep moving.
        boolean frozenIdle = same[d] >= t.stuckIdleWindows() && level[d] > 0.25 && city.kind(d) != MeterKind.WATER;
        if (frozenWithFlow || frozenIdle) {
            findings.add(new Finding(Anomaly.STUCK, d, same[d], 0));
        }
        if (spikeHold[d] > 0) {
            findings.add(new Finding(Anomaly.SPIKE, d, spikeValue[d], level[d]));
        }
        if (exporting[d] >= 4 && exportingUnexplained[d] >= 2) {
            findings.add(new Finding(Anomaly.SWAPPED, d, lastRate[d], 0));
        }
        if (samples[d] >= t.warmupWindows() && usualOffset[d] - battery[d] > t.batteryDrop()) {
            findings.add(new Finding(Anomaly.BATTERY, d, usualOffset[d] - battery[d], t.batteryDrop()));
        }
    }
}
