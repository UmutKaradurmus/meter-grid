package dev.karadurmus.metergrid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import dev.karadurmus.metergrid.evaluation.Audit;
import dev.karadurmus.metergrid.ingest.BatchResult;
import dev.karadurmus.metergrid.ingest.Delivery;
import dev.karadurmus.metergrid.ingest.ReadingStore;
import dev.karadurmus.metergrid.reading.Reading;
import dev.karadurmus.metergrid.storage.Partitions;
import dev.karadurmus.metergrid.window.RollupStore;

/** Idempotency, late data, the barrier between writers and the window closer, and partitions. */
class StorageTest extends IntegrationTest {

    /** 2026-05-01T00:00Z. */
    private static final long DAY = 1_777_593_600_000L;
    private static final long MINUTE = 60_000;
    private static final long HOUR = 60 * MINUTE;

    @Autowired
    private ReadingStore store;
    @Autowired
    private RollupStore rollups;
    @Autowired
    private Partitions partitions;

    private static Delivery delivery(int device, long seq, long time, int rate) {
        Reading reading = new Reading(device, seq, time, time, seq * 10, rate, 0, 0);
        return new Delivery(0, new Delivery.Accepted(reading), 0, 0, () -> {
        });
    }

    private static List<Delivery> batch(int readings, long time) {
        List<Delivery> batch = new ArrayList<>();
        for (int i = 0; i < readings; i++) {
            batch.add(delivery(i % 500, i / 500, time + i % MINUTE, 100));
        }
        return batch;
    }

    private long rolledUp() {
        return number("SELECT coalesce(sum(readings), 0) FROM usage_minute");
    }

    @Test
    void storesEachReadingOnceHoweverOftenItArrives() throws Exception {
        List<Delivery> batch = batch(1_000, DAY);
        List<Delivery> withRepeats = new ArrayList<>(batch);
        withRepeats.addAll(batch.subList(0, 50));

        BatchResult first = store.write(0, withRepeats);
        BatchResult again = store.write(0, batch);

        assertThat(first.stored()).isEqualTo(1_000);
        assertThat(first.duplicate()).isEqualTo(50);
        assertThat(again.stored()).isZero();
        assertThat(again.duplicate()).isEqualTo(1_000);
        assertThat(number("SELECT count(*) FROM reading")).isEqualTo(1_000);
        assertThat(number("SELECT deliveries - stored - duplicate - too_late - rejected FROM ingest_ledger"))
                .isZero();
    }

    @Test
    void writersRacingOnTheSameReadingsNeitherDeadlockNorDoubleStore() throws Exception {
        List<Delivery> batch = batch(3_000, DAY);
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Future<BatchResult>> results = new ArrayList<>();
            for (int writer = 0; writer < 4; writer++) {
                int id = writer;
                List<Delivery> shuffled = new ArrayList<>(batch);
                Collections.shuffle(shuffled, new Random(writer));
                results.add(pool.submit(() -> store.write(id, shuffled)));
            }
            int stored = 0;
            for (Future<BatchResult> result : results) {
                stored += result.get().stored();
            }
            assertThat(stored).isEqualTo(3_000);
        }
        assertThat(number("SELECT count(*) FROM reading")).isEqualTo(3_000);
        assertThat(number("SELECT sum(duplicate) FROM ingest_ledger")).isEqualTo(9_000);
    }

    @Test
    void aLateReadingWithinTheAllowedLatenessCorrectsTheRollups() throws Exception {
        store.write(0, List.of(delivery(1, 0, DAY, 100)));
        rollups.close(DAY + HOUR);
        rollups.rollUp();
        assertThat(number("SELECT sum(rate_sum) FROM usage_quarter")).isEqualTo(100);

        BatchResult late = store.write(0, List.of(delivery(2, 0, DAY + 1_000, 40)));
        assertThat(late.lateMerged()).isEqualTo(1);
        rollups.rollUp();

        for (String table : List.of("usage_minute", "usage_quarter", "usage_day")) {
            assertThat(number("SELECT sum(rate_sum) FROM " + table)).as(table).isEqualTo(140);
        }
        assertThat(number("SELECT count(*) FROM dirty_minute")).isZero();
        // Recomputed, not added to: running again changes nothing.
        rollups.rollUp();
        assertThat(number("SELECT sum(rate_sum) FROM usage_day")).isEqualTo(140);
    }

    @Test
    void aReadingOlderThanTheLatenessIsKeptAsideAndCountedOnce() throws Exception {
        store.write(0, List.of(delivery(1, 0, DAY, 100)));
        rollups.close(DAY + 10 * HOUR);
        rollups.rollUp();

        BatchResult first = store.write(0, List.of(delivery(2, 0, DAY + HOUR, 70)));
        BatchResult again = store.write(0, List.of(delivery(2, 0, DAY + HOUR, 70)));
        // And a very late repeat of a reading that did arrive in time is a repeat, not a late reading.
        BatchResult repeat = store.write(0, List.of(delivery(1, 0, DAY, 100)));
        rollups.rollUp();

        assertThat(first.tooLate()).isEqualTo(1);
        assertThat(again.duplicate()).isEqualTo(1);
        assertThat(repeat.duplicate()).isEqualTo(1);
        assertThat(repeat.tooLate()).isZero();
        assertThat(number("SELECT count(*) FROM late_reading")).isEqualTo(1);
        assertThat(number("SELECT sum(rate_sum) FROM usage_day")).isEqualTo(100);
    }

    /** The race the advisory lock exists for: writing into a minute while it is being closed. */
    @Test
    void noReadingSlipsBetweenTheBarrierAndTheRollup() throws Exception {
        AtomicBoolean writing = new AtomicBoolean(true);
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Future<?>> writers = new ArrayList<>();
            for (int w = 0; w < 3; w++) {
                int writer = w;
                writers.add(pool.submit(() -> {
                    Random random = new Random(writer);
                    for (int i = 0; i < 150; i++) {
                        List<Delivery> batch = new ArrayList<>();
                        for (int j = 0; j < 20; j++) {
                            int device = random.nextInt(city.meterCount());
                            // Times around the moving barrier.
                            batch.add(delivery(device, writer * 100_000L + i * 100 + j,
                                    DAY + i * MINUTE + random.nextInt((int) (3 * MINUTE)), 5));
                        }
                        store.write(writer, batch);
                    }
                    return null;
                }));
            }
            Future<?> closer = pool.submit(() -> {
                for (long until = DAY + MINUTE; writing.get(); until += MINUTE) {
                    rollups.close(until);
                    rollups.rollUp();
                }
                return null;
            });
            for (Future<?> writer : writers) {
                writer.get();
            }
            writing.set(false);
            closer.get();
        }
        rollups.close(DAY + 4 * HOUR);
        rollups.rollUp();

        assertThat(number("SELECT count(*) FROM reading")).isEqualTo(9_000);
        assertThat(rolledUp()).isEqualTo(9_000);
        assertThat(number("SELECT sum(readings) FROM usage_day")).isEqualTo(9_000);
    }

    @Test
    void aBatchThatFailsLeavesNothingBehind() throws Exception {
        execute("ALTER TABLE ingest_ledger ADD CONSTRAINT boom CHECK (deliveries < 0) NOT VALID");
        try {
            assertThatThrownBy(() -> store.write(0, batch(100, DAY))).isInstanceOf(SQLException.class);
            assertThat(number("SELECT count(*) FROM reading")).isZero();
        } finally {
            execute("ALTER TABLE ingest_ledger DROP CONSTRAINT boom");
        }
        assertThat(store.write(0, batch(100, DAY)).stored()).isEqualTo(100);
    }

    @Test
    void refusedMessagesAreCountedAndSampledWithABound() throws Exception {
        List<Delivery> refused = Collections.nCopies(300,
                new Delivery(0, new Delivery.Refused("malformed", "'; DROP TABLE reading; --"), 0, 0, () -> {
                }));
        for (int i = 0; i < 20; i++) {
            store.write(0, refused);
        }
        assertThat(number("SELECT sum(rejected) FROM ingest_ledger")).isEqualTo(6_000);
        assertThat(number("SELECT count(*) FROM rejected")).isBetween(1L, 200L);
    }

    @Test
    void retentionDropsWholePartitions() throws Exception {
        long old = DAY - 200 * 24 * HOUR;
        store.write(0, List.of(delivery(1, 0, old, 1), delivery(1, 500, DAY, 2)));
        long before = number("SELECT count(*) FROM pg_inherits WHERE inhparent = 'reading'::regclass");

        int dropped = partitions.dropBefore(old + 12 * HOUR);

        assertThat(dropped).isEqualTo(Partitions.TABLES.size());
        assertThat(number("SELECT count(*) FROM reading_identity")).as("identities go with their readings").isEqualTo(1);
        assertThat(number("SELECT count(*) FROM pg_inherits WHERE inhparent = 'reading'::regclass"))
                .isEqualTo(before - 1);
        assertThat(number("SELECT count(*) FROM reading")).isEqualTo(1);
        // The partition can come back, for example for a reading in the same period from a rewound clock.
        assertThat(store.write(0, List.of(delivery(1, 0, old, 3))).stored()).isEqualTo(1);
    }

    /** A rollup or a report may read for seconds; new partitions must not make writers wait for it. */
    @Test
    void aNewPartitionDoesNotWaitForARunningReaderNorBlockWriters() throws Exception {
        store.write(0, List.of(delivery(1, 0, DAY, 1)));
        try (var reader = dataSource.getConnection(); var statement = reader.createStatement()) {
            reader.setAutoCommit(false);
            statement.executeQuery("SELECT count(*) FROM reading");

            long future = DAY + 300 * 24 * HOUR;
            try (var pool = Executors.newSingleThreadExecutor()) {
                BatchResult written = pool.submit(() -> store.write(0, List.of(delivery(1, 1, future, 1))))
                        .get(10, TimeUnit.SECONDS);
                assertThat(written.stored()).isEqualTo(1);
            }
            reader.rollback();
            reader.setAutoCommit(true);
        }
        partitions.dropBefore(DAY - 24 * HOUR);
    }

    /** (device, seq) is the reading. A second time stamp does not make a second one, in either table. */
    @Test
    void theSameSequenceUnderAnotherTimestampIsARepeat() throws Exception {
        BatchResult first = store.write(0, List.of(delivery(1, 7, DAY, 100), delivery(1, 7, DAY + 5 * HOUR, 100)));
        BatchResult later = store.write(0, List.of(delivery(1, 7, DAY + 40 * 24 * HOUR, 100)));
        rollups.close(DAY + 20 * HOUR);
        BatchResult asLate = store.write(0, List.of(delivery(1, 7, DAY + HOUR, 100)));

        assertThat(first.stored()).isEqualTo(1);
        assertThat(first.duplicate()).isEqualTo(1);
        assertThat(later.duplicate()).isEqualTo(1);
        assertThat(asLate.duplicate()).isEqualTo(1);
        assertThat(number("SELECT count(*) FROM reading")).isEqualTo(1);
        assertThat(number("SELECT count(*) FROM late_reading")).isZero();
    }

    /** The books are checked reading by reading: skip one, repeat one, remove one, and exactly that shows. */
    @Test
    void theLedgerBalancesReadingByReading() throws Exception {
        List<Delivery> batch = new ArrayList<>(batch(1_000, DAY));
        batch.remove(400);
        batch.add(batch.get(10));
        store.write(0, batch);

        assertThat(number("SELECT stored FROM ingest_ledger")).isEqualTo(999);
        assertThat(number("SELECT duplicate FROM ingest_ledger")).isEqualTo(1);
        assertThat(audit(1_000).missing()).isEqualTo(1);
        assertThat(audit(1_000).duplicated()).isZero();

        execute("DELETE FROM reading WHERE device = 3 AND seq = 0");
        assertThat(audit(1_000).missing()).isEqualTo(2);
        execute("INSERT INTO late_reading SELECT device, seq, ts, register, rate FROM reading WHERE device = 5 LIMIT 1");
        assertThat(audit(1_000).duplicated()).isEqualTo(1);
        assertThat(number("SELECT deliveries - stored - duplicate - too_late - rejected FROM ingest_ledger")).isZero();
    }

    private Audit.Result audit(int sent) throws SQLException {
        Audit audit = new Audit(city.deviceCount());
        for (int i = 0; i < sent; i++) {
            audit.expect(i % 500, i / 500);
        }
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement();
                var rows = statement.executeQuery(
                        "SELECT device, seq FROM reading UNION ALL SELECT device, seq FROM late_reading")) {
            while (rows.next()) {
                audit.stored(rows.getInt(1), rows.getLong(2));
            }
        }
        return audit.result();
    }

    /** Once a reading has aged out, a repeat of it must be refused, not stored as if it were new. */
    @Test
    void aRepeatOlderThanTheRetentionPeriodIsRefused() throws Exception {
        long old = DAY - 500 * 24 * HOUR;
        store.write(0, List.of(delivery(1, 0, old, 1), delivery(1, 500, DAY, 2)));
        rollups.close(DAY);
        partitions.dropBefore(DAY - 400 * 24 * HOUR);

        BatchResult again = store.write(0, List.of(delivery(1, 0, old, 1)));

        assertThat(again.stored()).isZero();
        assertThat(number("SELECT sum(rejected) FROM ingest_ledger")).isOne();
        assertThat(number("SELECT count(*) FROM reading WHERE device = 1")).isOne();
        assertThat(number("SELECT count(*) FROM late_reading")).isZero();
    }
}
