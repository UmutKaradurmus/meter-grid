package dev.karadurmus.metergrid.ingest;

import dev.karadurmus.metergrid.reading.Reading;

/**
 * One message from the broker, decoded or refused, with what to do once the database has it. A refused message goes
 * through the same transaction and acknowledgement as a good one, so it is counted exactly once.
 *
 * @param gateway the gateway named by the topic, -1 when the topic names none
 * @param session with {@code pid}, the gateway's own number for the publication; 0 when it has none
 */
public record Delivery(int gateway, Content content, long session, long pid, Runnable acknowledge) {

    public sealed interface Content {
    }

    /** The same message, not to be taken as a reading after all. */
    Delivery refused(String reason, String sample) {
        return new Delivery(gateway, new Refused(reason, sample), session, pid, acknowledge);
    }

    public record Accepted(Reading reading) implements Content {
    }

    public record Refused(String reason, String sample) implements Content {
    }
}
