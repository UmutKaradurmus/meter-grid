package dev.karadurmus.metergrid.reading;

import java.nio.charset.StandardCharsets;

/**
 * What the simulated gateways say about themselves. {@code published} counts messages the broker acknowledged,
 * including deliberate repeats; {@code shed} counts messages a gateway discarded because its buffer was full;
 * {@code outstanding} is what was sent and is neither confirmed nor written off; {@code run} tells one run of the
 * simulator from another.
 */
public record SimCounters(long produced, long published, long repeats, long shed, long radioLost, long buffered,
        long outstanding, long writtenOff, long simMillis, double speed, boolean credit, boolean running, long run) {

    public byte[] encode() {
        return (produced + "," + published + "," + repeats + "," + shed + "," + radioLost + "," + buffered + ","
                + outstanding + "," + writtenOff + "," + simMillis + "," + speed + "," + credit + "," + running + "," + run).getBytes(StandardCharsets.US_ASCII);
    }

    public static SimCounters decode(byte[] payload) {
        String[] f = new String(payload, StandardCharsets.US_ASCII).split(",");
        return new SimCounters(Long.parseLong(f[0]), Long.parseLong(f[1]), Long.parseLong(f[2]), Long.parseLong(f[3]),
                Long.parseLong(f[4]), Long.parseLong(f[5]), Long.parseLong(f[6]), Long.parseLong(f[7]),
                Long.parseLong(f[8]), Double.parseDouble(f[9]), Boolean.parseBoolean(f[10]), Boolean.parseBoolean(f[11]), Long.parseLong(f[12]));
    }
}
