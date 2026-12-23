package dev.karadurmus.metergrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import dev.karadurmus.metergrid.detect.AlarmStore;
import dev.karadurmus.metergrid.detect.DetectionService;
import dev.karadurmus.metergrid.ingest.Delivery;
import dev.karadurmus.metergrid.ingest.ReadingStore;
import dev.karadurmus.metergrid.reading.Reading;
import dev.karadurmus.metergrid.window.RollupStore;
import dev.karadurmus.metergrid.window.WindowCloser;

/** What the followers of the watermark make of windows: the first close, and a restart; and what the alarm list shows. */
class WindowTest extends IntegrationTest {

    private static final long QUARTER = 900_000;
    /** 2027-03-01T08:00Z: later than anything another test has shown the watermark. */
    private static final long DETECTING = 1_803_888_000_000L;

    @Autowired
    private ReadingStore store;
    @Autowired
    private RollupStore rollups;
    @Autowired
    private WindowCloser closer;
    @Autowired
    private DetectionService detection;
    @Autowired
    private AlarmStore alarms;
    @Autowired
    private DataSource database;

    private Delivery delivery(int device, long seq, long time, int rate) {
        return new Delivery(city.gatewayOf(device), new Delivery.Accepted(
                new Reading(device, seq, time, time, seq * 100 + rate, rate, 0, 0)), 0, 0, () -> {
                });
    }

    /** Every device once per quarter; the meters of {@code silent} stop after quarter {@code from}. */
    private void town(int quarters, int silent, int from) throws Exception {
        for (int q = 0; q < quarters; q++) {
            List<Delivery> batch = new ArrayList<>();
            for (int device = 0; device < city.deviceCount(); device++) {
                if (q < from || device >= city.meterCount() || city.gatewayOf(device) != silent) {
                    batch.add(delivery(device, q, DETECTING + q * QUARTER + device, 100 + (device + q) % 7));
                }
            }
            store.write(0, batch);
        }
    }

    private List<AlarmStore.Alarm> gatewayAlarms() throws Exception {
        return alarms.current(0).stream().filter(a -> a.type().name().equals("GATEWAY")).toList();
    }

    /** The first pass covers everything that has been closed, and a restart forgets no alarm. */
    @Test
    void detectsFromTheFirstQuarterAndKeepsAlarmsOpenAcrossARestart() throws Exception {
        town(30, 0, 20);
        rollups.close(DETECTING + 30 * QUARTER);
        closer.advance();

        assertThat(gatewayAlarms()).singleElement()
                .satisfies(a -> assertThat(a.closedMillis()).isNull());

        town(31, 0, 20);
        DetectionService restarted = new DetectionService(database, alarms, city);
        restarted.window(DETECTING + 30 * QUARTER, DETECTING + 31 * QUARTER);

        assertThat(gatewayAlarms()).singleElement()
                .satisfies(a -> assertThat(a.closedMillis()).isNull());
    }

    /** Open alarms are the state of the town and come complete; history comes in pages from the oldest on. */
    @Test
    void showsEveryOpenAlarmHoweverManyCameAfterIt() throws Exception {
        execute("INSERT INTO alarm (type, subject_kind, subject, opened_at, last_seen_at, value, expected) "
                + "VALUES ('STUCK', 'METER', 1, now(), now(), 0, 0)");
        execute("INSERT INTO alarm (type, subject_kind, subject, opened_at, last_seen_at, closed_at, value, expected) "
                + "SELECT 'SPIKE', 'METER', i, now(), now(), now(), 0, 0 FROM generate_series(1, 2100) i");

        var current = alarms.current(0);
        assertThat(current).filteredOn(a -> a.closedMillis() == null).hasSize(1);
        var first = alarms.page(0);
        assertThat(first.getFirst().type().name()).isEqualTo("STUCK");
        assertThat(alarms.page(first.getLast().id())).hasSize(2101 - first.size());
    }
}
