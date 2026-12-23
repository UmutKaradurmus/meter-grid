package dev.karadurmus.metergrid.ingest;

import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Counts durations in logarithmic buckets, sixteen per power of two, so a quantile is at most 1/16 above the true
 * value whatever the range. Thread safe.
 */
public final class LatencyHistogram {

    private static final int SUB = 16;
    private static final int BUCKETS = SUB * 32;

    private final AtomicLongArray counts = new AtomicLongArray(BUCKETS);

    public void record(long millis) {
        counts.incrementAndGet(bucket(Math.max(0, millis)));
    }

    static int bucket(long millis) {
        if (millis < SUB) {
            return (int) millis;
        }
        int shift = 63 - Long.numberOfLeadingZeros(millis) - 4;
        return (int) Math.min(BUCKETS - 1, SUB * (shift + 1L) + (millis >>> shift) - SUB);
    }

    static long upperBound(int bucket) {
        if (bucket < SUB) {
            return bucket;
        }
        int shift = bucket / SUB - 1;
        return ((long) (bucket % SUB + SUB + 1) << shift) - 1;
    }

    /** The value below which {@code quantile} of the recorded durations fall; 0 when nothing was recorded. */
    public long quantile(double quantile) {
        long total = count();
        long rank = (long) Math.ceil(quantile * total);
        long seen = 0;
        for (int i = 0; i < BUCKETS && total > 0; i++) {
            seen += counts.get(i);
            if (seen >= rank && seen > 0) {
                return upperBound(i);
            }
        }
        return 0;
    }

    public long count() {
        long total = 0;
        for (int i = 0; i < BUCKETS; i++) {
            total += counts.get(i);
        }
        return total;
    }

    public void reset() {
        for (int i = 0; i < BUCKETS; i++) {
            counts.set(i, 0);
        }
    }
}
