package dev.karadurmus.metergrid.sim;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;
import java.util.function.ObjLongConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;

import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.config.GridProperties;
import dev.karadurmus.metergrid.evaluation.Fault;
import dev.karadurmus.metergrid.reading.Flow;
import dev.karadurmus.metergrid.reading.Publication;
import dev.karadurmus.metergrid.reading.Reading;
import dev.karadurmus.metergrid.reading.ReadingCodec;
import dev.karadurmus.metergrid.reading.SimCounters;
import dev.karadurmus.metergrid.reading.Topics;

/**
 * Plays the town against a running server: meters report by simulated time, gateways forward over a few MQTT
 * connections. One thread owns all state; the MQTT callbacks only hand it messages.
 *
 * <p>A gateway's credit comes back only when the server says a publication is committed, or says that messages are gone
 * for good. There is no timeout: however long the server is away, what a gateway has outstanding stays outstanding.
 * That holds for one run of the simulator: what a gateway has outstanding is not stored, so a restarted one begins
 * with a full window beside whatever its predecessor left at the broker.
 */
public final class Simulator implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(Simulator.class);
    /** Publishes awaiting the broker's acknowledgement, per connection. */
    private static final int IN_FLIGHT = 4_000;

    private final City city;
    private final SimProperties properties;
    private final long intervalMillis;
    private final long startMillis;
    private final FaultPlan faults;
    private final Fleet fleet;
    private final Gateway[] gateways;
    private final List<Mqtt5AsyncClient> connections = new ArrayList<>();
    private final int[] inFlight;
    private final PriorityQueue<Emission> pending = new PriorityQueue<>(
            (a, b) -> Long.compare(a.reading().gatewayMillis(), b.reading().gatewayMillis()));
    private final Queue<Sent> acknowledged = new ConcurrentLinkedQueue<>();
    private final AtomicReference<Flow> flow = new AtomicReference<>();
    private final AtomicReference<String> control = new AtomicReference<>();

    private long endMillis = Long.MAX_VALUE;
    private ObjLongConsumer<Integer> journal = (device, seq) -> {
    };
    private ObjLongConsumer<Integer> shedJournal = (device, seq) -> {
    };
    private final long run = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
    private long losses = -1;
    /** Set once the server has answered: only from then on are this run's figures left at the broker for later. */
    private boolean answered;
    private double speed;
    private boolean credit = true;
    private boolean producing = true;
    private volatile boolean closed;
    private long simMillis;
    private long nextInterval;
    private long produced;
    private long published;
    private long repeats;
    private long shed;
    private long radioLost;
    private volatile SimCounters counters;
    private LongSupplier clock = System::nanoTime;

    private record Sent(int connection, Emission emission, boolean accepted) {
    }

    public Simulator(City city, GridProperties grid, SimProperties properties) {
        this.city = city;
        this.properties = properties;
        this.intervalMillis = grid.interval().toMillis();
        this.startMillis = properties.start().toEpochMilli();
        long faultsFrom = startMillis + properties.faultsAfter().toMillis();
        this.faults = new FaultPlan(properties.seed(), city, faultsFrom, faultsFrom + 24 * 3_600_000L,
                properties.faults());
        this.fleet = new Fleet(properties.seed(), city, faults, startMillis, intervalMillis);
        this.speed = properties.speed();
        this.simMillis = startMillis;
        this.gateways = new Gateway[city.gatewayCount()];
        for (int g = 0; g < gateways.length; g++) {
            gateways[g] = new Gateway(properties.buffer(), e -> city.kind(e.reading().device()).isParent());
        }
        this.inFlight = new int[properties.connections()];
        this.counters = snapshot();
        for (int i = 0; i < properties.connections(); i++) {
            connections.add(connect(grid, i));
        }
        Mqtt5AsyncClient first = connections.getFirst();
        first.subscribeWith().topicFilter(Topics.FLOW).qos(MqttQos.AT_MOST_ONCE)
                .callback(m -> flow.set(Flow.decode(m.getPayloadAsBytes()))).send().join();
        first.subscribeWith().topicFilter(Topics.CONTROL).qos(MqttQos.AT_LEAST_ONCE)
                .callback(m -> control.set(new String(m.getPayloadAsBytes()))).send().join();
    }

    private static Mqtt5AsyncClient connect(GridProperties grid, int index) {
        Mqtt5AsyncClient client = MqttClient.builder().useMqttVersion5()
                .identifier("meter-grid-gateways-" + index)
                .serverHost(grid.mqtt().host()).serverPort(grid.mqtt().port())
                .automaticReconnectWithDefaultConfig().buildAsync();
        client.connect().join();
        return client;
    }

    public List<Fault> faults() {
        return faults.faults();
    }

    /** Called on the simulator's thread for every message the broker accepted, repeats included. */
    public void journal(ObjLongConsumer<Integer> journal) {
        this.journal = journal;
    }

    /** Called for every message a gateway discards to stay within its buffer. */
    public void shedJournal(ObjLongConsumer<Integer> shedJournal) {
        this.shedJournal = shedJournal;
    }

    /** No reading is produced for event times from {@code millis} on; {@link #run} returns once all are sent. */
    public void stopAt(long millis) {
        this.endMillis = millis;
    }

    public void credit(boolean on) {
        this.credit = on;
    }

    public void speed(double simulatedSecondsPerSecond) {
        this.speed = simulatedSecondsPerSecond;
    }

    public SimCounters counters() {
        return counters;
    }

    /** Real time in nanoseconds; tests run it fast, so that waiting a long time costs them little. */
    public void clock(LongSupplier nanos) {
        this.clock = nanos;
    }

    /** Runs until everything up to the stop time is acknowledged, or until {@link #close}. */
    public void run(Runnable everyTick) {
        awaitServer();
        long last = clock.getAsLong();
        long nextStats = last;
        while (!closed && !finished()) {
            long now = clock.getAsLong();
            readControl();
            if (producing) {
                simMillis += (long) (Math.min(now - last, 500_000_000L) / 1e6 * speed);
            }
            last = now;
            produce();
            deliverToGateways();

            Flow latest = flow.getAndSet(null);
            if (latest != null) {
                grant(latest);
            }

            acknowledge();
            publish();
            if (now >= nextStats) {
                nextStats = now + 500_000_000L;
                report();
            }
            everyTick.run();
            LockSupport.parkNanos(5_000_000);
        }
        acknowledge();
        report();
    }

    /**
     * A publish without a subscriber is discarded by the broker, so nothing is sent before the server has answered this
     * run. The server in turn takes nothing before it has heard the simulation clock, so the clock is told first. The
     * answer also says where to carry on, and above which session numbers to count.
     */
    private void awaitServer() {
        Flow first = tellTime();
        if (first == null) {
            return;
        }
        losses = first.losses();
        long now = System.currentTimeMillis();
        for (int g = 0; g < gateways.length; g++) {
            // Above what the server has seen, also if this machine's clock has gone back since.
            gateways[g].session(Math.max(first.sessions()[g] + 1, now));
        }
        if (first.closedUntil() > startMillis) {
            resume(Math.floorDiv(first.closedUntil() - startMillis, intervalMillis) + 1);
            tellTime();
        }
        answered = true;
    }

    /** Reports the clock until the server answers that it has heard it; {@code null} if closed meanwhile. */
    private Flow tellTime() {
        while (!closed) {
            report();
            LockSupport.parkNanos(100_000_000);
            Flow latest = flow.get();
            if (latest != null && latest.run() == run && latest.clock() >= simMillis) {
                return latest;
            }
        }
        return null;
    }

    /**
     * At the end nobody waits for the stragglers: the clock jumps to when the last one is heard, and the server has to
     * know that before they arrive.
     */
    private void skipToTheLastStraggler() {
        long last = simMillis;
        for (Emission e : pending) {
            last = Math.max(last, e.reading().gatewayMillis());
        }
        if (last > simMillis) {
            simMillis = last;
            tellTime();
        }
    }

    /**
     * The server already has data: carry on after it. Only what sat in a gateway's buffer when the simulator stopped
     * is lost.
     */
    private void resume(long intervals) {
        nextInterval = intervals;
        simMillis = startMillis + intervals * intervalMillis;
        pending.addAll(fleet.replay(intervals, simMillis));
    }

    private void grant(Flow latest) {
        if (latest.run() != run) {
            return;
        }
        boolean lost = latest.losses() > losses;
        losses = Math.max(losses, latest.losses());
        for (int g = 0; g < gateways.length; g++) {
            gateways[g].confirmed(latest.sessions()[g], latest.confirmed()[g]);
            if (lost) {
                gateways[g].writeOff();
            }
        }
    }

    private void shed(Emission dropped) {
        if (dropped != null) {
            shed++;
            shedJournal.accept(dropped.reading().device(), dropped.reading().seq());
        }
    }

    private void readControl() {
        String text = control.getAndSet(null);
        if (text == null) {
            return;
        }
        for (String setting : text.split(";")) {
            String[] pair = setting.split("=", 2);
            switch (pair[0]) {
                case "speed" -> speed = Math.clamp(Double.parseDouble(pair[1]), 1, 2_000);
                case "credit" -> credit = Boolean.parseBoolean(pair[1]);
                case "running" -> producing = Boolean.parseBoolean(pair[1]);
                default -> log.warn("unknown control setting {}", pair[0]);
            }
        }
    }

    private void produce() {
        long limit = Math.min(simMillis, endMillis);
        // At most two intervals a tick, so that a speed change cannot stall the loop.
        for (int i = 0; i < 2 && startMillis + nextInterval * intervalMillis < limit; i++) {
            Fleet.Interval interval = fleet.interval(nextInterval++);
            produced += interval.produced();
            radioLost += interval.lost();
            pending.addAll(interval.heard());
        }
    }

    private void deliverToGateways() {
        boolean flush = simMillis >= endMillis;
        if (flush) {
            skipToTheLastStraggler();
        }
        long wall = System.currentTimeMillis();
        while (!pending.isEmpty() && (flush || pending.peek().reading().gatewayMillis() <= simMillis)) {
            Emission e = pending.poll();
            Reading r = e.reading();
            Reading stamped = new Reading(r.device(), r.seq(), r.eventMillis(), r.gatewayMillis(), r.register(),
                    r.rate(), r.batteryMillivolts(), wall);
            shed(gateways[e.gateway()].offer(new Emission(e.gateway(), stamped, e.repeat())));
        }
    }

    private void publish() {
        boolean sent = true;
        while (sent) {
            sent = false;
            for (int g = 0; g < gateways.length; g++) {
                int c = g % connections.size();
                if (inFlight[c] >= IN_FLIGHT || !connections.get(c).getState().isConnected()) {
                    continue;
                }
                Emission emission = gateways[g].take(properties.credit(), credit);
                if (emission != null) {
                    send(c, emission);
                    sent = true;
                }
            }
        }
    }

    private void send(int connection, Emission emission) {
        inFlight[connection]++;
        connections.get(connection).publishWith()
                .topic(Topics.READINGS + emission.gateway())
                .payload(ReadingCodec.encode(new Publication(emission.reading(), emission.session(), emission.pid())))
                .qos(MqttQos.AT_LEAST_ONCE)
                .send()
                .whenComplete((result, error) -> acknowledged.add(new Sent(connection, emission,
                        error == null && result.getError().isEmpty())));
    }

    private void acknowledge() {
        for (Sent sent = acknowledged.poll(); sent != null; sent = acknowledged.poll()) {
            inFlight[sent.connection()]--;
            Emission e = sent.emission();
            if (!sent.accepted()) {
                shed(gateways[e.gateway()].giveBack(e));
                continue;
            }
            published++;
            repeats += e.repeat() ? 1 : 0;
            journal.accept(e.reading().device(), e.reading().seq());
        }
    }

    private boolean finished() {
        if (simMillis < endMillis || startMillis + nextInterval * intervalMillis < endMillis || !pending.isEmpty()) {
            return false;
        }
        for (Gateway gateway : gateways) {
            if (gateway.buffered() > 0) {
                return false;
            }
        }
        for (int count : inFlight) {
            if (count > 0) {
                return false;
            }
        }
        return acknowledged.isEmpty();
    }

    private SimCounters snapshot() {
        long buffered = 0;
        long outstanding = 0;
        long writtenOff = 0;
        if (gateways != null) {
            for (Gateway gateway : gateways) {
                if (gateway != null) {
                    buffered += gateway.buffered();
                    outstanding += gateway.outstanding();
                    writtenOff += gateway.writtenOff();
                }
            }
        }
        for (int count : inFlight) {
            buffered += count;
        }
        return new SimCounters(produced, published, repeats, shed, radioLost, buffered, outstanding, writtenOff,
                simMillis, speed, credit, producing, run);
    }

    private void report() {
        counters = snapshot();
        connections.getFirst().publishWith().topic(Topics.SIM_STATS).payload(counters.encode())
                .qos(MqttQos.AT_MOST_ONCE).retain(answered).send();
    }

    @Override
    public void close() {
        closed = true;
        connections.forEach(c -> c.disconnect().exceptionally(e -> null).join());
    }
}
