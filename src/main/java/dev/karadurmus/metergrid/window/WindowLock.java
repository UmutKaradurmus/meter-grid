package dev.karadurmus.metergrid.window;

/**
 * The advisory lock that orders writers and the window closer: writers hold it shared until they commit, the closer
 * takes it exclusively for the instant in which it moves {@code closed_until}. Every reading is therefore either
 * committed before the barrier moves, or written by a transaction that sees the new barrier and marks it dirty. An
 * advisory lock rather than a row lock because its queue is fair: a waiting closer is not starved by new writers.
 */
public final class WindowLock {

    public static final long KEY = 0x6d657465_72776e64L;

    private WindowLock() {
    }
}
