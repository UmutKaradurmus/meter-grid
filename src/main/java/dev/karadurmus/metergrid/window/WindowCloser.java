package dev.karadurmus.metergrid.window;

import java.sql.SQLException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import dev.karadurmus.metergrid.config.ServerProperties;
import dev.karadurmus.metergrid.detect.DetectionService;
import dev.karadurmus.metergrid.storage.Partitions;

/**
 * The single follower of the watermark: moves the barrier, rolls up, runs detection over each newly closed quarter and
 * applies retention. Every step records how far it got, so after a crash it continues rather than skips.
 */
@Component
@Profile("!sim")
public class WindowCloser {

    private static final long QUARTER = RollupStore.QUARTER_MILLIS;
    private static final Logger log = LoggerFactory.getLogger(WindowCloser.class);

    private final Watermarks watermarks;
    private final RollupStore rollups;
    private final DetectionService detection;
    private final Partitions partitions;
    private final long retentionMillis;
    private Long retained;

    public WindowCloser(Watermarks watermarks, RollupStore rollups, DetectionService detection,
            Partitions partitions, ServerProperties properties) {
        this.watermarks = watermarks;
        this.rollups = rollups;
        this.detection = detection;
        this.partitions = partitions;
        this.retentionMillis = properties.retention().toMillis();
    }

    @Scheduled(fixedDelayString = "${grid.server.close-every:250ms}")
    public synchronized void advance() {
        try {
            step();
        } catch (SQLException e) {
            log.warn("window step failed, will try again: {}", e.getMessage());
        }
    }

    private void step() throws SQLException {
        long watermark = watermarks.current();
        RollupStore.State state = rollups.state();
        if (watermark != Watermarks.NONE) {
            long until = Windows.closableUntil(watermark, QUARTER);
            if (state.closedUntil() == null || until > state.closedUntil()) {
                rollups.close(until);
            }
        }
        state = rollups.state();
        if (state.closedUntil() == null) {
            return;
        }
        // Even without a newly closed window there may be late data waiting to be merged.
        rollups.rollUp();
        long closed = state.closedUntil();
        // The first time, from the oldest quarter there is: the first close may have covered many.
        Long from = state.detectedUntil() != null ? state.detectedUntil() : rollups.firstQuarter();
        for (long next = from == null ? closed : from; next + QUARTER <= closed; next += QUARTER) {
            detection.window(next, next + QUARTER);
        }
        long cutoff = closed - retentionMillis;
        long index = partitions.index(cutoff);
        if (retained == null || index > retained) {
            partitions.dropBefore(cutoff);
            detection.forget(cutoff);
            retained = index;
        }
    }
}
