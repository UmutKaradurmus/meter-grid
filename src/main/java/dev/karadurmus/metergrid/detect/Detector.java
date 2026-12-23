package dev.karadurmus.metergrid.detect;

import java.util.ArrayList;
import java.util.List;

import dev.karadurmus.metergrid.city.City;

/**
 * Looks at closed windows in event-time order and says what is wrong in each. It knows the registry and the readings,
 * nothing else. State is in memory: after a restart the baselines are learnt again.
 */
public final class Detector {

    private static final long DAY = 24 * 3_600_000L;

    private final MeterRules meters;
    private final DistrictBalance balance;
    private final GatewayWatch gateways;
    private final Thresholds thresholds;
    private int windows;

    public Detector(City city, Thresholds thresholds) {
        this.thresholds = thresholds;
        this.meters = new MeterRules(city, thresholds);
        this.balance = new DistrictBalance(city, thresholds);
        this.gateways = new GatewayWatch(city);
    }

    /**
     * What is wrong in this window, or {@code null} while still learning what is normal. "Nothing is wrong" and "I
     * cannot tell yet" must not look alike: the first closes alarms.
     */
    public List<Finding> next(Snapshot window) {
        long hour = Math.floorMod(window.startMillis(), DAY) / 3_600_000L;
        boolean report = ++windows > thresholds.warmupWindows();
        List<Finding> findings = new ArrayList<>();
        gateways.evaluate(window, report, findings);
        meters.evaluate(window, hour, report, findings);
        balance.evaluate(window, report, findings);
        return report ? findings : null;
    }
}
