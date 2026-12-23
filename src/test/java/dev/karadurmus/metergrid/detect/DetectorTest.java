package dev.karadurmus.metergrid.detect;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.Test;

import dev.karadurmus.metergrid.city.Anomaly;
import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.city.MeterKind;

/** Hand-made windows: a flat, noisy town with one thing wrong at a time. */
class DetectorTest {

    private static final long QUARTER = 900_000;

    private final City city = City.generate(1, 2, 25);

    /** What a test changes in a window before the detector sees it. */
    private interface Twist {
        void apply(int window, Snapshot snapshot);
    }

    /** Runs {@code windows} quarters starting at 08:00, returning every finding with its window. */
    private List<Finding> run(int windows, IntPredicate heard, Twist twist) {
        Detector detector = new Detector(city, Thresholds.DEFAULT);
        Random random = new Random(5);
        long[] register = new long[city.deviceCount()];
        List<Finding> all = new ArrayList<>();
        for (int w = 0; w < windows; w++) {
            Snapshot snapshot = Snapshot.empty(1_772_438_400_000L + w * QUARTER, city.deviceCount());
            double[] watts = new double[city.districts().size()];
            double[] litres = new double[city.districts().size()];
            for (int d = 0; d < city.meterCount(); d++) {
                boolean water = city.kind(d) == MeterKind.WATER;
                int rate = (int) ((water ? 40 : 400) * (0.8 + 0.4 * random.nextDouble()));
                register[d] += rate / 4;
                (water ? litres : watts)[city.districtOf(d)] += rate;
                if (heard.test(d)) {
                    snapshot.add(d, rate, register[d], water ? 3600 : 0);
                }
            }
            for (int i = 0; i < city.districts().size(); i++) {
                snapshot.add(city.feederDevice(i), (int) (watts[i] * 1.04), w, 0);
                snapshot.add(city.inletDevice(i), (int) (litres[i] * 1.05), w, 0);
            }
            twist.apply(w, snapshot);
            List<Finding> found = detector.next(snapshot);
            if (found != null) {
                all.addAll(found);
            }
        }
        return all;
    }

    private int firstElectric() {
        return city.buildings().getFirst().firstDevice();
    }

    private int firstWater() {
        var building = city.buildings().getFirst();
        return building.firstDevice() + building.type().electricMeters();
    }

    private static void only(List<Finding> findings, Anomaly type, int subject) {
        assertThat(findings).isNotEmpty().allSatisfy(f -> {
            assertThat(f.type()).isEqualTo(type);
            assertThat(f.subject()).isEqualTo(subject);
        });
    }

    /** Silence while learning is not a clean bill of health, and must not read like one. */
    @Test
    void saysNothingAtAllRatherThanAllClearWhileLearning() {
        Detector detector = new Detector(city, Thresholds.DEFAULT);
        for (int w = 0; w < Thresholds.DEFAULT.warmupWindows(); w++) {
            assertThat(detector.next(Snapshot.empty(w * QUARTER, city.deviceCount()))).isNull();
        }
        assertThat(detector.next(Snapshot.empty(99 * QUARTER, city.deviceCount()))).isNotNull();
    }

    @Test
    void aHealthyTownRaisesNothing() {
        assertThat(run(90, d -> true, (w, s) -> {
        })).isEmpty();
    }

    @Test
    void findsAMeterThatRepeatsItself() {
        int meter = firstElectric();
        only(run(60, d -> true, (w, s) -> {
            if (w >= 30) {
                s.add(meter, 420, 5_000, 0);
            }
        }), Anomaly.STUCK, meter);
    }

    @Test
    void findsASpike() {
        int meter = firstElectric();
        only(run(60, d -> true, (w, s) -> {
            if (w == 40) {
                s.add(meter, 24_000, s.register()[meter], 0);
            }
        }), Anomaly.SPIKE, meter);
    }

    @Test
    void findsSwappedWiringButNotSunshine() {
        int meter = firstElectric();
        only(run(80, d -> true, (w, s) -> {
            if (w >= 40) {
                s.add(meter, -400, s.register()[meter] + w, 0);
            }
        }), Anomaly.SWAPPED, meter);
        int solar = java.util.stream.IntStream.range(0, city.meterCount()).filter(city::registeredSolar).findFirst()
                .orElseThrow();
        // 08:00 to 18:00: registered panels may export all day.
        assertThat(run(40, d -> true, (w, s) -> {
            if (w >= 20) {
                s.add(solar, -900, s.register()[solar] + w, 0);
            }
        })).isEmpty();
    }

    @Test
    void findsADyingBattery() {
        int meter = firstWater();
        only(run(60, d -> true, (w, s) -> {
            if (w >= 30) {
                s.add(meter, s.rate()[meter], s.register()[meter], 3600 - (w - 30) * 30);
            }
        }), Anomaly.BATTERY, meter);
    }

    @Test
    void oneSilentGatewayIsOneFindingNotOnePerMeter() {
        List<Finding> findings = run(60, d -> true, (w, s) -> {
            if (w >= 30) {
                for (int d = 0; d < city.meterCount(); d++) {
                    if (city.gatewayOf(d) == 1) {
                        s.present().clear(d);
                    }
                }
            }
        });
        only(findings, Anomaly.GATEWAY, 1);
        // And the missing block must not be mistaken for theft or a leak.
        assertThat(findings).hasSizeLessThanOrEqualTo(30);
    }

    @Test
    void findsElectricityThatTheFeederDeliversButNoMeterReports() {
        int feeder = city.feederDevice(1);
        only(run(60, d -> true, (w, s) -> {
            if (w >= 30) {
                s.add(feeder, (int) (s.rate()[feeder] * 1.05), w, 0);
            }
        }), Anomaly.THEFT, 1);
    }

    @Test
    void findsWaterThatTheInletDeliversButNoMeterReports() {
        int inlet = city.inletDevice(0);
        only(run(90, d -> true, (w, s) -> {
            if (w >= 40) {
                s.add(inlet, s.rate()[inlet] + 2_500, w, 0);
            }
        }), Anomaly.LEAK, 0);
    }
}
