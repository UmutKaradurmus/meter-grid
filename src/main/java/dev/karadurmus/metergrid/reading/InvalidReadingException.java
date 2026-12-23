package dev.karadurmus.metergrid.reading;

public class InvalidReadingException extends Exception {

    private long session;
    private long pid;

    public InvalidReadingException(String reason) {
        super(reason, null, false, false);
    }

    void publication(long session, long pid) {
        this.session = session;
        this.pid = pid;
    }

    /** The publication that carried the refused reading; 0 and 0 when the message could not even be parsed. */
    public long session() {
        return session;
    }

    public long pid() {
        return pid;
    }
}
