package dev.karadurmus.metergrid.sim;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.karadurmus.metergrid.city.City;

class FleetTest {

    private static final long START = 1_772_388_000_000L;
    private static final long QUARTER = 900_000;
    private final City city = City.generate(1, 4, 25);

    private Fleet fleet(long seed) {
        return new Fleet(seed, city, new FaultPlan(seed, city, START, START + 86_400_000, false), START, QUARTER);
    }

    @Test
    void everyDeviceReportsOncePerIntervalUnlessTheRadioLosesIt() {
        Fleet.Interval interval = fleet(3).interval(5);
        Set<Integer> heard = new HashSet<>();
        for (Emission e : interval.heard()) {
            assertThat(e.reading().seq()).isEqualTo(5);
            assertThat(heard.add(e.reading().device())).as("unmarked repeat").isEqualTo(!e.repeat());
        }
        assertThat(heard.size() + interval.lost()).isEqualTo(city.deviceCount());
        assertThat(interval.heard()).isSortedAccordingTo(
                (a, b) -> Long.compare(a.reading().gatewayMillis(), b.reading().gatewayMillis()));
    }

    @Test
    void theSameSeedPlaysTheSameTown() {
        assertThat(fleet(3).interval(0)).isEqualTo(fleet(3).interval(0));
        assertThat(fleet(3).interval(0)).isNotEqualTo(fleet(4).interval(0));
    }

    @Test
    void parentsMeasureSlightlyMoreThanTheirChildrenReport() {
        Fleet fleet = fleet(3);
        double children = 0;
        double feeders = 0;
        for (int k = 0; k < 20; k++) {
            for (Emission e : fleet.interval(k).heard()) {
                int device = e.reading().device();
                if (e.repeat()) {
                    continue;
                }
                if (device < city.meterCount() && city.kind(device).name().equals("ELECTRIC")) {
                    children += e.reading().rate();
                } else if (device >= city.meterCount() && city.kind(device).name().equals("FEEDER")) {
                    feeders += e.reading().rate();
                }
            }
        }
        assertThat(feeders / children).isBetween(1.02, 1.06);
    }

    /** A restarted simulator goes on exactly where a town that never stopped would be. */
    @Test
    void replayingRestoresRegistersAndWhatWasStillOnItsWay() {
        FaultPlan plan = new FaultPlan(3, city, START, START + 86_400_000, true);
        Fleet running = new Fleet(3, city, plan, START, QUARTER);
        Fleet restarted = new Fleet(3, city, plan, START, QUARTER);
        long resumeAt = START + 40 * QUARTER;
        Set<Emission> onTheWay = new HashSet<>();
        for (int k = 0; k < 40; k++) {
            running.interval(k).heard().stream().filter(e -> e.reading().gatewayMillis() > resumeAt)
                    .forEach(onTheWay::add);
        }

        assertThat(restarted.replay(40, resumeAt)).isNotEmpty().containsExactlyInAnyOrderElementsOf(onTheWay);
        for (int k = 40; k < 48; k++) {
            assertThat(restarted.interval(k)).isEqualTo(running.interval(k));
        }
    }
}
