package dev.karadurmus.metergrid.storage;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import dev.karadurmus.metergrid.config.ServerProperties;

/**
 * Native range partitions, created just before they are needed and dropped whole when they age out. Table names come
 * from a fixed list and bounds are numbers, so the DDL below is never built from outside input.
 */
@Component
@Profile("!sim")
public class Partitions {

    public static final List<String> TABLES = List.of("reading", "usage_minute", "usage_quarter");
    private static final long LOCK = 0x6d657465_72706172L;
    private static final Logger log = LoggerFactory.getLogger(Partitions.class);

    private final DataSource dataSource;
    private final long widthMillis;
    private final Set<Long> known = ConcurrentHashMap.newKeySet();

    public Partitions(DataSource dataSource, ServerProperties properties) {
        this.dataSource = dataSource;
        this.widthMillis = properties.partition().toMillis();
    }

    public long index(long millis) {
        return Math.floorDiv(millis, widthMillis);
    }

    /** Makes sure every partitioned table can take a row at {@code millis}. */
    public void ensure(long millis) throws SQLException {
        long index = index(millis);
        if (!known.contains(index)) {
            create(index);
            known.add(index);
        }
    }

    private void create(long index) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            try {
                statement.execute("SELECT pg_advisory_xact_lock(" + LOCK + ")");
                for (String table : TABLES) {
                    attach(statement, table, table + "_p" + index,
                            "'" + Instant.ofEpochMilli(index * widthMillis) + "'",
                            "'" + Instant.ofEpochMilli((index + 1) * widthMillis) + "'");
                }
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
     * Creates the table on its own and then attaches it. {@code CREATE TABLE ... PARTITION OF} would need an
     * exclusive lock on the parent: it waits for the longest running reader, and every writer then queues behind it.
     * {@code ATTACH PARTITION} only takes a lock that reads and writes do not conflict with.
     */
    private static void attach(Statement statement, String table, String name, String from, String to)
            throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT to_regclass('" + name + "') IS NOT NULL")) {
            rows.next();
            if (rows.getBoolean(1)) {
                return;
            }
        }
        statement.execute("CREATE TABLE " + name + " (LIKE " + table + " INCLUDING DEFAULTS INCLUDING INDEXES "
                + "INCLUDING CONSTRAINTS)");
        statement.execute("ALTER TABLE " + table + " ATTACH PARTITION " + name + " FOR VALUES FROM (" + from
                + ") TO (" + to + ")");
    }

    /**
     * Drops every partition that ends at or before {@code cutoffMillis}. Detaching concurrently keeps writers and
     * readers of the parent table running; a detach interrupted by a crash is finished first.
     */
    public int dropBefore(long cutoffMillis) throws SQLException {
        int dropped = 0;
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            for (String table : TABLES) {
                for (Partition partition : list(statement, table)) {
                    if ((partition.index() + 1) * widthMillis > cutoffMillis) {
                        continue;
                    }
                    drop(statement, table, partition);
                    known.remove(partition.index());
                    dropped++;
                }
            }
            // What is not partitioned ages out by row, at the same boundary as the partitions: an identity stays as
            // long as the row it guards, and nothing older than the boundary is admitted any more.
            String boundary = "'" + Instant.ofEpochMilli(index(cutoffMillis) * widthMillis) + "'";
            statement.executeUpdate("DELETE FROM late_reading WHERE ts < " + boundary);
            statement.executeUpdate("DELETE FROM reading_identity WHERE ts < " + boundary);
        }
        if (dropped > 0) {
            log.info("retention dropped {} partitions before {}", dropped, Instant.ofEpochMilli(cutoffMillis));
        }
        return dropped;
    }

    private static void drop(Statement statement, String table, Partition partition) throws SQLException {
        if (partition.attached()) {
            statement.execute("ALTER TABLE " + table + " DETACH PARTITION " + partition.name()
                    + (partition.detachPending() ? " FINALIZE" : " CONCURRENTLY"));
        }
        statement.execute("DROP TABLE " + partition.name());
    }

    private record Partition(String name, long index, boolean attached, boolean detachPending) {
    }

    private List<Partition> list(Statement statement, String table) throws SQLException {
        String sql = """
                SELECT c.relname, i.inhrelid IS NOT NULL, coalesce(i.inhdetachpending, false)
                  FROM pg_class c LEFT JOIN pg_inherits i ON i.inhrelid = c.oid
                 WHERE c.relkind = 'r' AND c.relnamespace = current_schema()::regnamespace
                   AND c.relname ~ '^%s_p[0-9]+$'
                 ORDER BY c.relname""".formatted(table);
        List<Partition> partitions = new ArrayList<>();
        try (ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                String name = rows.getString(1);
                long index = Long.parseLong(name.substring(table.length() + 2));
                partitions.add(new Partition(name, index, rows.getBoolean(2), rows.getBoolean(3)));
            }
        }
        return partitions;
    }
}
