package dev.karadurmus.metergrid.config;

import java.time.Duration;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Server side limits and event-time policy.
 *
 * @param consumers      MQTT clients sharing the subscription
 * @param receiveMaximum unacknowledged messages the broker may have outstanding per consumer; times consumers this is
 *                       the most the server ever holds in memory
 * @param writers        threads that write batches
 * @param watermarkDelay allowed out-of-orderness, simulated time
 * @param sourceIdle     real time after which a silent gateway no longer holds the watermark back
 * @param lateness       how far behind the closed window a reading may be and still be merged, simulated time
 * @param partition      width of one partition, simulated time
 * @param retention      raw readings older than this behind the closed window are dropped with their partition
 * @param maxClockSkew   how far a meter's clock may run ahead of its gateway's
 * @param clockMargin    how far a gateway's time may run ahead of the last simulation clock heard, simulated time
 */
@ConfigurationProperties("grid.server")
@Validated
public record ServerProperties(
        @DefaultValue("4") @Min(1) @Max(16) int consumers,
        @DefaultValue("8000") @Min(1) @Max(65535) int receiveMaximum,
        @DefaultValue("4") @Min(1) @Max(16) int writers,
        @DefaultValue("4000") @Min(1) @Max(50_000) int batchSize,
        @DefaultValue("40ms") @NotNull Duration linger,
        @DefaultValue("30m") @NotNull Duration watermarkDelay,
        @DefaultValue("20s") @NotNull Duration sourceIdle,
        @DefaultValue("6h") @NotNull Duration lateness,
        @DefaultValue("6h") @NotNull Duration partition,
        @DefaultValue("3d") @NotNull Duration retention,
        @DefaultValue("2h") @NotNull Duration maxClockSkew,
        @DefaultValue("2h") @NotNull Duration clockMargin) {
}
