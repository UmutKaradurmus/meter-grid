package dev.karadurmus.metergrid.api;

/**
 * One closed quarter of an hour.
 *
 * @param time      start of the quarter, epoch millis of event time
 * @param buildings base64, one byte per building: mean electric load per reporting meter on a square root scale,
 *                  0 meaning nothing was heard
 * @param districts per district {@code [feeder kW, meters kW, inlet m3/h, meters m3/h]}
 */
public record Frame(long time, String buildings, double[][] districts) {

    /** Watts that map to the top of the byte scale. */
    public static final double FULL_SCALE_WATTS = 4_000;

    static int level(double watts) {
        return 1 + (int) Math.round(254 * Math.sqrt(Math.clamp(watts / FULL_SCALE_WATTS, 0, 1)));
    }
}
