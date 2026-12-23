package dev.karadurmus.metergrid.city;

/**
 * What a device measures. The two parent kinds sit upstream of a whole district: everything its meters report should
 * add up to (a little less than) what the parent reports.
 */
public enum MeterKind {
    /** A household or shop electricity meter; rate in watts, register in watt-hours. */
    ELECTRIC,
    /** A battery powered water meter; rate in litres per hour, register in litres. */
    WATER,
    /** The district's electricity feeder. */
    FEEDER,
    /** The district's water inlet. */
    INLET;

    public boolean isParent() {
        return this == FEEDER || this == INLET;
    }
}
