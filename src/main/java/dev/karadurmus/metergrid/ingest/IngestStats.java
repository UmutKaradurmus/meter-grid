package dev.karadurmus.metergrid.ingest;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** In-memory figures for flow control and the live view. The ledger that must be exact lives in the database. */
@Component
@Profile("!sim")
public class IngestStats {

    private final AtomicLong committed = new AtomicLong();
    private final AtomicLong brokerDropped = new AtomicLong();
    private final AtomicLong failedBatches = new AtomicLong();
    /** From the gateway taking a reading into its buffer to the commit, since the last {@link #latencyAndReset()}. */
    private final LatencyHistogram latency = new LatencyHistogram();

    /** Called after the commit, never before: a reading has arrived only once it is durable. */
    synchronized void committed(List<Delivery> batch, long nowMillis) {
        committed.addAndGet(batch.size());
        for (Delivery delivery : batch) {
            if (delivery.content() instanceof Delivery.Accepted accepted) {
                latency.record(nowMillis - accepted.reading().sentWallMillis());
            }
        }
    }

    void batchFailed() {
        failedBatches.incrementAndGet();
    }

    void brokerDropped(long total) {
        brokerDropped.set(total);
    }

    public long committed() {
        return committed.get();
    }

    public long failedBatches() {
        return failedBatches.get();
    }

    public long brokerDropped() {
        return brokerDropped.get();
    }

    public record Latency(long p50Millis, long p99Millis, long samples) {
    }

    public synchronized Latency latencyAndReset() {
        Latency result = new Latency(latency.quantile(0.5), latency.quantile(0.99), latency.count());
        latency.reset();
        return result;
    }
}
