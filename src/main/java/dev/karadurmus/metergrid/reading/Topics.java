package dev.karadurmus.metergrid.reading;

/** The MQTT topics shared by the server and the simulator. */
public final class Topics {

    /** Readings are published to {@code grid/r/<gateway>}. */
    public static final String READINGS = "grid/r/";
    public static final String SHARED_READINGS = "$share/ingest/grid/r/+";
    /** Server to gateways: how much it has committed per gateway (retained). */
    public static final String FLOW = "grid/flow";
    /** Server to simulator: experiment settings (retained). */
    public static final String CONTROL = "grid/control";
    /** Simulator to server: the gateways' own counters, so that both ends of the ledger can be compared. */
    public static final String SIM_STATS = "grid/sim/stats";
    /** Messages the broker discarded because a subscriber's queue was full. */
    public static final String BROKER_DROPPED = "$SYS/broker/publish/messages/dropped";

    private Topics() {
    }
}
