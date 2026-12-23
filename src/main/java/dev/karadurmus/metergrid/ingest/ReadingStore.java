package dev.karadurmus.metergrid.ingest;

import java.io.IOException;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.postgresql.PGConnection;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.config.ServerProperties;
import dev.karadurmus.metergrid.reading.Reading;
import dev.karadurmus.metergrid.storage.Partitions;
import dev.karadurmus.metergrid.window.WindowLock;

/**
 * Writes a batch in one transaction: COPY into a temporary staging table, then an insert that ignores what is already
 * there. Writing a batch again, or the same reading in two batches, changes nothing.
 */
@Component
@Profile("!sim")
public class ReadingStore {

    /** Rows of the rejected sample table kept at most. */
    private static final int REJECTED_KEPT = 200;

    private static final String STAGING = """
            CREATE TEMP TABLE IF NOT EXISTS staging (
                device int, seq bigint, ts timestamptz, register bigint, rate int, battery smallint,
                building int, kind smallint, too_late boolean
            ) ON COMMIT DELETE ROWS""";

    /**
     * The one place a reading's identity is decided: {@code (device, seq)}, for the readings in time and the late ones
     * alike. Whoever inserts the identity stores the reading; everyone else holds a repeat. Ordered by key, so two
     * writers with overlapping duplicates cannot deadlock. The join of the two sets must be a hash join, which the
     * transaction asks for: the planner knows nothing about a temporary table.
     */
    private static final String INSERT = """
            WITH fresh AS (
                INSERT INTO reading_identity (device, seq, ts)
                SELECT DISTINCT ON (device, seq) device, seq, ts FROM staging ORDER BY device, seq, ts
                ON CONFLICT DO NOTHING
                RETURNING device, seq, ts
            ), accepted AS MATERIALIZED (
                SELECT DISTINCT ON (s.device, s.seq) s.* FROM staging s JOIN fresh f USING (device, seq, ts)
                 ORDER BY s.device, s.seq
            ), stored AS (
                INSERT INTO reading (device, seq, ts, register, rate, battery)
                SELECT device, seq, ts, register, rate, battery FROM accepted WHERE NOT too_late
                RETURNING ts
            ), late AS (
                INSERT INTO late_reading (device, seq, ts, register, rate)
                SELECT device, seq, ts, register, rate FROM accepted WHERE too_late
                RETURNING 1
            )
            SELECT (SELECT count(*) FROM stored), (SELECT count(*) FROM stored WHERE ts < ?),
                   (SELECT count(*) FROM late)""";

    /**
     * Read from the staging table alone, without a join: the planner knows nothing about a temporary table and once
     * chose a nested loop over the whole registry for it, which took 20 seconds per batch. Marking the minute of a
     * repeat as well costs only a recomputation.
     */
    private static final String MARK_DIRTY = """
            INSERT INTO dirty_minute (minute, building, kind)
            SELECT DISTINCT date_trunc('minute', ts), building, kind FROM staging
             WHERE NOT too_late AND ts < ?""";

    private static final String COUNT = """
            INSERT INTO ingest_ledger AS l (writer, deliveries, stored, duplicate, late_merged, too_late, rejected)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (writer) DO UPDATE SET deliveries = l.deliveries + excluded.deliveries,
                stored = l.stored + excluded.stored, duplicate = l.duplicate + excluded.duplicate,
                late_merged = l.late_merged + excluded.late_merged, too_late = l.too_late + excluded.too_late,
                rejected = l.rejected + excluded.rejected""";

    private final City city;
    private final DataSource dataSource;
    private final Partitions partitions;
    private final FlowLedger flow;
    private final long latenessMillis;
    private final long retentionMillis;

    public ReadingStore(City city, DataSource dataSource, Partitions partitions, FlowLedger flow,
            ServerProperties properties) {
        this.city = city;
        this.flow = flow;
        this.dataSource = dataSource;
        this.partitions = partitions;
        this.latenessMillis = properties.lateness().toMillis();
        this.retentionMillis = properties.retention().toMillis();
    }

    /** Commits the batch or throws and leaves nothing behind. */
    public BatchResult write(int writer, List<Delivery> batch) throws SQLException, IOException {
        List<Reading> readings = new ArrayList<>(batch.size());
        List<Delivery.Refused> refused = new ArrayList<>();
        for (Delivery delivery : batch) {
            switch (delivery.content()) {
                case Delivery.Accepted(Reading reading) -> readings.add(reading);
                case Delivery.Refused r -> refused.add(r);
            }
        }
        preparePartitions(readings);
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                BatchResult result = write(connection, writer, batch, readings, refused);
                FlowLedger.Update confirmations = flow.record(connection, result.effective());
                connection.commit();
                confirmations.adopt();
                return result;
            } catch (SQLException | IOException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        }
    }

    /**
     * Partition DDL locks the parent table, so it happens before the write transaction holds anything. Only the
     * partitions that have a row to take are created: one reading with an odd timestamp must not create every
     * partition between it and the rest.
     */
    private void preparePartitions(List<Reading> readings) throws SQLException {
        if (readings.isEmpty()) {
            return;
        }
        Long closed = closedUntil();
        // Never a partition for a reading that will not go into one: too late, or older than what is retained.
        long oldest = closed == null ? Long.MIN_VALUE : closed - Math.min(latenessMillis, retentionMillis);
        for (Reading reading : readings) {
            if (reading.eventMillis() >= oldest) {
                partitions.ensure(reading.eventMillis());
            }
        }
    }

    private Long closedUntil() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            return closedUntil(statement);
        }
    }

    private static Long closedUntil(Statement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT closed_until FROM window_state")) {
            rows.next();
            Timestamp closed = rows.getTimestamp(1);
            return closed == null ? null : closed.getTime();
        }
    }

    private BatchResult write(Connection connection, int writer, List<Delivery> batch, List<Reading> readings,
            List<Delivery.Refused> refused) throws SQLException, IOException {
        Long closed;
        try (Statement statement = connection.createStatement()) {
            // Held until commit: the window closer cannot move the barrier under this transaction.
            statement.execute("SELECT pg_advisory_xact_lock_shared(" + WindowLock.KEY + ")");
            closed = closedUntil(statement);
            statement.execute(STAGING);
            statement.execute("SET LOCAL enable_nestloop = off");
        }
        long closedUntil = closed == null ? 0 : closed;
        long oldestMerged = closed == null ? Long.MIN_VALUE : closed - latenessMillis;
        // Decided under the lock that holds the barrier still, so retention can only cut behind this.
        long oldestAdmitted = closed == null ? Long.MIN_VALUE : closed - retentionMillis;
        List<Delivery.Refused> rejected = new ArrayList<>(refused);
        List<Delivery> effective = new ArrayList<>(batch.size());
        for (Delivery delivery : batch) {
            if (delivery.content() instanceof Delivery.Accepted(Reading r) && r.eventMillis() < oldestAdmitted) {
                Delivery aged = delivery.refused("older than retention", r.device() + "/" + r.seq());
                rejected.add((Delivery.Refused) aged.content());
                effective.add(aged);
            } else {
                effective.add(delivery);
            }
        }

        StringBuilder csv = new StringBuilder(readings.size() * 80);
        for (Reading r : readings) {
            if (r.eventMillis() < oldestAdmitted) {
                continue;
            }
            boolean tooLate = r.eventMillis() < oldestMerged;
            csv.append(r.device()).append(',').append(r.seq()).append(',').append(Instant.ofEpochMilli(r.eventMillis()))
                    .append(',').append(r.register()).append(',').append(r.rate()).append(',')
                    .append(r.batteryMillivolts()).append(',').append(city.buildingOf(r.device())).append(',')
                    .append(city.kind(r.device()).ordinal()).append(',').append(tooLate ? 't' : 'f').append('\n');
        }
        connection.unwrap(PGConnection.class).getCopyAPI().copyIn("COPY staging FROM STDIN WITH (FORMAT csv)",
                new StringReader(csv.toString()));

        int stored;
        int lateMerged;
        int tooLate;
        try (PreparedStatement dirty = connection.prepareStatement(MARK_DIRTY);
                PreparedStatement insert = connection.prepareStatement(INSERT)) {
            dirty.setTimestamp(1, new Timestamp(closedUntil));
            dirty.executeUpdate();
            insert.setTimestamp(1, new Timestamp(closedUntil));
            try (ResultSet rows = insert.executeQuery()) {
                rows.next();
                stored = rows.getInt(1);
                lateMerged = rows.getInt(2);
                tooLate = rows.getInt(3);
            }
        }
        if (!rejected.isEmpty()) {
            sample(connection, rejected);
        }
        int deliveries = readings.size() + refused.size();
        BatchResult result = new BatchResult(deliveries, stored, deliveries - rejected.size() - stored - tooLate,
                lateMerged, tooLate, rejected.size(), effective);
        try (PreparedStatement count = connection.prepareStatement(COUNT)) {
            count.setInt(1, writer);
            count.setInt(2, result.deliveries());
            count.setInt(3, result.stored());
            count.setInt(4, result.duplicate());
            count.setInt(5, result.lateMerged());
            count.setInt(6, result.tooLate());
            count.setInt(7, result.rejected());
            count.executeUpdate();
        }
        return result;
    }

    private void sample(Connection connection, List<Delivery.Refused> refused) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO rejected (reason, sample) VALUES (?, ?)")) {
            for (Delivery.Refused r : refused.subList(0, Math.min(refused.size(), 20))) {
                insert.setString(1, r.reason());
                insert.setString(2, r.sample());
                insert.addBatch();
            }
            insert.executeBatch();
        }
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM rejected WHERE id <= (SELECT max(id) FROM rejected) - " + REJECTED_KEPT);
        }
    }
}
