package dev.karadurmus.metergrid.detect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.List;

import javax.sql.DataSource;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import dev.karadurmus.metergrid.city.City;

/** Feeds the detector with closed windows read back from the database, deduplicated and in event-time order. */
@Service
@Profile("!sim")
public class DetectionService {

    private final DataSource dataSource;
    private final AlarmStore alarms;
    private final City city;
    private final Detector detector;

    public DetectionService(DataSource dataSource, AlarmStore alarms, City city) {
        this.dataSource = dataSource;
        this.alarms = alarms;
        this.city = city;
        this.detector = new Detector(city, Thresholds.DEFAULT);
    }

    private long lastStart = Long.MIN_VALUE;
    private List<Finding> lastFindings;

    /** May be called again for the same window after a failure; the detector still sees it only once. */
    public void window(long startMillis, long endMillis) throws SQLException {
        if (startMillis != lastStart) {
            if (lastStart == Long.MIN_VALUE) {
                relearn(startMillis, endMillis - startMillis);
            }
            lastFindings = detector.next(read(startMillis, endMillis));
            lastStart = startMillis;
        }
        alarms.apply(endMillis, lastFindings);
    }

    /**
     * The detector's state is in memory. After a restart it is rebuilt from the windows that are still stored and have
     * been looked at before, without touching the alarms.
     */
    private void relearn(long until, long width) throws SQLException {
        Long first = firstStored();
        if (first == null) {
            return;
        }
        for (long start = Math.floorDiv(first, width) * width; start < until; start += width) {
            detector.next(read(start, start + width));
        }
    }

    private Long firstStored() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT min(ts) FROM reading")) {
            rows.next();
            Timestamp first = rows.getTimestamp(1);
            return first == null ? null : first.getTime();
        }
    }

    /** Retention for the alarms: the closed ones go with the readings that caused them. */
    public void forget(long cutoffMillis) throws SQLException {
        alarms.forget(cutoffMillis);
    }

    private Snapshot read(long startMillis, long endMillis) throws SQLException {
        Snapshot window = Snapshot.empty(startMillis, city.deviceCount());
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement select = connection.prepareStatement("""
                    SELECT device, rate, register, battery FROM reading
                     WHERE ts >= ? AND ts < ? ORDER BY ts, seq""")) {
                select.setFetchSize(10_000);
                select.setTimestamp(1, new Timestamp(startMillis));
                select.setTimestamp(2, new Timestamp(endMillis));
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        window.add(rows.getInt(1), rows.getInt(2), rows.getLong(3), rows.getInt(4));
                    }
                }
            } finally {
                connection.rollback();
                connection.setAutoCommit(true);
            }
        }
        return window;
    }
}
