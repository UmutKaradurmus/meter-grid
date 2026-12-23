package dev.karadurmus.metergrid.reading;

/**
 * One report of one device.
 *
 * @param seq           the device's own counter; {@code (device, seq)} identifies a reading
 * @param eventMillis   when the meter measured it, by the meter's clock (simulated time)
 * @param gatewayMillis when the gateway heard it, by the gateway's synchronised clock (simulated time)
 * @param register      cumulative consumption since installation
 * @param rate          momentary flow: watts or litres per hour, negative when exporting
 * @param batteryMillivolts zero for mains powered devices
 * @param sentWallMillis    real time at which the gateway got the reading, for end-to-end latency
 */
public record Reading(int device, long seq, long eventMillis, long gatewayMillis, long register, int rate,
        int batteryMillivolts, long sentWallMillis) {
}
