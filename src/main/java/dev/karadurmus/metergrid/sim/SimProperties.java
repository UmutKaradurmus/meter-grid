package dev.karadurmus.metergrid.sim;

import java.time.Duration;
import java.time.Instant;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param seed          behaviour and faults of the town; the registry has its own seed
 * @param start         event time of the first reading
 * @param speed         simulated seconds per real second
 * @param faults        whether anything goes wrong on purpose
 * @param faultsAfter   simulated time before the first fault, the detector's time to learn what is normal
 * @param connections   MQTT connections shared by all gateways
 * @param credit        unconfirmed messages each gateway may have at the server
 * @param buffer        readings a gateway can hold before it has to shed
 */
@ConfigurationProperties("grid.sim")
public record SimProperties(
        @DefaultValue("7") long seed,
        @DefaultValue("2026-03-01T18:00:00Z") Instant start,
        @DefaultValue("180") double speed,
        @DefaultValue("true") boolean faults,
        @DefaultValue("6h") Duration faultsAfter,
        @DefaultValue("8") int connections,
        @DefaultValue("1000") int credit,
        @DefaultValue("3000") int buffer) {
}
