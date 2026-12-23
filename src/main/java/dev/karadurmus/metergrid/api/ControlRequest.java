package dev.karadurmus.metergrid.api;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;

/**
 * Experiment settings; absent fields stay as they are. {@code writeOff} declares that outstanding messages are lost,
 * for an operator who knows that the broker lost them.
 */
public record ControlRequest(@DecimalMin("1") @DecimalMax("2000") Double speed, Boolean credit, Boolean running,
        Boolean writeOff) {
}
