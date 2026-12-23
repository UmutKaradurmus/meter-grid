package dev.karadurmus.metergrid.api;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import dev.karadurmus.metergrid.detect.AlarmStore;
import dev.karadurmus.metergrid.ingest.IngestStats;
import dev.karadurmus.metergrid.window.RollupStore;

/**
 * Keeps the last day of frames and pushes new and corrected ones, with the pipeline's figures, to whoever is watching.
 * The figures come from memory on a tick of their own: they are most wanted when the database does not answer.
 */
@Service
@Profile("!sim")
public class LiveService {

    /** A day and two hours. */
    static final int FRAMES_KEPT = 104;
    private static final int MAX_WATCHERS = 16;
    private static final Logger log = LoggerFactory.getLogger(LiveService.class);

    private final FrameStore frameStore;
    private final LedgerStore ledger;
    private final RollupStore rollups;
    private final AlarmStore alarms;
    private final IngestStats stats;
    private final SimLink sim;
    private final Watchers watchers = new Watchers(MAX_WATCHERS, () -> new SseEmitter(30 * 60_000L));
    private final NavigableMap<Long, Frame> frames = new TreeMap<>();
    private List<AlarmStore.Alarm> sentAlarms = List.of();
    private long next = Long.MIN_VALUE;
    private long committedBefore;
    private long statsBefore = System.currentTimeMillis();
    private volatile LedgerStore.Ledger books = new LedgerStore.Ledger(0, 0, 0, 0, 0, 0);
    private volatile long closedUntil;
    private volatile PipelineStats latest;

    public LiveService(FrameStore frameStore, LedgerStore ledger, RollupStore rollups, AlarmStore alarms,
            IngestStats stats, SimLink sim) {
        this.frameStore = frameStore;
        this.ledger = ledger;
        this.rollups = rollups;
        this.alarms = alarms;
        this.stats = stats;
        this.sim = sim;
    }

    public List<Frame> frames(long after) {
        synchronized (frames) {
            return List.copyOf(frames.tailMap(after, false).values());
        }
    }

    public PipelineStats stats() {
        return latest;
    }

    public SseEmitter watch() {
        return watchers.add();
    }

    @Scheduled(fixedRate = 1000)
    void measure() {
        long now = System.currentTimeMillis();
        long committed = stats.committed();
        long rate = (committed - committedBefore) * 1000 / Math.max(1, now - statsBefore);
        committedBefore = committed;
        statsBefore = now;
        IngestStats.Latency latency = stats.latencyAndReset();
        var gateways = sim.counters();
        long inBroker = gateways == null ? 0 : gateways.outstanding();
        latest = new PipelineStats(now, rate, inBroker, stats.brokerDropped(), latency.p50Millis(),
                latency.p99Millis(), closedUntil, stats.failedBatches(), books, gateways);
        watchers.publish("stats", latest);
    }

    /** Everything that needs the database; while it does not answer, only this tick waits. */
    @Scheduled(fixedRate = 1000)
    synchronized void refresh() {
        try {
            books = ledger.read();
            Long closed = rollups.state().closedUntil();
            closedUntil = closed == null ? 0 : closed;
            List<Frame> fresh = refreshFrames();
            if (!fresh.isEmpty()) {
                watchers.publish("frames", fresh);
            }
            long since = oldestFrame();
            List<AlarmStore.Alarm> current = alarms.current(since);
            if (!current.equals(sentAlarms)) {
                sentAlarms = current;
                watchers.publish("alarms", current);
            }
        } catch (SQLException e) {
            log.debug("live view not updated: {}", e.getMessage());
        }
    }

    private long oldestFrame() {
        synchronized (frames) {
            return frames.isEmpty() ? 0 : frames.firstKey();
        }
    }

    /** The frames that are new, and those that late readings have changed since they were made. */
    private List<Frame> refreshFrames() throws SQLException {
        Long rolled = rollups.state().rolledUntil();
        if (rolled == null) {
            return List.of();
        }
        long oldest = rolled - FRAMES_KEPT * RollupStore.QUARTER_MILLIS;
        long firstNew = Math.max(next, oldest);
        long upto = firstNew;
        Map<Long, Long> revised = rollups.revised();
        List<Long> wanted = new ArrayList<>(revised.keySet());
        wanted.removeIf(quarter -> quarter < oldest || quarter >= firstNew);
        // A few new ones per tick, so that catching up after a restart does not hold up the corrections.
        for (int i = 0; upto < rolled && i < 8; i++, upto += RollupStore.QUARTER_MILLIS) {
            wanted.add(upto);
        }
        List<Frame> fresh = new ArrayList<>();
        for (long quarter : wanted) {
            Frame frame = frameStore.frame(quarter);
            if (frame.districts()[0][1] != 0) {
                fresh.add(frame);
            }
        }
        // Only now: had a read failed, the next tick would try the same quarters again.
        next = upto;
        rollups.acknowledge(revised);
        synchronized (frames) {
            fresh.forEach(frame -> frames.put(frame.time(), frame));
            while (frames.size() > FRAMES_KEPT) {
                frames.pollFirstEntry();
            }
        }
        return fresh;
    }
}
