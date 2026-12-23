package dev.karadurmus.metergrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;

import dev.karadurmus.metergrid.ingest.Delivery;
import dev.karadurmus.metergrid.ingest.FlowLedger;
import dev.karadurmus.metergrid.ingest.MqttIngest;
import dev.karadurmus.metergrid.ingest.ReadingStore;
import dev.karadurmus.metergrid.reading.Publication;
import dev.karadurmus.metergrid.reading.Reading;
import dev.karadurmus.metergrid.reading.ReadingCodec;
import dev.karadurmus.metergrid.reading.SimCounters;
import dev.karadurmus.metergrid.reading.Topics;
import dev.karadurmus.metergrid.window.RollupStore;

/** What credit is granted against, and what gets in at all. */
class FlowTest extends IntegrationTest {

    private static final long NOW = 1_777_593_600_000L;

    @Autowired
    private ReadingStore store;
    @Autowired
    private FlowLedger flow;
    @Autowired
    private MqttIngest ingest;
    @Autowired
    private RollupStore rollups;

    @BeforeEach
    void forgetTheConfirmations() throws Exception {
        flow.load();
    }

    private Delivery delivery(int gateway, long session, long pid) {
        Reading reading = new Reading(1, pid, NOW, NOW, pid, 1, 0, 0);
        return new Delivery(gateway, new Delivery.Accepted(reading), session, pid, () -> {
        });
    }

    private List<Delivery> publications(long session, long from, long to) {
        List<Delivery> batch = new ArrayList<>();
        for (long pid = from; pid <= to; pid++) {
            batch.add(delivery(0, session, pid));
        }
        return batch;
    }

    /** Committed, then the process dies before acknowledging: the broker delivers the same batch again. */
    @Test
    void aRedeliveryConfirmsNothingTwiceEvenAfterARestart() throws Exception {
        store.write(0, publications(1, 1, 50));
        assertThat(flow.confirmed()[0]).isEqualTo(50);

        flow.load(); // a new process knows only what the database says
        assertThat(flow.confirmed()[0]).isEqualTo(50);
        store.write(0, publications(1, 1, 50));
        assertThat(flow.confirmed()[0]).isEqualTo(50);
        store.write(0, publications(1, 41, 60));
        assertThat(flow.confirmed()[0]).isEqualTo(60);
    }

    @Test
    void countsPublicationsAboveAGapOnceAndALaterRunFromTheStart() throws Exception {
        store.write(0, publications(1, 5, 8));
        store.write(0, publications(1, 7, 8));
        assertThat(flow.confirmed()[0]).isEqualTo(4);
        store.write(0, publications(1, 1, 4));
        assertThat(flow.confirmed()[0]).isEqualTo(8);

        store.write(0, publications(2, 1, 3));
        assertThat(flow.sessions()[0]).isEqualTo(2);
        assertThat(flow.confirmed()[0]).isEqualTo(3);
        // Stragglers of the earlier run are stored, but count for nobody.
        store.write(0, publications(1, 9, 20));
        assertThat(flow.confirmed()[0]).isEqualTo(3);
    }

    @Test
    void aBatchThatIsRolledBackConfirmsNothing() throws Exception {
        execute("ALTER TABLE ingest_ledger ADD CONSTRAINT boom CHECK (deliveries < 0) NOT VALID");
        try {
            store.write(0, publications(1, 1, 10));
        } catch (java.sql.SQLException expected) {
            // the point of the constraint
        } finally {
            execute("ALTER TABLE ingest_ledger DROP CONSTRAINT boom");
        }
        assertThat(flow.confirmed()[0]).isZero();
    }

    @Test
    void refusesWhatDoesNotFitTheTopicOrTheSimulationClock() throws Exception {
        Mqtt5AsyncClient rogue = broker("rogue");
        rogue.connect().join();
        try {
            publish(rogue, Topics.SIM_STATS,
                    new SimCounters(0, 0, 0, 0, 0, 0, 0, 0, NOW, 180, true, true, 1).encode(), true);
            await("the consumers", ingest::consuming);
            int device = city.buildings().getFirst().firstDevice();
            int gateway = city.gatewayOf(device);
            Reading good = new Reading(device, 1, NOW, NOW, 1, 1, 0, 0);
            Reading future = new Reading(device, 2, NOW + 86_400_000L * 365, NOW + 86_400_000L * 365, 1, 1, 0, 0);
            send(rogue, Topics.READINGS + "nonsense", good);
            send(rogue, Topics.READINGS + city.gatewayCount(), good);
            send(rogue, Topics.READINGS + (gateway + 1) % city.gatewayCount(), good);
            send(rogue, Topics.READINGS + gateway, future);
            send(rogue, Topics.READINGS + gateway, good);
            await("five deliveries", () -> number("SELECT coalesce(sum(deliveries), 0) FROM ingest_ledger") == 5);

            assertThat(number("SELECT sum(rejected) FROM ingest_ledger")).isEqualTo(4);
            assertThat(number("SELECT count(*) FROM reading")).isEqualTo(1);
            assertThat(number("SELECT count(*) FROM rejected WHERE reason = 'no such gateway'")).isEqualTo(2);
            assertThat(number("SELECT count(*) FROM rejected WHERE reason = 'meter of another gateway'")).isOne();
            assertThat(number("SELECT count(*) FROM rejected WHERE reason = 'ahead of the simulation clock'")).isOne();
        } finally {
            rogue.disconnect().join();
        }
    }

    /** Anyone can send rubbish. It must not move a gateway on to another run, or its credit never returns. */
    @Test
    void aRefusedMessageChangesNeitherTheSessionNorTheCredit() throws Exception {
        store.write(0, publications(10, 1, 5));
        store.write(0, List.of(new Delivery(0, new Delivery.Refused("malformed", "x"), 9_999, 1, () -> {
        }), new Delivery(1, new Delivery.Refused("malformed", "x"), 9_999, 1, () -> {
        })));

        assertThat(flow.sessions()[0]).isEqualTo(10);
        assertThat(flow.confirmed()[0]).isEqualTo(5);
        assertThat(flow.sessions()[1]).isZero();
        assertThat(flow.confirmed()[1]).isZero();
    }

    /** Refused for its age, inside the transaction: it is refused for the flow ledger too. */
    @Test
    void aReadingRefusedForItsAgeMovesNoSession() throws Exception {
        store.write(0, publications(10, 1, 5));
        rollups.close(NOW);
        Reading expired = new Reading(1, 99, NOW - 500L * 86_400_000, NOW - 500L * 86_400_000, 1, 1, 0, 0);
        store.write(0, List.of(new Delivery(0, new Delivery.Accepted(expired), 99, 1, () -> {
        })));

        assertThat(number("SELECT sum(rejected) FROM ingest_ledger")).isOne();
        assertThat(flow.sessions()[0]).isEqualTo(10);
        assertThat(flow.confirmed()[0]).isEqualTo(5);
    }

    /**
     * A restarted simulator announces the start of the town, long before what is queued. The server's own barrier says
     * how late it already was.
     */
    @Test
    void theStoredBarrierIsTheEarliestTheClockCanBe() throws Exception {
        Mqtt5AsyncClient rogue = broker("rogue");
        rogue.connect().join();
        try {
            publish(rogue, Topics.SIM_STATS, new byte[0], true);
            ingest.stop();
            rollups.close(NOW);
            int device = city.buildings().getFirst().firstDevice();
            send(rogue, Topics.READINGS + city.gatewayOf(device),
                    new Reading(device, 1, NOW + 3_600_000, NOW + 3_600_000, 1, 1, 0, 0));
            ingest.start();
            publish(rogue, Topics.SIM_STATS,
                    new SimCounters(0, 0, 0, 0, 0, 0, 0, 0, NOW - 36_000_000, 180, true, true, 2).encode(), false);
            await("the backlog", () -> number("SELECT coalesce(sum(deliveries), 0) FROM ingest_ledger") >= 1);
            assertThat(number("SELECT sum(rejected) FROM ingest_ledger")).isZero();
        } finally {
            rogue.disconnect().join();
        }
    }

    /** A new server knows no simulation time. What waits at the broker stays there until it does. */
    @Test
    void admitsNothingBeforeItKnowsTheSimulationClockAndKeepsTheBacklogMeanwhile() throws Exception {
        Mqtt5AsyncClient rogue = broker("rogue");
        rogue.connect().join();
        try {
            publish(rogue, Topics.SIM_STATS, new byte[0], true);
            ingest.stop();
            int device = city.buildings().getFirst().firstDevice();
            send(rogue, Topics.READINGS + city.gatewayOf(device),
                    new Reading(device, 1, NOW, NOW, 1, 1, 0, 0));
            ingest.start();
            sleep(1_000);
            assertThat(ingest.consuming()).isFalse();
            assertThat(number("SELECT coalesce(sum(deliveries), 0) FROM ingest_ledger")).isZero();

            publish(rogue, Topics.SIM_STATS,
                    new SimCounters(0, 0, 0, 0, 0, 0, 0, 0, NOW, 180, true, true, 1).encode(), true);
            await("the backlog", () -> number("SELECT count(*) FROM reading") == 1);
            assertThat(number("SELECT sum(rejected) FROM ingest_ledger")).isZero();
        } finally {
            rogue.disconnect().join();
        }
    }

    private static void send(Mqtt5AsyncClient client, String topic, Reading reading) {
        publish(client, topic, ReadingCodec.encode(new Publication(reading, 0, 0)), false);
    }
}
