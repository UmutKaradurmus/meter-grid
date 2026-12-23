package dev.karadurmus.metergrid.api;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;

/** The server's side of the books, as committed together with the readings. */
@Repository
@Profile("!sim")
public class LedgerStore {

    private final DataSource dataSource;

    public LedgerStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public record Ledger(long deliveries, long stored, long duplicate, long lateMerged, long tooLate, long rejected) {
    }

    public Ledger read() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("""
                        SELECT coalesce(sum(deliveries), 0), coalesce(sum(stored), 0), coalesce(sum(duplicate), 0),
                               coalesce(sum(late_merged), 0), coalesce(sum(too_late), 0), coalesce(sum(rejected), 0)
                          FROM ingest_ledger""")) {
            rows.next();
            return new Ledger(rows.getLong(1), rows.getLong(2), rows.getLong(3), rows.getLong(4), rows.getLong(5),
                    rows.getLong(6));
        }
    }
}
