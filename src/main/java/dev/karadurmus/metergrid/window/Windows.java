package dev.karadurmus.metergrid.window;

/** Tumbling window arithmetic. Windows are half open: {@code [start, start + size)}. */
public final class Windows {

    private Windows() {
    }

    public static long start(long millis, long size) {
        return Math.floorDiv(millis, size) * size;
    }

    /** The end of the last window that the watermark has passed completely. */
    public static long closableUntil(long watermark, long size) {
        return start(watermark, size);
    }
}
