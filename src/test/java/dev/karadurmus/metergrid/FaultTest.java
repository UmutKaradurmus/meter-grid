package dev.karadurmus.metergrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;

import dev.karadurmus.metergrid.ingest.FlowLedger;
import dev.karadurmus.metergrid.ingest.MqttIngest;
import dev.karadurmus.metergrid.reading.Publication;
import dev.karadurmus.metergrid.reading.Reading;
import dev.karadurmus.metergrid.reading.ReadingCodec;
import dev.karadurmus.metergrid.reading.SimCounters;
import dev.karadurmus.metergrid.reading.Topics;

/** The wire is cut at chosen points: after a commit, and while the broker forgets a consumer. */
class FaultTest extends IntegrationTest {

    private static final long NOW = 1_777_593_600_000L;

    @Autowired
    private MqttIngest ingest;
    @Autowired
    private FlowLedger flow;

    private Mqtt5AsyncClient outside;

    @BeforeEach
    void connect() throws SQLException {
        flow.load();
        outside = broker("outside");
        outside.connect().join();
        publish(outside, Topics.SIM_STATS,
                new SimCounters(0, 0, 0, 0, 0, 0, 0, 0, NOW, 180, true, true, 1).encode(), true);
        await("the consumers", ingest::consuming);
    }

    @AfterEach
    void restore() {
        ingest.afterCommit(() -> {
        });
        PROXY.block(false);
        outside.disconnect().join();
    }

    private void send(int device, long seq) {
        publish(outside, Topics.READINGS + city.gatewayOf(device), ReadingCodec.encode(
                new Publication(new Reading(device, seq, NOW, NOW, 1, 1, 0, 0), 7, 1)), false);
    }

    /** A row the database will never take must not hold up its batch, and everything behind it, for ever. */
    @Test
    void oneRowTheDatabaseRejectsDoesNotStopTheRest() throws Exception {
        execute("ALTER TABLE reading ADD CONSTRAINT boom CHECK (register <> 666) NOT VALID");
        try {
            int device = city.buildings().getFirst().firstDevice();
            publish(outside, Topics.READINGS + city.gatewayOf(device), ReadingCodec.encode(
                    new Publication(new Reading(device, 2, NOW, NOW, 666, 1, 0, 0), 7, 2)), false);
            send(device, 3);
            await("both deliveries", () -> number("SELECT coalesce(sum(deliveries), 0) FROM ingest_ledger") == 2);
            assertThat(number("SELECT sum(stored) FROM ingest_ledger")).isOne();
            assertThat(number("SELECT count(*) FROM rejected WHERE reason = 'cannot be stored'")).isOne();
        } finally {
            execute("ALTER TABLE reading DROP CONSTRAINT boom");
        }
    }

    /** Committed, the acknowledgement never sent: the broker delivers again, and nothing happens twice. */
    @Test
    void aCutBetweenCommitAndAcknowledgementStoresOnceAndConfirmsOnce() {
        int device = city.buildings().getFirst().firstDevice();
        AtomicBoolean once = new AtomicBoolean();
        ingest.afterCommit(() -> {
            if (once.compareAndSet(false, true)) {
                PROXY.cut();
                sleep(300);
            }
        });
        send(device, 1);

        await("the redelivery", () -> number("SELECT coalesce(sum(deliveries), 0) FROM ingest_ledger") == 2);
        assertThat(number("SELECT count(*) FROM reading")).isOne();
        assertThat(number("SELECT sum(duplicate) FROM ingest_ledger")).isOne();
        assertThat(flow.confirmed()[city.gatewayOf(device)]).isOne();
    }

    /** A first start against an empty broker finds no session, and nothing was lost. */
    @Test
    void aConsumerThatNeverSubscribedHasNothingToHaveLost() throws Exception {
        long before = flow.losses();
        ingest.stop();
        execute("DELETE FROM consumer_session");
        for (int i = 0; i < 2; i++) {
            Mqtt5AsyncClient wipe = broker("meter-grid-ingest-" + i);
            wipe.connectWith().cleanStart(true).send().join();
            wipe.disconnect().join();
        }
        ingest.start();
        await("the consumers", ingest::consuming);

        assertThat(flow.losses()).isEqualTo(before);
        assertThat(number("SELECT count(*) FROM consumer_session")).isEqualTo(2);
    }

    private void lose(int consumer) {
        String client = "meter-grid-ingest-" + consumer;
        PROXY.block(client);
        PROXY.cut(client);
        sleep(500);
        Mqtt5AsyncClient impostor = broker(client);
        impostor.connectWith().cleanStart(true).send().join();
        impostor.disconnect().join();
        PROXY.block(false);
    }

    /** One loss must not make the server forget that the others had sessions to lose. */
    @Test
    void eachConsumersLossIsNoticedAlsoAfterAnothers() {
        long before = flow.losses();
        lose(1);
        await("the first loss", () -> flow.losses() == before + 1);
        await("the consumers", ingest::consuming);

        lose(0);
        await("the second loss", () -> flow.losses() == before + 2);
    }

    /** A broker going away while the consumers first connect must not leave the server without them for good. */
    @Test
    void consumersThatCannotConnectAtFirstAreTriedAgain() {
        publish(outside, Topics.SIM_STATS, new byte[0], true);
        ingest.stop();
        ingest.start();
        PROXY.block("meter-grid-ingest-");
        publish(outside, Topics.SIM_STATS,
                new SimCounters(0, 0, 0, 0, 0, 0, 0, 0, NOW, 180, true, true, 1).encode(), false);
        sleep(1_500);
        assertThat(ingest.consuming()).isFalse();
        PROXY.block(false);

        await("the consumers", ingest::consuming);
    }

    /**
     * The broker forgets one consumer, not the first one, before anything was ever confirmed, and the client library
     * reconnects on its own. What waited for that consumer is gone, and the gateways have to be told.
     */
    @Test
    void aSessionLostDuringAnAutomaticReconnectIsReportedAsALoss() {
        long before = flow.losses();
        PROXY.block(true);
        PROXY.cut();
        sleep(500);
        Mqtt5AsyncClient impostor = broker("meter-grid-ingest-1");
        impostor.connectWith().cleanStart(true).send().join();
        impostor.disconnect().join();
        PROXY.block(false);

        await("the loss", () -> flow.losses() == before + 1);
        sleep(1_000);
        assertThat(flow.losses()).isEqualTo(before + 1);
    }
}
