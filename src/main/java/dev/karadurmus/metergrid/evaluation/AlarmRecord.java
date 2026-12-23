package dev.karadurmus.metergrid.evaluation;

import dev.karadurmus.metergrid.city.Anomaly;

/** An alarm as raised, {@code openedMillis} being the end of the window that raised it. */
public record AlarmRecord(Anomaly type, int subject, long openedMillis) {
}
