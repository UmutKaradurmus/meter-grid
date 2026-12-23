package dev.karadurmus.metergrid.detect;

/**
 * Every number the detector decides with. They were chosen by looking at one seed of the simulated city and are
 * reported against others; see the README.
 *
 * @param warmupWindows    windows watched before anything may be reported
 * @param spikeMinWatts    a spike has to be at least this large in absolute terms
 * @param spikeAloneWatts  without the register's evidence it has to reach this, above any household's own load
 * @param spikeZ           and this many deviations above the meter's usual level relative to its neighbours
 * @param stuckWindows     identical windows with flow but a frozen register
 * @param stuckIdleWindows identical windows of a meter that shows almost no flow
 * @param batteryDrop      millivolts a water meter's battery has fallen against its neighbours'
 * @param theftExcess      feeder loss above the district's usual loss, as a share of the feeder
 * @param leakLitresPerHour water flow above what the district's meters and usual losses explain
 * @param theftWindows     consecutive windows the feeder has to be off
 * @param leakWindows      the same for the inlet; longer than the utility's own night-time flushing lasts
 */
public record Thresholds(int warmupWindows, int spikeMinWatts, int spikeAloneWatts, double spikeZ, int stuckWindows, int stuckIdleWindows,
        int batteryDrop, double theftExcess, double leakLitresPerHour, int theftWindows, int leakWindows) {

    public static final Thresholds DEFAULT = new Thresholds(16, 9_000, 14_000, 9, 6, 32, 200, 0.018, 1_200, 4, 10);
}
