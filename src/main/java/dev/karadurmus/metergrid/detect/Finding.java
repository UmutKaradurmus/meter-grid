package dev.karadurmus.metergrid.detect;

import dev.karadurmus.metergrid.city.Anomaly;

/**
 * Something that is wrong in the current window.
 *
 * @param subject  device, gateway or district id, according to {@link Anomaly#subject()}
 * @param value    what was observed, in the unit that fits the anomaly
 * @param expected what would have been normal, same unit
 */
public record Finding(Anomaly type, int subject, double value, double expected) {
}
