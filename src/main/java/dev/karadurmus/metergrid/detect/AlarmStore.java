package dev.karadurmus.metergrid.detect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import dev.karadurmus.metergrid.city.Anomaly;

/** Alarms open when a finding first appears and close with the first window that no longer has it. */
@Component
@Profile("!sim")
public class AlarmStore {

    private final DataSource dataSource;

    public AlarmStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public record Alarm(long id, Anomaly type, int subject, long openedMillis, Long closedMillis, double value,
            double expected) {
    }

    /**
     * Applies one window's findings and records that the window has been looked at, in one transaction.
     *
     * @param findings {@code null} when the window could not be judged, which leaves the alarms as they are
     */
    public void apply(long windowEndMillis, List<Finding> findings) throws SQLException {
        Timestamp end = new Timestamp(windowEndMillis);
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement raise = connection.prepareStatement("""
                    INSERT INTO alarm (type, subject_kind, subject, opened_at, last_seen_at, value, expected)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (type, subject_kind, subject) WHERE closed_at IS NULL
                    DO UPDATE SET last_seen_at = excluded.last_seen_at, value = excluded.value""");
                    PreparedStatement close = connection.prepareStatement(
                            "UPDATE alarm SET closed_at = ? WHERE closed_at IS NULL AND last_seen_at < ?");
                    PreparedStatement done = connection.prepareStatement(
                            "UPDATE window_state SET detected_until = ?")) {
                for (Finding f : findings == null ? List.<Finding>of() : findings) {
                    raise.setString(1, f.type().name());
                    raise.setString(2, f.type().subject().name());
                    raise.setInt(3, f.subject());
                    raise.setTimestamp(4, end);
                    raise.setTimestamp(5, end);
                    raise.setDouble(6, f.value());
                    raise.setDouble(7, f.expected());
                    raise.addBatch();
                }
                raise.executeBatch();
                close.setTimestamp(1, end);
                close.setTimestamp(2, end);
                if (findings != null) {
                    close.executeUpdate();
                }
                done.setTimestamp(1, end);
                done.executeUpdate();
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        }
    }

    /** The most alarms one answer holds. */
    static final int PAGE = 2_000;

    /** A page of history: the alarms with an id above {@code afterId}, from the oldest of them on. */
    public List<Alarm> page(long afterId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement select = connection.prepareStatement("""
                        SELECT id, type, subject, opened_at, closed_at, value, expected
                          FROM alarm WHERE id > ? ORDER BY id LIMIT ?""")) {
            select.setLong(1, afterId);
            select.setInt(2, PAGE);
            return read(select);
        }
    }

    /**
     * The state of the town: every open alarm, however many, and the newest of those closed no earlier than
     * {@code closedSinceMillis}. There is at most one open alarm per kind and subject, which bounds the first part.
     */
    public List<Alarm> current(long closedSinceMillis) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement select = connection.prepareStatement("""
                        SELECT id, type, subject, opened_at, closed_at, value, expected
                          FROM alarm WHERE closed_at IS NULL
                        UNION ALL
                        (SELECT id, type, subject, opened_at, closed_at, value, expected
                           FROM alarm WHERE closed_at >= ? ORDER BY id DESC LIMIT ?)
                        ORDER BY id""")) {
            select.setTimestamp(1, new Timestamp(closedSinceMillis));
            select.setInt(2, PAGE);
            return read(select);
        }
    }

    void forget(long closedBeforeMillis) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement delete = connection.prepareStatement("DELETE FROM alarm WHERE closed_at < ?")) {
            delete.setTimestamp(1, new Timestamp(closedBeforeMillis));
            delete.executeUpdate();
        }
    }

    private static List<Alarm> read(PreparedStatement select) throws SQLException {
        List<Alarm> alarms = new ArrayList<>();
        try (ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                Timestamp closed = rows.getTimestamp(5);
                alarms.add(new Alarm(rows.getLong(1), Anomaly.valueOf(rows.getString(2)), rows.getInt(3),
                        rows.getTimestamp(4).getTime(), closed == null ? null : closed.getTime(), rows.getDouble(6),
                        rows.getDouble(7)));
            }
        }
        return alarms;
    }
}
