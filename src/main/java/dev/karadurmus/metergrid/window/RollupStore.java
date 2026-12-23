package dev.karadurmus.metergrid.window;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Closing windows and rolling them up. Rollups are recomputed from the level below, never incremented, so doing it
 * again after a crash or for a late reading gives the same result.
 */
@Component
@Profile("!sim")
public class RollupStore {

    public static final long QUARTER_MILLIS = 15 * 60_000L;

    private final DataSource dataSource;
    /** Quarters that late readings have changed, with a number that grows each time, for whoever keeps a copy. */
    private final Map<Long, Long> revised = new ConcurrentHashMap<>();
    private final AtomicLong revision = new AtomicLong();

    public RollupStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** {@code closedUntil}, {@code rolledUntil} and {@code detectedUntil} in epoch millis, or {@code null}. */
    public record State(Long closedUntil, Long rolledUntil, Long detectedUntil) {
    }

    public State state() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            return state(statement);
        }
    }

    private static State state(Statement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery(
                "SELECT closed_until, rolled_until, detected_until FROM window_state")) {
            rows.next();
            return new State(millis(rows.getTimestamp(1)), millis(rows.getTimestamp(2)), millis(rows.getTimestamp(3)));
        }
    }

    private static Long millis(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.getTime();
    }

    /** The quarters changed and not yet acknowledged. */
    public Map<Long, Long> revised() {
        return Map.copyOf(revised);
    }

    /** Forgets what has been dealt with; a quarter that changed again meanwhile stays. */
    public void acknowledge(Map<Long, Long> handled) {
        handled.forEach(revised::remove);
    }

    /** Whether everything up to {@code untilMillis} is closed and rolled up, with no late reading still waiting. */
    public boolean settled(long untilMillis) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(
                        "SELECT rolled_until, EXISTS (SELECT 1 FROM dirty_minute) FROM window_state")) {
            rows.next();
            Long rolled = millis(rows.getTimestamp(1));
            return rolled != null && rolled >= untilMillis && !rows.getBoolean(2);
        }
    }

    /** The oldest quarter that has been rolled up, or {@code null}. */
    public Long firstQuarter() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT min(quarter) FROM usage_quarter")) {
            rows.next();
            return millis(rows.getTimestamp(1));
        }
    }

    /** Moves the barrier forward. The exclusive lock is held only for this one statement. */
    public void close(long untilMillis) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (Statement lock = connection.createStatement();
                    PreparedStatement update = connection.prepareStatement(
                            "UPDATE window_state SET closed_until = greatest(closed_until, ?)")) {
                lock.execute("SELECT pg_advisory_xact_lock(" + WindowLock.KEY + ")");
                update.setTimestamp(1, new Timestamp(untilMillis));
                update.executeUpdate();
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        }
    }

    /**
     * Brings the rollups up to the barrier: the newly closed minutes plus every minute marked dirty by late data, then
     * the quarters and days they belong to. One transaction, so it happens completely or not at all.
     */
    public int rollUp() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("""
                        CREATE TEMP TABLE IF NOT EXISTS todo (minute timestamptz, building int, kind smallint)
                        ON COMMIT DELETE ROWS""");
                int late = statement.executeUpdate("""
                        WITH taken AS (DELETE FROM dirty_minute RETURNING minute, building, kind)
                        INSERT INTO todo SELECT * FROM taken""");
                State state = state(statement);
                Timestamp from = new Timestamp(state.rolledUntil() == null ? 0 : state.rolledUntil());
                Timestamp to = new Timestamp(state.closedUntil() == null ? 0 : state.closedUntil());
                // Bounds as parameters, so that only the partitions of the newly closed range are read.
                try (PreparedStatement fresh = connection.prepareStatement("""
                        INSERT INTO usage_minute (minute, building, kind, readings, rate_sum)
                        SELECT date_trunc('minute', r.ts), m.building, m.kind, count(*), sum(r.rate)
                          FROM reading r JOIN meter m USING (device)
                         WHERE r.ts >= ? AND r.ts < ? AND m.building >= 0
                         GROUP BY 1, 2, 3
                        ON CONFLICT (minute, building, kind)
                        DO UPDATE SET readings = excluded.readings, rate_sum = excluded.rate_sum""")) {
                    fresh.setTimestamp(1, from);
                    fresh.setTimestamp(2, to);
                    fresh.executeUpdate();
                }
                if (late > 0) {
                    // A temporary table has no statistics of its own, and the join below depends on them.
                    statement.execute("ANALYZE todo");
                    statement.execute("""
                            INSERT INTO usage_minute (minute, building, kind, readings, rate_sum)
                            SELECT t.minute, t.building, t.kind, count(*), sum(r.rate)
                              FROM (SELECT DISTINCT * FROM todo) t
                              JOIN meter m ON m.building = t.building AND m.kind = t.kind AND t.building >= 0
                              JOIN reading r ON r.device = m.device
                               AND r.ts >= t.minute AND r.ts < t.minute + interval '1 minute'
                             GROUP BY 1, 2, 3
                            ON CONFLICT (minute, building, kind)
                            DO UPDATE SET readings = excluded.readings, rate_sum = excluded.rate_sum""");
                }
                List<Long> changed = new ArrayList<>();
                if (late > 0) {
                    try (ResultSet rows = statement.executeQuery(
                            "SELECT DISTINCT date_bin('15 minutes', minute, '2000-01-01Z') FROM todo")) {
                        while (rows.next()) {
                            changed.add(rows.getTimestamp(1).getTime());
                        }
                    }
                }
                rollQuarters(connection, from, to);
                rollDays(statement);
                statement.executeUpdate("UPDATE window_state SET rolled_until = closed_until");
                connection.commit();
                changed.forEach(quarter -> revised.put(quarter, revision.incrementAndGet()));
                return late;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        }
    }

    private static void rollQuarters(Connection connection, Timestamp from, Timestamp to) throws SQLException {
        try (Statement statement = connection.createStatement();
                PreparedStatement touched = connection.prepareStatement("""
                        INSERT INTO todo_quarter
                        SELECT date_bin('15 minutes', minute, '2000-01-01Z') FROM todo
                        UNION
                        SELECT date_bin('15 minutes', minute, '2000-01-01Z') FROM usage_minute
                         WHERE minute >= ? AND minute < ?""")) {
            statement.execute("""
                    CREATE TEMP TABLE IF NOT EXISTS todo_quarter (quarter timestamptz) ON COMMIT DELETE ROWS""");
            touched.setTimestamp(1, from);
            touched.setTimestamp(2, to);
            touched.executeUpdate();
            rollQuarters(statement);
        }
    }

    private static void rollQuarters(Statement statement) throws SQLException {
        statement.executeUpdate("""
                INSERT INTO usage_quarter (quarter, building, kind, readings, rate_sum)
                SELECT t.quarter, u.building, u.kind, sum(u.readings), sum(u.rate_sum)
                  FROM todo_quarter t
                  JOIN usage_minute u ON u.minute >= t.quarter AND u.minute < t.quarter + interval '15 minutes'
                 GROUP BY 1, 2, 3
                ON CONFLICT (quarter, building, kind)
                DO UPDATE SET readings = excluded.readings, rate_sum = excluded.rate_sum""");
    }

    private static void rollDays(Statement statement) throws SQLException {
        statement.executeUpdate("""
                INSERT INTO usage_day (day, building, kind, readings, rate_sum)
                SELECT d.day, u.building, u.kind, sum(u.readings), sum(u.rate_sum)
                  FROM (SELECT DISTINCT date_bin('1 day', quarter, '2000-01-01Z') AS day FROM todo_quarter) d
                  JOIN usage_quarter u ON u.quarter >= d.day AND u.quarter < d.day + interval '1 day'
                 GROUP BY 1, 2, 3
                ON CONFLICT (day, building, kind)
                DO UPDATE SET readings = excluded.readings, rate_sum = excluded.rate_sum""");
    }
}
