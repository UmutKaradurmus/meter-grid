package dev.karadurmus.metergrid.detect;

import java.util.BitSet;

/**
 * One closed 15 minute window, ordered by event time: the last reading each device sent in it.
 *
 * @param startMillis beginning of the window in event time
 */
public record Snapshot(long startMillis, BitSet present, int[] rate, long[] register, int[] battery) {

    public static Snapshot empty(long startMillis, int devices) {
        return new Snapshot(startMillis, new BitSet(devices), new int[devices], new long[devices], new int[devices]);
    }

    public void add(int device, int rateNow, long registerNow, int batteryNow) {
        present.set(device);
        rate[device] = rateNow;
        register[device] = registerNow;
        battery[device] = batteryNow;
    }
}
