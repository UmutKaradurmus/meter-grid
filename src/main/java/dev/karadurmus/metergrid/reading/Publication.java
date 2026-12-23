package dev.karadurmus.metergrid.reading;

/**
 * One message of a gateway: a reading under the gateway's own numbering. {@code (session, pid)} stays the same however
 * often the message is sent or delivered, so the server can confirm publications rather than deliveries.
 *
 * @param session one run of the gateways; a later run has a larger number and starts counting again
 * @param pid     1, 2, 3 ... per gateway and session
 */
public record Publication(Reading reading, long session, long pid) {
}
