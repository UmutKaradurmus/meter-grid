package dev.karadurmus.metergrid.detect;

import java.util.List;

import dev.karadurmus.metergrid.city.Anomaly;
import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.city.MeterKind;

/**
 * Parent against the sum of the children. A district never balances exactly (line losses, small drips), so what is
 * reported is the departure from that district's own usual gap. Missing children are scaled up from those present,
 * and when too many are missing no verdict is given at all: silence must not look like theft.
 */
final class DistrictBalance {

    private static final double MIN_COVERAGE = 0.97;
    /** Windows over which a district's usual loss is first averaged. */
    private static final int LEARNING_WINDOWS = 8;

    private final City city;
    private final Thresholds t;
    private final int[] electricMeters;
    private final int[] waterMeters;
    private final Gap[] electric;
    private final Gap[] water;

    /** The learnt normal loss of one district and how long it has been off. */
    private static final class Gap {
        private double usual;
        private int samples;
        private double recent;
        private int off;
        private int calm;
        private boolean reported;
    }

    DistrictBalance(City city, Thresholds thresholds) {
        this.city = city;
        this.t = thresholds;
        int districts = city.districts().size();
        electricMeters = new int[districts];
        waterMeters = new int[districts];
        for (int d = 0; d < city.meterCount(); d++) {
            (city.kind(d) == MeterKind.WATER ? waterMeters : electricMeters)[city.districtOf(d)]++;
        }
        electric = new Gap[districts];
        water = new Gap[districts];
        for (int i = 0; i < districts; i++) {
            electric[i] = new Gap();
            water[i] = new Gap();
        }
    }

    void evaluate(Snapshot s, boolean report, List<Finding> findings) {
        int districts = city.districts().size();
        double[] watts = new double[districts];
        double[] litres = new double[districts];
        int[] electricSeen = new int[districts];
        int[] waterSeen = new int[districts];
        for (int d = s.present().nextSetBit(0); d >= 0 && d < city.meterCount(); d = s.present().nextSetBit(d + 1)) {
            int district = city.districtOf(d);
            if (city.kind(d) == MeterKind.WATER) {
                litres[district] += s.rate()[d];
                waterSeen[district]++;
            } else {
                watts[district] += s.rate()[d];
                electricSeen[district]++;
            }
        }
        for (int i = 0; i < districts; i++) {
            int feeder = city.feederDevice(i);
            double coverage = electricSeen[i] / (double) electricMeters[i];
            if (s.present().get(feeder) && s.rate()[feeder] > 0 && coverage >= MIN_COVERAGE && watts[i] > 0) {
                double expected = watts[i] / coverage;
                double excess = (s.rate()[feeder] - expected * (1 + electric[i].usual)) / s.rate()[feeder];
                observe(electric[i], excess, s.rate()[feeder] / expected - 1, t.theftExcess(), t.theftWindows());
            }
            int inlet = city.inletDevice(i);
            double waterCoverage = waterSeen[i] / (double) waterMeters[i];
            if (s.present().get(inlet) && waterCoverage >= MIN_COVERAGE && litres[i] > 0) {
                double expected = litres[i] / waterCoverage;
                double excess = s.rate()[inlet] - expected * (1 + water[i].usual);
                observe(water[i], excess, s.rate()[inlet] / expected - 1, t.leakLitresPerHour(), t.leakWindows());
            }
            if (report && electric[i].reported) {
                findings.add(new Finding(Anomaly.THEFT, i, electric[i].recent, 0));
            }
            if (report && water[i].reported) {
                findings.add(new Finding(Anomaly.LEAK, i, water[i].recent, 0));
            }
        }
    }

    /**
     * @param excess how much more the parent delivers than the district's children plus its usual loss explain
     * @param loss   the parent's surplus over the children as a share, from which the usual loss is learnt
     */
    private void observe(Gap gap, double excess, double loss, double threshold, int windows) {
        boolean learning = gap.samples < LEARNING_WINDOWS;
        if (learning) {
            gap.usual += (loss - gap.usual) / (gap.samples + 1);
        } else {
            gap.recent += 0.4 * (excess - gap.recent);
            // Learnt only while it looks usual, or a slow leak would become the new normal.
            if (gap.recent < threshold / 2) {
                gap.usual += 0.03 * (loss - gap.usual);
            }
        }
        boolean suspicious = !learning && gap.recent > threshold;
        gap.samples++;
        gap.off = suspicious ? gap.off + 1 : 0;
        gap.calm = suspicious ? 0 : gap.calm + 1;
        if (gap.off >= windows) {
            gap.reported = true;
        } else if (gap.calm >= 4) {
            gap.reported = false;
        }
    }
}
