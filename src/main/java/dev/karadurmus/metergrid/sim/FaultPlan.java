package dev.karadurmus.metergrid.sim;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.function.IntPredicate;

import dev.karadurmus.metergrid.city.Anomaly;
import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.city.MeterKind;
import dev.karadurmus.metergrid.evaluation.Fault;

/**
 * The ground truth: what will go wrong, where and when. Only the simulator (and whoever scores the detector
 * afterwards) ever sees it. Some faults are deliberately small enough to be missed.
 */
final class FaultPlan {

    private static final long HOUR = 3_600_000L;
    /** Share of its true consumption that a tampered meter still reports. */
    static final double TAMPERED = 0.35;

    private final List<Fault> faults = new ArrayList<>();
    /** Extra litres per hour once a district's leak has grown to full size. */
    private final int[] leakSize;
    /** For each meter the index of its own fault, or -1. */
    private final int[] meterFault;
    private final int[] gatewayFault;
    /** Meters that under-report, with the fault they belong to. */
    private final int[] tampered;

    FaultPlan(long seed, City city, long fromMillis, long untilMillis, boolean enabled) {
        leakSize = new int[city.districts().size()];
        meterFault = new int[city.meterCount()];
        gatewayFault = new int[city.gatewayCount()];
        tampered = new int[city.meterCount()];
        Arrays.fill(meterFault, -1);
        Arrays.fill(gatewayFault, -1);
        Arrays.fill(tampered, -1);
        if (!enabled) {
            return;
        }
        Random random = new Random(seed * 101 + 13);
        BitSet used = new BitSet();
        double scale = city.meterCount() / 50_000.0;

        meterFaults(Anomaly.STUCK, count(40, scale), random, used, city, d -> true, fromMillis, untilMillis);
        meterFaults(Anomaly.SPIKE, count(30, scale), random, used, city,
                d -> city.kind(d) == MeterKind.ELECTRIC, fromMillis, untilMillis);
        meterFaults(Anomaly.SWAPPED, count(20, scale), random, used, city,
                d -> city.kind(d) == MeterKind.ELECTRIC, fromMillis, untilMillis);
        meterFaults(Anomaly.BATTERY, count(30, scale), random, used, city,
                d -> city.kind(d) == MeterKind.WATER, fromMillis, untilMillis);

        for (int i = 0; i < count(3, scale); i++) {
            int gateway = random.nextInt(city.gatewayCount());
            long begin = fromMillis + HOUR + random.nextInt(14) * HOUR;
            gatewayFault[gateway] = add(new Fault(Anomaly.GATEWAY, gateway, begin,
                    begin + (2 + random.nextInt(3)) * HOUR));
        }

        int districts = city.districts().size();
        List<Integer> order = new ArrayList<>();
        for (int d = 0; d < districts; d++) {
            order.add(d);
        }
        Collections.shuffle(order, random);
        int[] tamperedMeters = {260, 190, 70};
        for (int i = 0; i < Math.min(tamperedMeters.length, districts / 2); i++) {
            int district = order.get(i);
            long begin = fromMillis + HOUR + random.nextInt(8) * HOUR;
            int fault = add(new Fault(Anomaly.THEFT, district, begin, untilMillis));
            tamper(district, count(tamperedMeters[i], scale), fault, random, city);
        }
        int[] leaks = {4_200, 2_600, 1_100};
        for (int i = 0; i < Math.min(leaks.length, districts - districts / 2); i++) {
            int district = order.get(districts - 1 - i);
            // Leaks start in the evening before and grow for hours.
            long begin = fromMillis + random.nextInt(3) * HOUR;
            add(new Fault(Anomaly.LEAK, district, begin, untilMillis));
            leakSize[district] = (int) Math.round(leaks[i] * Math.min(1, scale * 4));
        }
    }

    private static int count(int atFullSize, double scale) {
        return Math.max(1, (int) Math.round(atFullSize * scale));
    }

    private int add(Fault fault) {
        faults.add(fault);
        return faults.size() - 1;
    }

    private void meterFaults(Anomaly type, int count, Random random, BitSet used, City city, IntPredicate eligible,
            long from, long until) {
        for (int i = 0; i < count;) {
            int device = random.nextInt(city.meterCount());
            if (used.get(device) || !eligible.test(device)) {
                continue;
            }
            used.set(device);
            long begin = from + HOUR + random.nextInt(12) * HOUR;
            long end = type == Anomaly.SPIKE ? begin + 4 * HOUR : until;
            meterFault[device] = add(new Fault(type, device, begin, end));
            i++;
        }
    }

    private void tamper(int district, int count, int fault, Random random, City city) {
        for (int i = 0; i < count;) {
            int device = random.nextInt(city.meterCount());
            if (city.districtOf(device) == district && city.kind(device) == MeterKind.ELECTRIC
                    && tampered[device] < 0) {
                tampered[device] = fault;
                i++;
            }
        }
    }

    List<Fault> faults() {
        return List.copyOf(faults);
    }

    /** The fault of this meter if it is active at {@code millis}, else {@code null}. */
    Fault of(int device, long millis) {
        return active(meterFault[device], millis);
    }

    boolean gatewayDown(int gateway, long millis) {
        return active(gatewayFault[gateway], millis) != null;
    }

    boolean tamperedAt(int device, long millis) {
        return active(tampered[device], millis) != null;
    }

    /** Litres per hour escaping in this district at {@code millis}; the pipe opens over eight hours. */
    int leak(int district, long millis) {
        for (Fault fault : faults) {
            if (fault.type() == Anomaly.LEAK && fault.subject() == district && millis >= fault.fromMillis()
                    && millis < fault.toMillis()) {
                return (int) (leakSize[district] * Math.min(1, (millis - fault.fromMillis()) / (double) (8 * HOUR)));
            }
        }
        return 0;
    }

    private Fault active(int index, long millis) {
        if (index < 0) {
            return null;
        }
        Fault fault = faults.get(index);
        return millis >= fault.fromMillis() && millis < fault.toMillis() ? fault : null;
    }
}
