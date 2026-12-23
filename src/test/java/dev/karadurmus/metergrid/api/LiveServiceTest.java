package dev.karadurmus.metergrid.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import dev.karadurmus.metergrid.IntegrationTest;
import dev.karadurmus.metergrid.detect.AlarmStore;
import dev.karadurmus.metergrid.ingest.Delivery;
import dev.karadurmus.metergrid.ingest.IngestStats;
import dev.karadurmus.metergrid.ingest.ReadingStore;
import dev.karadurmus.metergrid.reading.Reading;
import dev.karadurmus.metergrid.window.RollupStore;

class LiveServiceTest extends IntegrationTest {

    private static final long QUARTER = 900_000;
    /** 2029-03-01T08:00Z: later than anything another test has shown the watermark. */
    private static final long START = 1_867_046_400_000L;

    @Autowired
    private ReadingStore store;
    @Autowired
    private LedgerStore ledger;
    @Autowired
    private AlarmStore alarms;
    @Autowired
    private IngestStats stats;
    @Autowired
    private SimLink sim;
    @Autowired
    private DataSource database;

    /** Its own, so that the running application's live view cannot take the revisions away from the test. */
    private RollupStore rollups;

    @BeforeEach
    void ownRollups() {
        rollups = new RollupStore(database);
    }

    /** A view of its own, brought up to date: a day of frames is caught up on a few per tick. */
    private LiveService view(FrameStore frames) {
        LiveService live = new LiveService(frames, ledger, rollups, alarms, stats, sim);
        caughtUp(live);
        return live;
    }

    private static void caughtUp(LiveService live) {
        for (int tick = 0; tick < 20; tick++) {
            live.refresh();
        }
    }

    private void reading(int device, long seq, long time, int rate) throws Exception {
        store.write(0, List.of(new Delivery(city.gatewayOf(device),
                new Delivery.Accepted(new Reading(device, seq, time, time, rate, rate, 0, 0)), 0, 0, () -> {
                })));
    }

    /** A correction whose frame could not be read is tried again, not forgotten. */
    @Test
    void aFailedRefreshKeepsTheRevisionForTheNextOne() throws Exception {
        AtomicInteger failures = new AtomicInteger();
        FrameStore flaky = new FrameStore(database, city) {
            @Override
            public Frame frame(long quarterStart) throws SQLException {
                if (failures.getAndDecrement() > 0) {
                    throw new SQLException("the database went away");
                }
                return super.frame(quarterStart);
            }
        };
        int house = city.buildings().getFirst().firstDevice();
        reading(house, 0, START, 100);
        reading(city.feederDevice(0), 0, START, 500);
        rollups.close(START + 2 * QUARTER);
        rollups.rollUp();
        LiveService live = view(flaky);
        assertThat(live.frames(START - 1)).isNotEmpty();

        reading(city.feederDevice(0), 1, START + 1_000, 9_000);
        rollups.rollUp();
        failures.set(1);
        live.refresh();
        assertThat(live.frames(START - 1).getFirst().districts()[0][0]).isEqualTo(0.5);
        live.refresh();
        assertThat(live.frames(START - 1).getFirst().districts()[0][0]).isEqualTo(9.0);
    }

    @Test
    void aLateReadingCorrectsTheFrameAlreadySent() throws Exception {
        reading(city.buildings().getFirst().firstDevice(), 0, START, 100);
        reading(city.feederDevice(0), 0, START, 500);
        rollups.close(START + 2 * QUARTER);
        rollups.rollUp();
        LiveService live = view(new FrameStore(database, city));
        double before = live.frames(START - 1).getFirst().districts()[0][1];

        reading(city.buildings().get(1).firstDevice(), 0, START + 1_000, 4_000);
        rollups.rollUp();
        live.refresh();

        assertThat(live.frames(START - 1).getFirst().districts()[0][1]).isNotEqualTo(before);
    }

    /** Feeders and inlets belong to no building, and their late readings change a frame all the same. */
    @Test
    void aLateFeederReadingCorrectsTheFrameAlreadySent() throws Exception {
        reading(city.buildings().getFirst().firstDevice(), 0, START, 100);
        reading(city.feederDevice(0), 0, START, 500);
        rollups.close(START + 2 * QUARTER);
        rollups.rollUp();
        LiveService live = view(new FrameStore(database, city));

        reading(city.feederDevice(0), 1, START + 1_000, 9_000);
        rollups.rollUp();
        live.refresh();

        assertThat(live.frames(START - 1).getFirst().districts()[0][0]).isEqualTo(9.0);
    }

    /** Closed is not rolled up: a recording made in between would miss the last quarters. */
    @Test
    void isSettledOnlyOnceTheRollupHasCaughtUp() throws Exception {
        long end = START + 200 * QUARTER;
        reading(city.buildings().getFirst().firstDevice(), 0, end - QUARTER, 100);
        try (var holding = database.getConnection(); var statement = holding.createStatement()) {
            holding.setAutoCommit(false);
            // Keeps the scheduled follower from rolling up between the two questions.
            statement.execute("LOCK TABLE usage_quarter IN EXCLUSIVE MODE");
            rollups.close(end);
            assertThat(rollups.settled(end)).isFalse();
            holding.rollback();
        }
        rollups.rollUp();
        assertThat(rollups.settled(end)).isTrue();
    }
}
