package dev.karadurmus.metergrid.ingest;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

import javax.sql.DataSource;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import dev.karadurmus.metergrid.city.City;

/**
 * Which publications of each gateway the database has. It is what the gateways' credit is granted against, so it is
 * written in the same transaction as the readings and counts a publication once, however often it is delivered.
 *
 * <p>A refused message confirms its number only in a session already known from a reading that was accepted: otherwise
 * anything that claims a high session could shut a gateway out of its own.
 *
 * <p>Numbers are confirmed almost in order: all up to {@code upto} are done, and a few above it. One writer owns a
 * gateway, so its state needs no lock; it is replaced only after the commit.
 */
@Component
@Profile("!sim")
public class FlowLedger {

    /**
     * Numbers kept above a gap. In normal running there are fewer than the credit window. A gap that is never filled
     * (the broker lost that message) is eventually stepped over; its number then never counts, which can only leave a
     * gateway with less credit, never with more.
     */
    static final int MAX_ABOVE = 5_000;

    private record State(long session, long upto, long confirmed, TreeSet<Long> above) {

        State confirm(long pid) {
            if (pid <= upto || !above.add(pid)) {
                return this;
            }
            long next = upto;
            while (above.remove(next + 1)) {
                next++;
            }
            if (above.size() > MAX_ABOVE) {
                next = above.pollFirst();
            }
            return new State(session, next, confirmed + 1, above);
        }
    }

    /** What one transaction changes, to be adopted once it has committed. */
    public final class Update {
        private final Map<Integer, State> changed;

        private Update(Map<Integer, State> changed) {
            this.changed = changed;
        }

        public void adopt() {
            changed.forEach(FlowLedger.this::adopt);
        }
    }

    private final DataSource dataSource;
    private final State[] states;
    private final AtomicLongArray sessions;
    private final AtomicLongArray confirmed;
    private final AtomicLong losses = new AtomicLong();

    public FlowLedger(City city, DataSource dataSource) {
        this.dataSource = dataSource;
        this.states = new State[city.gatewayCount()];
        this.sessions = new AtomicLongArray(states.length);
        this.confirmed = new AtomicLongArray(states.length);
        Arrays.setAll(states, g -> new State(0, 0, 0, new TreeSet<>()));
    }

    /** Reads what an earlier run of the server committed, so that what was outstanding then still is. */
    public void load() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            Arrays.setAll(states, g -> new State(0, 0, 0, new TreeSet<>()));
            for (int g = 0; g < states.length; g++) {
                sessions.set(g, 0);
                confirmed.set(g, 0);
            }
            try (ResultSet rows = statement.executeQuery(
                    "SELECT gateway, session, upto, confirmed, above FROM gateway_flow")) {
                while (rows.next()) {
                    int gateway = rows.getInt(1);
                    if (gateway < states.length) {
                        TreeSet<Long> above = new TreeSet<>(Arrays.asList((Long[]) rows.getArray(5).getArray()));
                        adopt(gateway, new State(rows.getLong(2), rows.getLong(3), rows.getLong(4), above));
                    }
                }
            }
            try (ResultSet rows = statement.executeQuery("SELECT losses FROM flow_losses")) {
                rows.next();
                losses.set(rows.getLong(1));
            }
        }
    }

    /** Writes the batch's confirmations in the caller's transaction. */
    Update record(Connection connection, List<Delivery> batch) throws SQLException {
        Map<Integer, State> changed = new HashMap<>();
        // Accepted readings first: they are what makes a session known.
        List<Delivery> ordered = new ArrayList<>(batch);
        ordered.sort(Comparator.comparingInt(d -> d.content() instanceof Delivery.Accepted ? 0 : 1));
        for (Delivery delivery : ordered) {
            int gateway = delivery.gateway();
            if (gateway < 0 || delivery.pid() <= 0) {
                continue;
            }
            State state = changed.get(gateway);
            if (state == null) {
                State old = states[gateway];
                state = new State(old.session(), old.upto(), old.confirmed(), new TreeSet<>(old.above()));
            }
            if (delivery.session() > state.session() && delivery.content() instanceof Delivery.Accepted) {
                state = new State(delivery.session(), 0, 0, new TreeSet<>());
            }
            if (delivery.session() == state.session()) {
                changed.put(gateway, state.confirm(delivery.pid()));
            }
        }
        if (!changed.isEmpty()) {
            try (PreparedStatement upsert = connection.prepareStatement("""
                    INSERT INTO gateway_flow (gateway, session, upto, confirmed, above) VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (gateway) DO UPDATE SET session = excluded.session, upto = excluded.upto,
                        confirmed = excluded.confirmed, above = excluded.above""")) {
                for (var entry : new ArrayList<>(changed.entrySet())) {
                    State state = entry.getValue();
                    Array above = connection.createArrayOf("bigint", state.above().toArray());
                    upsert.setInt(1, entry.getKey());
                    upsert.setLong(2, state.session());
                    upsert.setLong(3, state.upto());
                    upsert.setLong(4, state.confirmed());
                    upsert.setArray(5, above);
                    upsert.addBatch();
                }
                upsert.executeBatch();
            }
        }
        return new Update(changed);
    }

    private void adopt(int gateway, State state) {
        states[gateway] = state;
        sessions.set(gateway, state.session());
        confirmed.set(gateway, state.confirmed());
    }

    /** Declares that what is outstanding will never arrive. Persisted, so that it is said exactly once. */
    public void writeOff() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("UPDATE flow_losses SET losses = losses + 1 RETURNING losses")) {
            rows.next();
            losses.set(rows.getLong(1));
        }
    }

    /** Whether this consumer has had a session at the broker that could be lost. */
    boolean consumerKnown(int consumer) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement select = connection.prepareStatement(
                        "SELECT 1 FROM consumer_session WHERE consumer = ?")) {
            select.setInt(1, consumer);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next();
            }
        }
    }

    void consumerSubscribed(int consumer) throws SQLException {
        try (Connection connection = dataSource.getConnection(); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO consumer_session (consumer) VALUES (?) ON CONFLICT DO NOTHING")) {
            insert.setInt(1, consumer);
            insert.executeUpdate();
        }
    }

    public long losses() {
        return losses.get();
    }

    public long[] sessions() {
        return copy(sessions);
    }

    public long[] confirmed() {
        return copy(confirmed);
    }

    private static long[] copy(AtomicLongArray values) {
        long[] copy = new long[values.length()];
        for (int i = 0; i < copy.length; i++) {
            copy[i] = values.get(i);
        }
        return copy;
    }
}
