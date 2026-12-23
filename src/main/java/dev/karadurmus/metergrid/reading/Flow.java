package dev.karadurmus.metergrid.reading;

import java.nio.charset.StandardCharsets;

/**
 * The credit message: for each gateway, how many of its publications the server has committed. The counts are of
 * distinct publications and live in the database, so neither a redelivery nor a restart of the server changes them.
 *
 * @param closedUntil the server's event-time barrier in epoch millis, 0 before the first window closed
 * @param clock       the latest simulation clock the server has heard
 * @param run         the run of the simulator the server heard last, which is how a simulator knows that a message
 *                    was written after the server heard from it and is not an old retained one
 * @param losses      grows when the server knows that messages are gone for good, or an operator says so; a gateway
 *                    then writes off what it has outstanding
 * @param sessions    for each gateway, the session its count belongs to
 */
public record Flow(long closedUntil, long clock, long run, long losses, long[] sessions, long[] confirmed) {

    public byte[] encode() {
        return (closedUntil + ";" + clock + ";" + run + ";" + losses + ";" + join(sessions) + ";" + join(confirmed))
                .getBytes(StandardCharsets.US_ASCII);
    }

    public static Flow decode(byte[] payload) {
        String[] parts = new String(payload, StandardCharsets.US_ASCII).split(";", 6);
        return new Flow(Long.parseLong(parts[0]), Long.parseLong(parts[1]), Long.parseLong(parts[2]),
                Long.parseLong(parts[3]), split(parts[4]), split(parts[5]));
    }

    private static String join(long[] values) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            text.append(i == 0 ? "" : ",").append(values[i]);
        }
        return text.toString();
    }

    private static long[] split(String text) {
        String[] parts = text.split(",");
        long[] values = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            values[i] = Long.parseLong(parts[i]);
        }
        return values;
    }
}
