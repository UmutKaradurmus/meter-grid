package dev.karadurmus.metergrid.sim;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;

import org.postgresql.ds.PGSimpleDataSource;

import dev.karadurmus.metergrid.api.Frame;
import dev.karadurmus.metergrid.api.FrameStore;
import dev.karadurmus.metergrid.city.Anomaly;
import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.config.GridProperties;
import dev.karadurmus.metergrid.evaluation.AlarmRecord;
import dev.karadurmus.metergrid.evaluation.Audit;
import dev.karadurmus.metergrid.evaluation.Fault;
import dev.karadurmus.metergrid.evaluation.Scoring;
import dev.karadurmus.metergrid.reading.SimCounters;
import dev.karadurmus.metergrid.window.RollupStore;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Produces the demo's recordings from a real run against the compose stack (its own {@code sim} service stopped and an
 * empty database). The simulator runs in this process, so the ground truth and the audit stay outside the server.
 *
 * <pre>
 * Recorder day web/src/recordings/day.json
 * Recorder overload on|off target/overload-on.json
 * </pre>
 */
public final class Recorder {

    private static final String API = "http://127.0.0.1:8405/api";
    private static final String JDBC = "jdbc:postgresql://127.0.0.1:5405/grid";
    private static final long SEED = 7;
    private static final int CREDIT = 1_000;
    private static final long QUARTER = 900_000;
    private static final long HOUR = 3_600_000;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static final City CITY = City.generate(42);
    private static final GridProperties GRID = new GridProperties(42, 12, 200,
            new GridProperties.Mqtt("127.0.0.1", 1885), Duration.ofMinutes(15));
    private static final Instant START = Instant.parse("2026-03-01T18:00:00Z");

    public static void main(String[] args) throws Exception {
        if (args[0].equals("rush")) {
            overload(true, true, Path.of(args[1]));
        } else if (args[0].equals("day")) {
            day(Path.of(args[1]));
        } else {
            overload(args[1].equals("on"), false, Path.of(args[2]));
        }
        System.exit(0);
    }

    private static Simulator simulator(double speed, Audit audit) {
        Simulator simulator = new Simulator(CITY, GRID,
                new SimProperties(SEED, START, speed, true, Duration.ofHours(6), 8, CREDIT, 3_000));
        if (audit != null) {
            simulator.journal(audit::expect);
            simulator.shedJournal(audit::shed);
        }
        return simulator;
    }

    private static JsonNode get(String path) {
        try {
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(API + path)).build(),
                    HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? JSON.readTree(response.body()) : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long deliveries() {
        JsonNode stats = get("/stats");
        return stats == null ? -1 : stats.get("ledger").get("deliveries").asLong();
    }

    private static long dropped() {
        JsonNode stats = get("/stats");
        return stats == null ? 0 : stats.get("brokerDropped").asLong();
    }

    /** Until every published message has been committed or dropped, and that has stayed so for five seconds. */
    private static void drain(long published) throws InterruptedException {
        for (int calm = 0, waited = 0; calm < 5; waited++) {
            calm = deliveries() + dropped() >= published ? calm + 1 : 0;
            if (waited > 300) {
                throw new IllegalStateException("never caught up: " + deliveries() + " of " + published);
            }
            Thread.sleep(1_000);
        }
    }

    private static Connection database() throws SQLException {
        return DriverManager.getConnection(JDBC, "grid", "grid");
    }

    private static Audit.Result audit(Audit audit) throws SQLException {
        try (Connection connection = database(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.setFetchSize(50_000);
            try (ResultSet rows = statement.executeQuery(
                    "SELECT device, seq FROM reading UNION ALL SELECT device, seq FROM late_reading")) {
                while (rows.next()) {
                    audit.stored(rows.getInt(1), rows.getLong(2));
                }
            }
        }
        return audit.result();
    }

    // ---- the recorded day ----

    private static void day(Path out) throws Exception {
        long from = START.toEpochMilli() + 6 * HOUR;
        long to = from + 24 * HOUR;
        Audit audit = new Audit(CITY.deviceCount());
        List<Map<String, Object>> pipeline = new ArrayList<>();
        SimCounters counters;
        List<Fault> faults;
        try (Connection stall = database(); Simulator simulator = simulator(180, audit)) {
            stall.setAutoCommit(false);
            simulator.stopAt(to + HOUR);
            faults = simulator.faults();
            AtomicLong next = new AtomicLong();
            simulator.run(() -> {
                long now = System.currentTimeMillis();
                if (now >= next.get()) {
                    next.set(now + 2_000);
                    JsonNode s = get("/stats");
                    if (s != null && s.get("sim") != null && !s.get("sim").isNull()) {
                        pipeline.add(sample(s));
                    }
                }
            });
            counters = simulator.counters();
        }
        drain(counters.published());

        // Built from the rollups once they have settled, not collected while late readings were still arriving.
        List<Frame> frames = settledFrames(from, to);

        List<AlarmRecord> raised = new ArrayList<>();
        List<JsonNode> alarmNodes = new ArrayList<>();
        get("/alarms?after=0").forEach(a -> {
            alarmNodes.add(a);
            raised.add(new AlarmRecord(Anomaly.valueOf(a.get("type").asString()), a.get("subject").asInt(),
                    a.get("openedMillis").asLong()));
        });
        Scoring.Report report = Scoring.score(faults, raised, 2 * HOUR);

        List<Map<String, Object>> alarms = new ArrayList<>();
        for (JsonNode a : alarmNodes) {
            Scoring.Judged judged = report.alarms().stream()
                    .filter(j -> j.alarm().type().name().equals(a.get("type").asString())
                            && j.alarm().subject() == a.get("subject").asInt()
                            && j.alarm().openedMillis() == a.get("openedMillis").asLong())
                    .findFirst().orElseThrow();
            Map<String, Object> alarm = new LinkedHashMap<>();
            alarm.put("type", a.get("type").asString());
            alarm.put("subject", a.get("subject").asInt());
            alarm.put("openedMillis", a.get("openedMillis").asLong());
            alarm.put("closedMillis", a.get("closedMillis").isNull() ? null : a.get("closedMillis").asLong());
            alarm.put("value", round(a.get("value").asDouble()));
            alarm.put("expected", round(a.get("expected").asDouble()));
            alarm.put("judgement", judged.judgement().name());
            alarm.put("fault", judged.fault());
            alarms.add(alarm);
        }
        List<Map<String, Object>> truth = new ArrayList<>();
        for (int i = 0; i < faults.size(); i++) {
            Fault f = faults.get(i);
            truth.add(Map.of("type", f.type().name(), "subject", f.subject(), "fromMillis", f.fromMillis(),
                    "toMillis", f.toMillis(), "found", !report.missed().contains(i)));
        }

        TreeSet<Integer> devices = new TreeSet<>();
        faults.stream().filter(f -> f.type().subject() == Anomaly.Subject.METER).forEach(f -> devices.add(f.subject()));
        raised.stream().filter(a -> a.type().subject() == Anomaly.Subject.METER)
                .forEach(a -> devices.add(a.subject()));

        Map<String, Object> recording = new LinkedHashMap<>();
        recording.put("recorded", LocalDate.now().toString());
        recording.put("city", get("/city"));
        recording.put("start", from);
        recording.put("step", QUARTER);
        recording.put("frames", frames);
        recording.put("alarms", alarms);
        recording.put("faults", truth);
        recording.put("series", series(devices, from));
        recording.put("score", score(report));
        recording.put("pipeline", pipeline.stream().filter(p -> (long) p.get("time") >= from
                && (long) p.get("time") < to).toList());
        Audit.Result audited = audit(audit);
        Map<String, Object> books = new LinkedHashMap<>();
        books.put("produced", counters.produced());
        books.put("radioLost", counters.radioLost());
        books.put("shed", counters.shed());
        books.put("readingsShed", audit.readingsShed());
        books.put("published", counters.published());
        books.put("repeats", counters.repeats());
        books.put("brokerDropped", dropped());
        books.put("ledger", get("/stats").get("ledger"));
        books.put("audited", audited.expected());
        books.put("missing", audited.missing());
        books.put("duplicated", audited.duplicated());
        books.put("unexpected", audited.unexpected());
        recording.put("books", books);
        Files.writeString(out, JSON.writeValueAsString(recording));
        System.out.println("books " + books);
        System.out.println("score " + report.total() + " precision " + report.total().precision() + " recall "
                + report.total().recall());
    }

    private static List<Frame> settledFrames(long from, long to) throws SQLException, InterruptedException {
        PGSimpleDataSource database = new PGSimpleDataSource();
        database.setUrl(JDBC);
        database.setUser("grid");
        database.setPassword("grid");
        RollupStore rollups = new RollupStore(database);
        for (int waited = 0; !rollups.settled(to); waited++) {
            if (waited > 300) {
                throw new IllegalStateException("the rollups never settled");
            }
            Thread.sleep(1_000);
        }
        FrameStore store = new FrameStore(database, CITY);
        List<Frame> frames = new ArrayList<>();
        for (long quarter = from; quarter < to; quarter += QUARTER) {
            frames.add(store.frame(quarter));
        }
        return frames;
    }

    private static double round(double value) {
        return Math.round(value * 1_000) / 1_000.0;
    }

    private static Map<String, Object> sample(JsonNode s) {
        Map<String, Object> sample = new LinkedHashMap<>();
        sample.put("time", s.get("sim").get("simMillis").asLong());
        sample.put("rate", s.get("messagesPerSecond").asLong());
        sample.put("p50", s.get("p50Millis").asLong());
        sample.put("p99", s.get("p99Millis").asLong());
        sample.put("gateways", s.get("sim").get("buffered").asLong());
        sample.put("broker", s.get("inBroker").asLong());
        return sample;
    }

    private static List<Map<String, Object>> score(Scoring.Report report) {
        List<Map<String, Object>> rows = new ArrayList<>();
        report.byType().forEach((type, t) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("type", type.name());
            row.put("faults", t.faults());
            row.put("found", t.found());
            row.put("correct", t.correct());
            row.put("wrongType", t.wrongType());
            row.put("falseAlarms", t.falseAlarms());
            row.put("delayMinutes", t.found() == 0 ? null : t.delayMillis() / 60_000 / t.found());
            rows.add(row);
        });
        return rows;
    }

    /** For each listed meter: its own day and the median of its neighbours of the same kind. */
    private static Map<Integer, Object> series(TreeSet<Integer> devices, long from) throws SQLException {
        Map<Integer, Object> all = new LinkedHashMap<>();
        Map<String, Integer[]> peers = new LinkedHashMap<>();
        try (Connection connection = database();
                PreparedStatement own = connection.prepareStatement("""
                        SELECT floor(extract(epoch FROM ts - ?) / 900)::int, rate, battery FROM reading
                         WHERE device = ? AND ts >= ? AND ts < ? ORDER BY ts""");
                PreparedStatement neighbours = connection.prepareStatement("""
                        SELECT floor(extract(epoch FROM r.ts - ?) / 900)::int,
                               percentile_disc(0.5) WITHIN GROUP (ORDER BY abs(r.rate))
                          FROM meter m JOIN reading r ON r.device = m.device
                         WHERE m.gateway = ? AND m.kind = ? AND m.building >= 0 AND r.ts >= ? AND r.ts < ?
                         GROUP BY 1""")) {
            Timestamp start = new Timestamp(from);
            Timestamp end = new Timestamp(from + 96 * QUARTER);
            for (int device : devices) {
                Integer[] rate = new Integer[96];
                Integer[] battery = new Integer[96];
                own.setTimestamp(1, start);
                own.setInt(2, device);
                own.setTimestamp(3, start);
                own.setTimestamp(4, end);
                try (ResultSet rows = own.executeQuery()) {
                    while (rows.next()) {
                        rate[rows.getInt(1)] = rows.getInt(2);
                        battery[rows.getInt(1)] = rows.getInt(3);
                    }
                }
                int gateway = CITY.gatewayOf(device);
                int kind = CITY.kind(device).ordinal();
                Integer[] median = peers.get(gateway + "/" + kind);
                if (median == null) {
                    median = new Integer[96];
                    neighbours.setTimestamp(1, start);
                    neighbours.setInt(2, gateway);
                    neighbours.setInt(3, kind);
                    neighbours.setTimestamp(4, start);
                    neighbours.setTimestamp(5, end);
                    try (ResultSet rows = neighbours.executeQuery()) {
                        while (rows.next()) {
                            median[rows.getInt(1)] = rows.getInt(2);
                        }
                    }
                    peers.put(gateway + "/" + kind, median);
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("rate", rate);
                entry.put("peers", median);
                if (kind == 1) {
                    entry.put("battery", battery);
                }
                all.put(device, entry);
            }
        }
        return all;
    }

    // ---- the overload experiment ----

    private static void lock(Connection connection, boolean wanted) {
        try (Statement statement = connection.createStatement()) {
            if (wanted) {
                statement.execute("LOCK TABLE reading IN EXCLUSIVE MODE");
            } else {
                connection.rollback();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final int CALM_SECONDS = 15;
    private static final int STALL_SECONDS = 180;
    private static final int RUSH_SECONDS = 40;

    /**
     * Either the database stops for a while (its table of readings is locked, so no writer can commit), or the town is
     * played eleven times faster. Then normal running until the backlog is gone.
     */
    private static void overload(boolean credit, boolean rush, Path out) throws Exception {
        int disturbed = rush ? RUSH_SECONDS : STALL_SECONDS;
        Audit audit = new Audit(CITY.deviceCount());
        List<Map<String, Object>> samples = new ArrayList<>();
        AtomicLong tick = new AtomicLong();
        SimCounters counters;
        long droppedBefore = dropped();
        try (Connection stall = database(); Simulator simulator = simulator(180, audit)) {
            stall.setAutoCommit(false);
            simulator.credit(credit);
            simulator.stopAt(Long.MAX_VALUE);
                        long begin = System.nanoTime();
            long[] calm = { 0 };
            simulator.run(() -> {
                long elapsed = (System.nanoTime() - begin) / 1_000_000;
                long second = elapsed / 1_000;
                if (second <= tick.get()) {
                    return;
                }
                tick.set(second);
                boolean now = second >= CALM_SECONDS && second < CALM_SECONDS + disturbed;
                int speed = rush && now ? 2_000 : 180;
                simulator.speed(speed);
                if (!rush) {
                    lock(stall, now);
                }
                JsonNode s = get("/stats");
                if (s == null || s.get("sim").isNull()) {
                    return;
                }
                SimCounters c = simulator.counters();
                Map<String, Object> sample = new LinkedHashMap<>();
                sample.put("second", second);
                // The town reports in bursts, one per simulated quarter hour, so this is the average rate asked of it.
                sample.put("offered", c.simMillis() > 0 && calm[0] < 8 ? (long) CITY.meterCount() * speed / 900 : 0);
                sample.put("committed", s.get("messagesPerSecond").asLong());
                sample.put("gateways", c.buffered());
                // For the chart, what may still be committed: this run's discards will not be. No write-off happens
                // during a recording, so the difference is exact.
                long waiting = Math.max(0, c.outstanding() - (s.get("brokerDropped").asLong() - droppedBefore));
                sample.put("broker", waiting);
                sample.put("outstanding", c.outstanding());
                sample.put("shed", c.shed());
                sample.put("dropped", s.get("brokerDropped").asLong() - droppedBefore);
                sample.put("p99", s.get("p99Millis").asLong());
                samples.add(sample);
                // Caught up only when the backlog has stayed away, not when it was once seen empty.
                boolean empty = c.buffered() < 2_000 && waiting < 2_000;
                calm[0] = empty && second > CALM_SECONDS + disturbed ? calm[0] + 1 : 0;
                if (calm[0] >= 8 || second > CALM_SECONDS + disturbed + 90) {
                    simulator.stopAt(c.simMillis());
                }
            });
            counters = simulator.counters();
        }
        drain(counters.published() + droppedBefore);
        Audit.Result audited = audit(audit);
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("recorded", LocalDate.now().toString());
        run.put("credit", credit);
        run.put("calmSeconds", CALM_SECONDS);
        run.put("disturbedSeconds", disturbed);
        run.put("samples", samples);
        run.put("produced", counters.produced());
        run.put("radioLost", counters.radioLost());
        run.put("shed", counters.shed());
        run.put("readingsShed", audit.readingsShed());
        run.put("limit", (long) CREDIT * CITY.gatewayCount());
        run.put("published", counters.published());
        run.put("brokerDropped", dropped() - droppedBefore);
        run.put("audited", audited.expected());
        run.put("missing", audited.missing());
        run.put("duplicated", audited.duplicated());
        Files.writeString(out, JSON.writeValueAsString(run));
        run.remove("samples");
        System.out.println(run);
        samples.forEach(System.out::println);
    }
}
