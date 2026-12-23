package dev.karadurmus.metergrid.reading;

import java.nio.charset.StandardCharsets;

/**
 * The wire format: ten comma separated integers, the fields of {@link Reading} in order and then the publication's
 * session and number. Parsing is the edge of the
 * system, so it rejects anything that the database or a later step could not take.
 */
public final class ReadingCodec {

    static final int MAX_BYTES = 200;
    private static final int FIELDS = 10;
    /** A meter reporting every five seconds would take fifteen years to get there. */
    public static final long MAX_SEQ = 100_000_000;
    /** 2000-01-01 .. 2100-01-01, so that a garbage timestamp cannot create a garbage partition. */
    private static final long MIN_MILLIS = 946_684_800_000L;
    private static final long MAX_MILLIS = 4_102_444_800_000L;

    private final int devices;
    private final long maxClockSkewMillis;

    public ReadingCodec(int devices, long maxClockSkewMillis) {
        this.devices = devices;
        this.maxClockSkewMillis = maxClockSkewMillis;
    }

    public static byte[] encode(Publication p) {
        Reading r = p.reading();
        return (r.device() + "," + r.seq() + "," + r.eventMillis() + "," + r.gatewayMillis() + "," + r.register()
                + "," + r.rate() + "," + r.batteryMillivolts() + "," + r.sentWallMillis() + "," + p.session() + "," + p.pid())
                .getBytes(StandardCharsets.US_ASCII);
    }

    public Publication decode(byte[] payload) throws InvalidReadingException {
        if (payload.length > MAX_BYTES) {
            throw new InvalidReadingException("too long");
        }
        long[] f = new long[FIELDS];
        int field = 0;
        int digits = 0;
        boolean negative = false;
        for (byte b : payload) {
            if (b == ',') {
                if (digits == 0 || field == FIELDS - 1) {
                    throw new InvalidReadingException("malformed");
                }
                f[field] = negative ? -f[field] : f[field];
                field++;
                digits = 0;
                negative = false;
            } else if (b == '-' && digits == 0 && !negative) {
                negative = true;
            } else if (b >= '0' && b <= '9' && digits < 18) {
                f[field] = f[field] * 10 + (b - '0');
                digits++;
            } else {
                throw new InvalidReadingException("malformed");
            }
        }
        if (digits == 0 || field != FIELDS - 1) {
            throw new InvalidReadingException("malformed");
        }
        f[field] = negative ? -f[field] : f[field];
        // From here on the message says which publication it was, also when the reading itself is refused.
        try {
            check(f);
        } catch (InvalidReadingException e) {
            e.publication(f[8], f[9]);
            throw e;
        }
        return new Publication(new Reading((int) f[0], f[1], f[2], f[3], f[4], (int) f[5], (int) f[6], f[7]), f[8], f[9]);
    }

    private void check(long[] f) throws InvalidReadingException {
        check(f[0] >= 0 && f[0] < devices, "unknown device");
        check(f[1] >= 0 && f[1] < MAX_SEQ, "sequence out of range");
        check(f[8] >= 0 && f[9] >= 0, "negative publication number");
        check(f[2] >= MIN_MILLIS && f[2] < MAX_MILLIS && f[3] >= MIN_MILLIS && f[3] < MAX_MILLIS, "time out of range");
        // Only a clock running ahead is an error here: a reading that is merely old is late data, handled downstream.
        check(f[2] - f[3] <= maxClockSkewMillis, "meter clock ahead");
        check(f[4] >= 0, "negative register");
        check(Math.abs(f[5]) <= 100_000_000, "rate out of range");
        check(f[6] >= 0 && f[6] <= 10_000, "battery out of range");
    }

    private static void check(boolean ok, String reason) throws InvalidReadingException {
        if (!ok) {
            throw new InvalidReadingException(reason);
        }
    }
}
