package dev.karadurmus.metergrid.sim;

import dev.karadurmus.metergrid.reading.Reading;

/**
 * A reading on its way to a gateway: heard at {@code reading.gatewayMillis()}.
 *
 * @param session with {@code pid}, the gateway's number for the publication; both 0 until it has been sent
 */
record Emission(int gateway, Reading reading, boolean repeat, long session, long pid) {

    Emission(int gateway, Reading reading, boolean repeat) {
        this(gateway, reading, repeat, 0, 0);
    }

    Emission numbered(long inSession, long number) {
        return new Emission(gateway, reading, repeat, inSession, number);
    }

    Emission unnumbered() {
        return new Emission(gateway, reading, repeat);
    }
}
