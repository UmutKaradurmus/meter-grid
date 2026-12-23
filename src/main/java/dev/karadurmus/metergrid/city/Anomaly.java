package dev.karadurmus.metergrid.city;

/** The vocabulary of things that can be wrong: what the detector may claim and what the simulator may inject. */
public enum Anomaly {
    /** A meter that keeps repeating the same values. */
    STUCK(Subject.METER),
    /** Momentary values far outside what this meter does. */
    SPIKE(Subject.METER),
    /** Swapped wiring: consumption arrives as export. */
    SWAPPED(Subject.METER),
    /** A water meter whose battery is running out. */
    BATTERY(Subject.METER),
    /** A gateway, and with it a whole block of meters, gone silent. */
    GATEWAY(Subject.GATEWAY),
    /** A district's feeder delivers more electricity than its meters report. */
    THEFT(Subject.DISTRICT),
    /** A district's inlet delivers more water than its meters report, most visibly at night. */
    LEAK(Subject.DISTRICT);

    public enum Subject {
        METER, GATEWAY, DISTRICT
    }

    private final Subject subject;

    Anomaly(Subject subject) {
        this.subject = subject;
    }

    public Subject subject() {
        return subject;
    }
}
