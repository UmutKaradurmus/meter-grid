package dev.karadurmus.metergrid.ingest;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.lifecycle.Mqtt5ClientConnectedContext;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;

import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.config.GridProperties;
import dev.karadurmus.metergrid.config.ServerProperties;
import dev.karadurmus.metergrid.reading.Flow;
import dev.karadurmus.metergrid.reading.InvalidReadingException;
import dev.karadurmus.metergrid.reading.Reading;
import dev.karadurmus.metergrid.reading.Publication;
import dev.karadurmus.metergrid.reading.ReadingCodec;
import dev.karadurmus.metergrid.reading.SimCounters;
import dev.karadurmus.metergrid.reading.Topics;
import dev.karadurmus.metergrid.storage.RegistryLoader;
import dev.karadurmus.metergrid.window.RollupStore;
import dev.karadurmus.metergrid.window.Watermarks;

/**
 * From the broker to the database.
 *
 * <p>Back-pressure is one chain: a message is acknowledged only after its transaction committed; the broker sends a
 * consumer at most {@code receiveMaximum} unacknowledged messages, so the queue here can never hold more than
 * {@code consumers * receiveMaximum}; what the broker holds back is in turn bounded by the credit each gateway gets
 * from {@link Flow} messages. A database that is slow or down therefore stops the gateways instead of filling memory.
 *
 * <p>Each writer has its own queue and a gateway, with all its meters, always goes to the same one. A repeat sent right
 * after its original would otherwise often land in another writer's transaction, which then waits on the unique key
 * until the first commits; and one writer per gateway keeps the confirmations of a gateway free of locks.
 *
 * <p>The broker is not authenticated, which is why every port is bound to the loopback interface. What a publisher says
 * is still checked: the topic must name a gateway, the meter must belong to it, and its time may not run ahead of the
 * simulation clock. Until it has heard that clock it takes nothing: the consumers connect only then, and what waits at
 * the broker stays there.
 *
 * <p>Every time a consumer connects, automatic reconnects included, the broker says whether it still has that
 * consumer's session. If it does not although the consumer had subscribed before, whatever was queued for it is gone,
 * and the gateways are told to write off what they have outstanding.
 */
@Component
@Profile("!sim")
public class MqttIngest implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(MqttIngest.class);

    private final City city;
    private final DataSource dataSource;
    private final GridProperties grid;
    private final ServerProperties properties;
    private final ReadingStore store;
    private final IngestStats stats;
    private final Watermarks watermarks;
    private final RollupStore rollups;
    private final ReadingCodec codec;
    /** One per writer. */
    private final List<BlockingQueue<Delivery>> queues = new ArrayList<>();
    private final FlowLedger flow;
    /** The latest simulation clock heard, 0 before the first. */
    private final AtomicLong clock = new AtomicLong();
    /** The simulator run heard last, echoed back to it. */
    private volatile long run;
    private final List<Mqtt5AsyncClient> consumers = new CopyOnWriteArrayList<>();
    private Mqtt5AsyncClient control;
    private ExecutorService writers;
    /** Connecting and everything that follows a connect, in order and off the client's own threads. */
    private ScheduledExecutorService sessions;
    private final AtomicBoolean connecting = new AtomicBoolean();
    private final Set<Integer> subscribed = ConcurrentHashMap.newKeySet();
    /**
     * For each consumer the number of losses counted when it last went away. If another has been counted since, its own
     * lost session is part of that one: a broker that loses everything is one loss, not one per consumer.
     */
    private final Map<Integer, Long> lossesWhenGone = new ConcurrentHashMap<>();
    private long lossesAtStart;
    private volatile boolean running;
    private volatile Runnable afterCommit = () -> {
    };
    private volatile long closedUntil;

    public MqttIngest(City city, DataSource dataSource, GridProperties grid, ServerProperties properties,
            ReadingStore store, IngestStats stats, Watermarks watermarks, RollupStore rollups, FlowLedger flow) {
        this.flow = flow;
        this.city = city;
        this.dataSource = dataSource;
        this.grid = grid;
        this.properties = properties;
        this.store = store;
        this.stats = stats;
        this.watermarks = watermarks;
        this.rollups = rollups;
        this.codec = new ReadingCodec(city.deviceCount(), properties.maxClockSkew().toMillis());
        for (int i = 0; i < properties.writers(); i++) {
            // Room for everything the broker may have outstanding, should it all belong to one writer.
            queues.add(new LinkedBlockingQueue<>(properties.consumers() * properties.receiveMaximum()));
        }
    }

    @Override
    public void start() {
        try {
            RegistryLoader.load(dataSource, city);
            flow.load();
            lossesAtStart = flow.losses();
            lossesWhenGone.clear();
            // The clock cannot be earlier than what has been closed, whatever a restarting simulator announces.
            Long closed = rollups.state().closedUntil();
            if (closed != null) {
                clock.accumulateAndGet(closed, Math::max);
            }
        } catch (Exception e) {
            throw new IllegalStateException("could not load the meter registry", e);
        }
        running = true;
        writers = Executors.newFixedThreadPool(properties.writers(),
                Thread.ofPlatform().name("writer-", 0).factory());
        for (int i = 0; i < properties.writers(); i++) {
            int writer = i;
            writers.execute(() -> write(writer));
        }
        sessions = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("sessions").factory());
        control = connect("control", 100);
        control.subscribeWith().topicFilter(Topics.SIM_STATS).qos(MqttQos.AT_MOST_ONCE)
                .callback(this::simulator).send();
        control.subscribeWith().topicFilter(Topics.BROKER_DROPPED).qos(MqttQos.AT_MOST_ONCE)
                .callback(m -> stats.brokerDropped(Long.parseLong(text(m).strip()))).send();
        log.info("waiting for the simulation clock; then {} consumers, at most {} messages in memory, {} writers",
                properties.consumers(), properties.consumers() * properties.receiveMaximum(), properties.writers());
    }

    /** The simulator's figures, retained at the broker, so a restarted server hears them at once. */
    private void simulator(Mqtt5Publish message) {
        if (message.getPayloadAsBytes().length == 0) {
            return;
        }
        SimCounters counters = SimCounters.decode(message.getPayloadAsBytes());
        clock.accumulateAndGet(counters.simMillis(), Math::max);
        run = counters.run();
        if (connecting.compareAndSet(false, true)) {
            sessions.execute(() -> {
                for (int i = 0; i < properties.consumers(); i++) {
                    consumers.add(consumer(i));
                }
            });
        }
    }

    /** Whether every consumer has its subscription, so that nothing published now would find no taker. */
    public boolean consuming() {
        return subscribed.size() == properties.consumers();
    }

    private Mqtt5AsyncClient consumer(int index) {
        AtomicReference<Mqtt5AsyncClient> self = new AtomicReference<>();
        Mqtt5AsyncClient client = MqttClient.builder().useMqttVersion5()
                .identifier("meter-grid-ingest-" + index)
                .serverHost(grid.mqtt().host()).serverPort(grid.mqtt().port())
                .automaticReconnectWithDefaultConfig()
                // No leave to publish is given while a consumer is away: after a broker restart it may have no
                // subscription yet.
                .addDisconnectedListener(context -> {
                    if (subscribed.remove(index)) {
                        lossesWhenGone.put(index, flow.losses());
                    }
                })
                .addConnectedListener(context -> {
                    boolean present = ((Mqtt5ClientConnectedContext) context).getConnAck().isSessionPresent();
                    sessions.execute(() -> connected(self.get(), index, present));
                })
                .buildAsync();
        self.set(client);
        // Registered before connecting: a resumed session redelivers immediately.
        client.publishes(MqttGlobalPublishFilter.ALL, this::receive, true);
        client.connectWith().cleanStart(false).sessionExpiryInterval(3600)
                .restrictions().receiveMaximum(properties.receiveMaximum()).applyRestrictions()
                .send().join();
        return client;
    }

    /** On every connect: a broker that lost the session has lost the subscription and the queue with it. */
    private void connected(Mqtt5AsyncClient client, int index, boolean sessionPresent) {
        if (!running) {
            return;
        }
        try {
            if (!sessionPresent && flow.consumerKnown(index)
                    && lossesWhenGone.getOrDefault(index, lossesAtStart) == flow.losses()) {
                flow.writeOff();
                log.warn("the broker no longer has a session of the server: outstanding publications written off");
            }
            client.subscribeWith().topicFilter(Topics.SHARED_READINGS).qos(MqttQos.AT_LEAST_ONCE).send().join();
            flow.consumerSubscribed(index);
            subscribed.add(index);
        } catch (java.sql.SQLException | RuntimeException e) {
            log.warn("consumer {} not ready, trying again: {}", index, e.getMessage());
            sessions.schedule(() -> connected(client, index, sessionPresent), 1, TimeUnit.SECONDS);
        }
    }

    private Mqtt5AsyncClient connect(String name, int receiveMaximum) {
        Mqtt5AsyncClient client = MqttClient.builder().useMqttVersion5()
                .identifier("meter-grid-" + name)
                .serverHost(grid.mqtt().host()).serverPort(grid.mqtt().port())
                .automaticReconnectWithDefaultConfig()
                .buildAsync();
        client.connectWith().restrictions().receiveMaximum(receiveMaximum).applyRestrictions().send().join();
        return client;
    }

    private static String text(Mqtt5Publish message) {
        return new String(message.getPayloadAsBytes(), StandardCharsets.UTF_8);
    }

    private void receive(Mqtt5Publish message) {
        int gateway = gateway(message.getTopic().toString());
        byte[] payload = message.getPayloadAsBytes();
        Delivery.Content content;
        long session = 0;
        long pid = 0;
        try {
            Publication publication = codec.decode(payload);
            session = publication.session();
            pid = publication.pid();
            Reading reading = publication.reading();
            String refused = refusal(gateway, reading);
            content = refused == null ? new Delivery.Accepted(reading) : refused(refused, payload);
        } catch (InvalidReadingException e) {
            session = e.session();
            pid = e.pid();
            content = refused(e.getMessage(), payload);
        }
        try {
            queues.get(Math.max(0, gateway) % queues.size())
                    .put(new Delivery(gateway, content, session, pid, message::acknowledge));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String refusal(int gateway, Reading reading) {
        if (gateway < 0) {
            return "no such gateway";
        }
        if (city.gatewayOf(reading.device()) != gateway) {
            return "meter of another gateway";
        }
        if (Math.max(reading.eventMillis(), reading.gatewayMillis())
                > clock.get() + properties.clockMargin().toMillis()) {
            return "ahead of the simulation clock";
        }
        return null;
    }

    private static Delivery.Refused refused(String reason, byte[] payload) {
        String sample = new String(payload, 0, Math.min(payload.length, 160), StandardCharsets.US_ASCII);
        return new Delivery.Refused(reason, sample.replaceAll("[^\\x20-\\x7e]", "?"));
    }

    /** The gateway the topic names, or -1. */
    private int gateway(String topic) {
        try {
            int gateway = Integer.parseInt(topic.substring(Topics.READINGS.length()));
            return gateway >= 0 && gateway < city.gatewayCount() ? gateway : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void write(int writer) {
        List<Delivery> batch = new ArrayList<>(properties.batchSize());
        while (running) {
            try {
                if (!fill(queues.get(writer), batch)) {
                    continue;
                }
                if (commit(writer, batch)) {
                    stats.committed(batch, System.currentTimeMillis());
                    afterCommit.run();
                    for (Delivery delivery : batch) {
                        delivery.acknowledge().run();
                        if (delivery.content() instanceof Delivery.Accepted(Reading reading)) {
                            watermarks.observe(delivery.gateway(), reading.eventMillis());
                        }
                    }
                }
                batch.clear();
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Waits for the first message, then collects what follows within the linger time. */
    private boolean fill(BlockingQueue<Delivery> queue, List<Delivery> batch) throws InterruptedException {
        Delivery first = queue.poll(100, TimeUnit.MILLISECONDS);
        if (first == null) {
            return false;
        }
        batch.add(first);
        long deadline = System.nanoTime() + properties.linger().toNanos();
        while (batch.size() < properties.batchSize()) {
            queue.drainTo(batch, properties.batchSize() - batch.size());
            long left = deadline - System.nanoTime();
            if (batch.size() >= properties.batchSize() || left <= 0) {
                break;
            }
            Delivery next = queue.poll(left, TimeUnit.NANOSECONDS);
            if (next != null) {
                batch.add(next);
            }
        }
        return true;
    }

    /**
     * Retries until the batch is committed. Nothing is acknowledged meanwhile, so the pressure travels upstream. A
     * batch with a row the database will never take is committed message by message, and that row set aside as
     * rejected.
     */
    private boolean commit(int writer, List<Delivery> batch) throws InterruptedException {
        long backoff = 100;
        while (running) {
            try {
                List<Delivery> effective = store.write(writer, batch).effective();
                batch.clear();
                batch.addAll(effective);
                return true;
            } catch (Exception e) {
                stats.batchFailed();
                if (badData(e)) {
                    if (batch.size() > 1) {
                        return commitOneByOne(writer, batch);
                    }
                    if (batch.getFirst().content() instanceof Delivery.Accepted(Reading reading)) {
                        log.warn("reading {}/{} cannot be stored: {}", reading.device(), reading.seq(), e.getMessage());
                        batch.set(0, batch.getFirst().refused("cannot be stored",
                                reading.device() + "/" + reading.seq()));
                        continue;
                    }
                }
                log.warn("batch of {} not committed, retrying in {} ms: {}", batch.size(), backoff, e.getMessage());
                Thread.sleep(backoff);
                backoff = Math.min(5_000, backoff * 2);
            }
        }
        return false;
    }

    private boolean commitOneByOne(int writer, List<Delivery> batch) throws InterruptedException {
        for (int i = 0; i < batch.size(); i++) {
            List<Delivery> one = new ArrayList<>(List.of(batch.get(i)));
            if (!commit(writer, one)) {
                return false;
            }
            batch.set(i, one.getFirst());
        }
        return true;
    }

    /** SQL states of classes 22 and 23, a bad value and a broken constraint: the same row will fail again. */
    private static boolean badData(Exception e) {
        return e instanceof java.sql.SQLException sql && sql.getSQLState() != null
                && (sql.getSQLState().startsWith("22") || sql.getSQLState().startsWith("23"));
    }

    @Scheduled(fixedDelay = 500)
    void refreshBarrier() throws java.sql.SQLException {
        if (running) {
            Long closed = rollups.state().closedUntil();
            closedUntil = closed == null ? 0 : closed;
        }
    }

    @Scheduled(fixedDelay = 100)
    void grantCredit() {
        // No flow before the subscriptions: a gateway takes it as leave to publish.
        if (running && consuming() && control.getState().isConnected()) {
            control.publishWith().topic(Topics.FLOW)
                    .payload(new Flow(closedUntil, clock.get(), run, flow.losses(), flow.sessions(), flow.confirmed()).encode())
                    .qos(MqttQos.AT_MOST_ONCE).retain(true).send();
        }
    }

    /** Messages still queued are not acknowledged, so the broker delivers them again to the next run. */
    @Override
    public void stop() {
        running = false;
        writers.shutdown();
        try {
            if (!writers.awaitTermination(10, TimeUnit.SECONDS)) {
                writers.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        sessions.shutdown();
        try {
            sessions.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        consumers.forEach(client -> client.disconnect().exceptionally(e -> null).join());
        consumers.clear();
        subscribed.clear();
        control.disconnect().exceptionally(e -> null).join();
        queues.forEach(BlockingQueue::clear);
        // As in a new process: nothing is known about the simulation until it says so again.
        clock.set(0);
        connecting.set(false);
    }

    /** For tests: what happens between a commit and its acknowledgements. */
    public void afterCommit(Runnable hook) {
        this.afterCommit = hook;
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
