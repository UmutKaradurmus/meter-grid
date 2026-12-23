package dev.karadurmus.metergrid.evaluation;

import dev.karadurmus.metergrid.city.Anomaly;

/** Ground truth: something that really was wrong, from {@code fromMillis} to {@code toMillis} in event time. */
public record Fault(Anomaly type, int subject, long fromMillis, long toMillis) {
}
