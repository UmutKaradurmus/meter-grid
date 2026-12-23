package dev.karadurmus.metergrid.sim;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.function.Predicate;

/**
 * One concentrator: a bounded buffer in front of a credit window. Every publication gets a number; at most
 * {@code credit} numbers may be unconfirmed at once. Nothing but the server's count or an explicit write-off frees a
 * place: no amount of waiting does.
 *
 * <p>A write-off starts a new session with new numbers. Whatever the server or the broker still says about the old one
 * is then about nothing this gateway counts, so a late confirmation can never pay for a current publication.
 *
 * <p>Readings waiting to be sent, again or for the first time, never exceed the capacity. When it is full the oldest
 * reading of an ordinary meter is dropped. Meter registers are cumulative, so that costs time resolution, not
 * consumption. District parents go last, and then only a reading that a newer one of the same meter replaces. Confined
 * to the simulator's thread.
 */
final class Gateway {

    private final Deque<Emission> buffer = new ArrayDeque<>();
    /** Numbered but refused by the broker: still counted as outstanding, sent again first. */
    private final Deque<Emission> retry = new ArrayDeque<>();
    private final int capacity;
    private final Predicate<Emission> essential;
    private long session = 1;
    private long issued;
    private long confirmed;
    /** Numbered, given up before the broker ever had them: no confirmation will come. */
    private long abandoned;
    private long writtenOff;

    Gateway(int capacity, Predicate<Emission> essential) {
        this.capacity = capacity;
        this.essential = essential;
    }

    /** Before the first publication: a session larger than any this gateway has used before. */
    void session(long first) {
        this.session = first;
    }

    long session() {
        return session;
    }

    /** Takes a reading; returns the one that had to be shed for it, or {@code null}. */
    Emission offer(Emission emission) {
        buffer.addLast(emission);
        return trim();
    }

    private Emission trim() {
        if (buffer.size() + retry.size() <= capacity) {
            return null;
        }
        if (buffer.isEmpty()) {
            abandoned++;
            return retry.pollLast();
        }
        for (Iterator<Emission> oldest = buffer.iterator(); oldest.hasNext();) {
            Emission candidate = oldest.next();
            if (!essential.test(candidate)) {
                oldest.remove();
                return candidate;
            }
        }
        // Only parents left: the oldest reading that a later one of the same meter supersedes.
        Set<Integer> newer = new HashSet<>();
        Emission superseded = null;
        for (Iterator<Emission> newest = buffer.descendingIterator(); newest.hasNext();) {
            Emission candidate = newest.next();
            if (!newer.add(candidate.reading().device())) {
                superseded = candidate;
            }
        }
        if (superseded == null) {
            return buffer.pollFirst();
        }
        buffer.removeFirstOccurrence(superseded);
        return superseded;
    }

    /** The next message if the window has room, else {@code null}. */
    Emission take(int credit, boolean useCredit) {
        if (!retry.isEmpty()) {
            return retry.pollFirst();
        }
        if (buffer.isEmpty() || useCredit && outstanding() >= credit) {
            return null;
        }
        return buffer.pollFirst().numbered(session, ++issued);
    }

    /**
     * Takes back a message the broker did not accept. It keeps its number, unless that has been written off meanwhile:
     * then it is given up. Returns what had to be shed, which may be this message, or {@code null}.
     */
    Emission giveBack(Emission emission) {
        if (emission.session() != session) {
            return emission;
        }
        retry.addLast(emission);
        return trim();
    }

    /** The server's count of committed publications of one session. */
    void confirmed(long ofSession, long total) {
        if (ofSession == session) {
            confirmed = Math.max(confirmed, Math.min(total, issued - abandoned));
        }
    }

    /** Gives up on everything outstanding; returns how many publications that was. */
    long writeOff() {
        // What waits to be sent again never reached the broker: it simply goes back into the buffer.
        long gone = Math.max(0, outstanding() - retry.size());
        while (!retry.isEmpty()) {
            buffer.addFirst(retry.pollLast().unnumbered());
        }
        writtenOff += gone;
        session++;
        issued = 0;
        confirmed = 0;
        abandoned = 0;
        return gone;
    }

    int buffered() {
        return buffer.size() + retry.size();
    }

    long outstanding() {
        return Math.max(0, issued - confirmed - abandoned);
    }

    long writtenOff() {
        return writtenOff;
    }
}
