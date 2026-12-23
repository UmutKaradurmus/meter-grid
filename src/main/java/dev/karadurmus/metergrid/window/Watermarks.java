package dev.karadurmus.metergrid.window;

import java.util.Arrays;
import java.util.function.LongSupplier;

/**
 * Event-time progress, by hand. Each source (a gateway) promises nothing, so its watermark is the newest event time
 * seen from it minus a fixed out-of-orderness; the watermark of the whole stream is the smallest of those. A source
 * that fell silent a while before the others did is left out, otherwise one dead gateway would stop every window.
 * Silence is measured against the most recently heard source, not against the clock: whoever asks late, after
 * everyone went quiet or after a long pause of its own, gets the same answer. The result never moves backwards.
 */
public final class Watermarks {

    /** No source has been heard yet. */
    public static final long NONE = Long.MIN_VALUE;

    private final long[] newest;
    private final long[] heardAt;
    private final long outOfOrdernessMillis;
    private final long idleWallMillis;
    private final LongSupplier wallClock;
    private long current = NONE;

    public Watermarks(int sources, long outOfOrdernessMillis, long idleWallMillis, LongSupplier wallClock) {
        this.newest = new long[sources];
        this.heardAt = new long[sources];
        this.outOfOrdernessMillis = outOfOrdernessMillis;
        this.idleWallMillis = idleWallMillis;
        this.wallClock = wallClock;
        Arrays.fill(newest, NONE);
    }

    public synchronized void observe(int source, long eventMillis) {
        newest[source] = Math.max(newest[source], eventMillis);
        heardAt[source] = wallClock.getAsLong();
    }

    public synchronized long current() {
        long latest = Long.MIN_VALUE;
        for (int i = 0; i < newest.length; i++) {
            if (newest[i] != NONE) {
                latest = Math.max(latest, heardAt[i]);
            }
        }
        long smallest = Long.MAX_VALUE;
        for (int i = 0; i < newest.length; i++) {
            if (newest[i] != NONE && latest - heardAt[i] <= idleWallMillis) {
                smallest = Math.min(smallest, newest[i]);
            }
        }
        if (smallest != Long.MAX_VALUE) {
            current = Math.max(current, smallest - outOfOrdernessMillis);
        }
        return current;
    }
}
