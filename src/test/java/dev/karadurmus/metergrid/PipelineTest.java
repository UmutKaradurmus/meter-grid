package dev.karadurmus.metergrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;

import dev.karadurmus.metergrid.config.GridProperties;
import dev.karadurmus.metergrid.evaluation.Audit;
import dev.karadurmus.metergrid.ingest.FlowLedger;
import dev.karadurmus.metergrid.ingest.IngestStats;
import dev.karadurmus.metergrid.ingest.MqttIngest;
import dev.karadurmus.metergrid.reading.SimCounters;
import dev.karadurmus.metergrid.reading.Topics;
import dev.karadurmus.metergrid.sim.SimProperties;
import dev.karadurmus.metergrid.sim.Simulator;
import dev.karadurmus.metergrid.window.WindowCloser;

/**
 * Gateways, broker, server and database together, audited reading by reading. The database is stalled and the
 * consumers are killed to see that pressure travels back and nothing disappears unnoticed.
 */
class PipelineTest extends IntegrationTest {

    private static final int CREDIT = 100;
    private static Instant nextStart = Instant.parse("2026-06-01T00:00:00Z");

    @Autowired
    private GridProperties grid;
    @Autowired
    private MqttIngest ingest;
    @Autowired
    private IngestStats stats;
    @Autowired
    private WindowCloser closer;
    @Autowired
    private FlowLedger flow;

    /** A town playing in another thread, its sent readings recorded for the audit. */
    private final class Town implements AutoCloseable {
        final Simulator simulator;
        final List<long[]> sent = new ArrayList<>();
        final List<long[]> shed = new ArrayList<>();
        final Thread thread;

        Town(Duration length, boolean credit) {
            this(length, credit, 1);
        }

        /** @param haste how much faster than real time the simulator's clock runs */
        Town(Duration length, boolean credit, int haste) {
            Instant start = nextStart;
            nextStart = nextStart.plus(Duration.ofDays(3));
            simulator = new Simulator(city, grid, new SimProperties(7, start, 1_200, false, Duration.ofHours(6), 2,
                    CREDIT, 100_000));
            simulator.credit(credit);
            simulator.clock(() -> System.nanoTime() * haste);
            simulator.stopAt(start.plus(length).toEpochMilli());
            simulator.journal((device, seq) -> sent.add(new long[] { device, seq }));
            simulator.shedJournal((device, seq) -> shed.add(new long[] { device, seq }));
            thread = Thread.ofPlatform().start(() -> simulator.run(() -> {
            }));
        }

        SimCounters counters() {
            return simulator.counters();
        }

        void finish() {
            try {
                thread.join(Duration.ofSeconds(60));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            assertThat(thread.isAlive()).as("simulator finished").isFalse();
        }

        Audit.Result audit() throws SQLException {
            Audit audit = new Audit(city.deviceCount());
            sent.forEach(reading -> audit.expect((int) reading[0], reading[1]));
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                    var rows = statement.executeQuery("SELECT device, seq FROM reading "
                            + "UNION ALL SELECT device, seq FROM late_reading")) {
                while (rows.next()) {
                    audit.stored(rows.getInt(1), rows.getLong(2));
                }
            }
            return audit.result();
        }

        boolean clean() {
            try {
                return audit().clean();
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void close() {
            simulator.close();
        }
    }

    private long deliveries() {
        return number("SELECT coalesce(sum(deliveries), 0) FROM ingest_ledger");
    }

    /** Holds every writer at its insert, as a stuck disk or a long schema change would. */
    private Connection stall() throws SQLException {
        Connection connection = dataSource.getConnection();
        connection.setAutoCommit(false);
        connection.createStatement().execute("LOCK TABLE reading IN EXCLUSIVE MODE");
        return connection;
    }

    private static void release(Connection stall) throws SQLException {
        stall.rollback();
        stall.setAutoCommit(true);
        stall.close();
    }

    @Test
    void everyReadingTheBrokerAcceptedIsStoredExactlyOnceAndTheAuditNoticesIfNot() throws Exception {
        try (Town town = new Town(Duration.ofHours(3), true)) {
            town.finish();
            long published = town.counters().published();
            await("the last commit", () -> deliveries() == published);

            Audit.Result result = town.audit();
            assertThat(result.clean()).as(result.toString()).isTrue();
            assertThat(result.expected()).isGreaterThan(10_000);
            assertThat(number("SELECT sum(duplicate) FROM ingest_ledger"))
                    .isEqualTo(published - result.expected()).isPositive();

            closer.advance();
            assertThat(number("SELECT count(*) FROM usage_quarter")).isPositive();

            // Break it on purpose: one reading removed, one doubled. Exactly these two must be reported.
            execute("DELETE FROM reading WHERE (device, seq) = (SELECT device, seq FROM reading LIMIT 1)");
            Audit.Result broken = town.audit();
            assertThat(broken.missing()).isEqualTo(1);
            execute("INSERT INTO late_reading SELECT device, seq, ts, register, rate FROM reading LIMIT 1");
            broken = town.audit();
            assertThat(broken.missing()).isEqualTo(1);
            assertThat(broken.duplicated()).isEqualTo(1);
            assertThat(broken.unexpected()).isZero();
        }
    }

    @Test
    void aStalledDatabaseStopsTheGatewaysInsteadOfFillingMemoryOrLosing() throws Exception {
        long droppedBefore = stats.brokerDropped();
        Connection stall = stall();
        try (Town town = new Town(Duration.ofHours(2), true)) {
            long window = (long) CREDIT * city.gatewayCount();
            try {
                await("the windows to fill", () -> town.counters().published() >= window / 2);
                sleep(1_500);
                // Nothing committed, so nothing was confirmed: the gateways hold everything beyond their windows.
                assertThat(deliveries()).isZero();
                assertThat(town.counters().published()).isLessThanOrEqualTo(window);
                assertThat(town.counters().buffered()).isGreaterThan(window);
            } finally {
                release(stall);
            }
            town.finish();
            await("the backlog", () -> deliveries() == town.counters().published());
            assertThat(town.audit().clean()).isTrue();
            assertThat(stats.brokerDropped()).isEqualTo(droppedBefore);
        }
    }

    /** Ten minutes of the simulator's clock: thirty times longer than it once waited before forgetting its debt. */
    @Test
    void aLongStallNeverBuysFreshCredit() throws Exception {
        long window = (long) CREDIT * city.gatewayCount();
        Connection stall = stall();
        try (Town town = new Town(Duration.ofHours(2), true, 200)) {
            try {
                await("the windows to fill", () -> town.counters().published() >= window / 2);
                long until = System.nanoTime() + 3_000_000_000L;
                while (System.nanoTime() < until) {
                    assertThat(town.counters().outstanding()).isLessThanOrEqualTo(window);
                    assertThat(town.counters().published()).isLessThanOrEqualTo(window);
                    sleep(50);
                }
            } finally {
                release(stall);
            }
            town.finish();
            await("the backlog", () -> town.clean());
            assertThat(town.counters().writtenOff()).isZero();
        }
    }

    /** A machine whose clock went back would number its sessions below what the server has seen, and be ignored. */
    @Test
    void sessionsNeverGoBackwardsWithTheSystemClock() throws Exception {
        execute("INSERT INTO gateway_flow (gateway, session, upto, confirmed, above) "
                + "SELECT g, 4000000000000000, 0, 0, '{}' FROM generate_series(0, " + (city.gatewayCount() - 1) + ") g");
        flow.load();
        try (Town town = new Town(Duration.ofHours(2), true)) {
            town.finish();
            await("everything", () -> town.clean());
            assertThat(number("SELECT min(session) FROM gateway_flow WHERE confirmed > 0"))
                    .isGreaterThan(4_000_000_000_000_000L);
        }
    }

    /**
     * Until the server answers, a new run does not know where the town stands: what it says then must not replace,
     * for whoever connects later, how far an earlier run had got.
     */
    @Test
    void aStartingSimulatorLeavesTheRetainedClockAlone() throws Exception {
        Mqtt5AsyncClient outside = broker("outside-clock");
        outside.connect().join();
        ingest.stop();
        try {
            long later = 4_000_000_000_000L;
            publish(outside, Topics.SIM_STATS,
                    new SimCounters(0, 0, 0, 0, 0, 0, 0, 0, later, 180, true, true, 1).encode(), true);
            publish(outside, Topics.FLOW, new byte[0], true);
            try (Town town = new Town(Duration.ofHours(1), true)) {
                sleep(1_000);
                AtomicLong retained = new AtomicLong();
                Mqtt5AsyncClient reader = broker("reads-clock");
                reader.connect().join();
                reader.subscribeWith().topicFilter(Topics.SIM_STATS).qos(MqttQos.AT_MOST_ONCE).callback(m -> {
                    if (m.isRetain()) {
                        retained.set(SimCounters.decode(m.getPayloadAsBytes()).simMillis());
                    }
                }).send().join();
                await("the retained figures", () -> retained.get() != 0);
                reader.disconnect().join();
                assertThat(retained.get()).isEqualTo(later);
                town.simulator.close();
            }
        } finally {
            publish(outside, Topics.SIM_STATS, new byte[0], true);
            outside.disconnect().join();
            ingest.start();
        }
    }

    /** The only way to get the window back without the server: saying that what is in it is gone. */
    @Test
    void aWriteOffReopensTheWindow() throws Exception {
        long window = (long) CREDIT * city.gatewayCount();
        Connection stall = stall();
        try (Town town = new Town(Duration.ofHours(2), true)) {
            try {
                await("the windows to fill", () -> town.counters().outstanding() >= window / 2);
                sleep(500);
                long before = town.counters().published();
                flow.writeOff();
                await("more to be sent", () -> town.counters().published() > before);
                for (int step = 0; step < 20; step++) {
                    assertThat(town.counters().outstanding()).isBetween(0L, window);
                    sleep(50);
                }
                assertThat(town.counters().writtenOff()).isPositive();
            } finally {
                release(stall);
            }
            town.finish();
            // What was written off had only been delayed: it is stored all the same, and nothing twice.
            await("the backlog", () -> town.clean());
        }
    }

    @Test
    void anOrderlyRestartDuringAStallLosesNothingAndGrantsNoFreshCredit() throws Exception {
        Connection stall = stall();
        boolean stalled = true;
        try (Town town = new Town(Duration.ofHours(1), true)) {
            await("messages in flight", () -> town.counters().published() > 500);
            // An orderly stop: writers may still commit and acknowledge as the stall ends. The cut without goodbye
            // is FaultTest's.
            Thread stopping = Thread.ofPlatform().start(ingest::stop);
            sleep(300);
            release(stall);
            stalled = false;
            stopping.join();
            long window = (long) CREDIT * city.gatewayCount();
            ingest.start();
            // What was outstanding before the restart still is: the new process grants nothing afresh.
            assertThat(town.counters().outstanding()).isLessThanOrEqualTo(window);
            town.finish();
            await("redelivery", () -> {
                try {
                    return town.audit().clean();
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            assertThat(town.audit().expected()).isGreaterThan(3_000);
        } finally {
            if (stalled) {
                release(stall);
            }
        }
    }

    @Test
    void withoutCreditTheBrokerDiscardsAndTheBooksSayHowMuch() throws Exception {
        long droppedBefore = stats.brokerDropped();
        Connection stall = stall();
        try (Town town = new Town(Duration.ofHours(4), false)) {
            try {
                town.finish();
                assertThat(town.counters().published()).isGreaterThan(4 * BROKER_QUEUE);
            } finally {
                release(stall);
            }
            long published = town.counters().published();
            // The broker tells nobody who published; only its own counter and the ledger show the loss.
            await("books to close", () -> deliveries() + stats.brokerDropped() - droppedBefore == published);
            Audit.Result result = town.audit();
            assertThat(result.missing()).isPositive().isLessThanOrEqualTo(stats.brokerDropped() - droppedBefore);
            assertThat(result.duplicated()).isZero();
        }
    }
}
