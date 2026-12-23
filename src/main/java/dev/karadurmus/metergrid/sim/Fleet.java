package dev.karadurmus.metergrid.sim;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import dev.karadurmus.metergrid.city.Anomaly;
import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.city.MeterKind;
import dev.karadurmus.metergrid.evaluation.Fault;
import dev.karadurmus.metergrid.reading.Reading;

/**
 * All the devices. {@link #interval(long)} turns one reporting interval into the messages the gateways will hear,
 * including everything that goes wrong on the way: radio loss, repeats, delays and wrong clocks. A meter's sequence
 * number is the index of the interval, so it is unique per device and a gap means a reading that never arrived.
 */
final class Fleet {

    private static final double REPEATED = 0.005;
    private static final double DELAYED = 0.01;
    private static final double VERY_DELAYED = 0.0004;
    private static final double RADIO_LOSS = 0.001;
    private static final long HOUR = 3_600_000L;

    private final long seed;
    private final City city;
    private final LoadModel load;
    private final FaultPlan faults;
    private final long startMillis;
    private final long intervalMillis;
    private final double[] register;
    private final int[] frozenRate;
    private final long[] frozenRegister;
    private final boolean[] frozen;

    /** What one interval produced: messages in the order they are heard and the readings the radio lost. */
    record Interval(List<Emission> heard, int produced, int lost) {
    }

    Fleet(long seed, City city, FaultPlan faults, long startMillis, long intervalMillis) {
        this.seed = seed;
        this.city = city;
        this.load = new LoadModel(seed, city);
        this.faults = faults;
        this.startMillis = startMillis;
        this.intervalMillis = intervalMillis;
        register = new double[city.deviceCount()];
        frozenRate = new int[city.meterCount()];
        frozenRegister = new long[city.meterCount()];
        frozen = new boolean[city.meterCount()];
        for (int d = 0; d < register.length; d++) {
            register[d] = 1_000 + 4_000_000 * Noise.of(seed, d, 0, 30);
        }
    }

    /**
     * Plays the first {@code intervals} again, on a fleet that has played nothing yet. The town is deterministic, so
     * this restores every register and frozen meter. Returns the messages still on their way at {@code after}.
     */
    List<Emission> replay(long intervals, long after) {
        List<Emission> onTheWay = new ArrayList<>();
        for (long k = 0; k < intervals; k++) {
            for (Emission e : interval(k).heard()) {
                if (e.reading().gatewayMillis() > after) {
                    onTheWay.add(e);
                }
            }
        }
        return onTheWay;
    }

    Interval interval(long k) {
        long from = startMillis + k * intervalMillis;
        double hours = intervalMillis / (double) HOUR;
        int districts = city.districts().size();
        double[] electricity = new double[districts];
        double[] water = new double[districts];
        List<Emission> heard = new ArrayList<>(city.deviceCount() + city.deviceCount() / 50);
        int lost = 0;

        for (int d = 0; d < city.meterCount(); d++) {
            MeterKind kind = city.kind(d);
            long at = from + (long) (Noise.of(seed, d, 0, 31) * intervalMillis);
            int rate = load.rate(d, k, at);
            int district = city.districtOf(d);
            Fault fault = faults.of(d, at);
            // The parents measure what really flows; what follows changes only what the meter claims.
            double flowing = rate;
            if (fault != null && fault.type() == Anomaly.SWAPPED) {
                flowing = Math.abs(rate);
            }
            (kind == MeterKind.WATER ? water : electricity)[district] += flowing;
            register[d] += Math.max(0, rate) * hours;

            int reported = rate;
            long counter = (long) register[d];
            int millivolts = kind == MeterKind.WATER ? load.battery(d, at) : 0;
            if (faults.tamperedAt(d, at)) {
                reported = (int) Math.round(rate * FaultPlan.TAMPERED);
            }
            double loss = RADIO_LOSS;
            if (fault != null) {
                switch (fault.type()) {
                    case STUCK -> {
                        if (!frozen[d]) {
                            frozen[d] = true;
                            frozenRate[d] = reported;
                            frozenRegister[d] = counter;
                        }
                        reported = frozenRate[d];
                        counter = frozenRegister[d];
                    }
                    case SPIKE -> {
                        if (Noise.of(seed, d, k, 32) < 0.25) {
                            reported = 11_000 + (int) (19_000 * Noise.of(seed, d, k, 33));
                            // Half of the faulty meters also count the phantom surge into their register.
                            if (Noise.of(seed, d, 0, 43) < 0.5) {
                                register[d] += (reported - rate) * hours;
                                counter = (long) register[d];
                            }
                        }
                    }
                    case SWAPPED -> reported = -Math.abs(reported);
                    case BATTERY -> {
                        double drained = Math.min(1, (at - fault.fromMillis()) / (double) (10 * HOUR));
                        millivolts -= (int) (650 * drained);
                        loss += 0.3 * drained;
                    }
                    default -> throw new IllegalStateException("not a meter fault: " + fault.type());
                }
            }
            if (faults.gatewayDown(city.gatewayOf(d), at) || Noise.of(seed, d, k, 34) < loss) {
                lost++;
                continue;
            }
            hear(heard, d, k, at, counter, reported, millivolts);
        }
        for (int district = 0; district < districts; district++) {
            long at = from + intervalMillis / 2;
            double losses = 1.04 + 0.004 * Noise.gauss(seed, district, k, 35);
            parent(heard, city.feederDevice(district), k, at, electricity[district] * losses, hours);
            double drips = 1.05 + 0.02 * Noise.gauss(seed, district, k, 36);
            double inflow = water[district] * drips + faults.leak(district, at) + flushing(district, at);
            parent(heard, city.inletDevice(district), k, at, inflow, hours);
        }
        heard.sort(Comparator.comparingLong(e -> e.reading().gatewayMillis()));
        return new Interval(heard, city.deviceCount(), lost);
    }

    /**
     * Once a night the utility flushes the hydrants of one district, between two and four: unmetered, legitimate and
     * indistinguishable from a sudden leak by the numbers alone.
     */
    private double flushing(int district, long at) {
        long day = Math.floorDiv(at, 24 * HOUR);
        long hour = Math.floorMod(at, 24 * HOUR) / HOUR;
        boolean here = district == (int) (Noise.of(seed, day, 0, 44) * city.districts().size());
        return here && hour >= 2 && hour < 4 && Math.floorMod(day, 2) == 0 ? 3_500 : 0;
    }

    private void parent(List<Emission> heard, int device, long k, long at, double rate, double hours) {
        register[device] += Math.max(0, rate) * hours;
        heard.add(new Emission(city.gatewayOf(device),
                new Reading(device, k, at, at, (long) register[device], (int) Math.round(rate), 0, 0), false));
    }

    private void hear(List<Emission> heard, int d, long k, long at, long counter, int rate, int millivolts) {
        // Meter clocks are a minute or two off; a few are off by half an hour.
        double clock = Noise.of(seed, d, 0, 37);
        long drift = (long) ((Noise.of(seed, d, 0, 38) - 0.5) * (clock < 0.002 ? 60 : 4) * 60_000);
        double r = Noise.of(seed, d, k, 39);
        long delay = (long) (2_000 * Noise.of(seed, d, k, 40));
        if (r < VERY_DELAYED) {
            delay += 7 * HOUR + (long) (3 * HOUR * Noise.of(seed, d, k, 41));
        } else if (r < VERY_DELAYED + DELAYED) {
            delay += HOUR + (long) (3 * HOUR * Noise.of(seed, d, k, 41));
        }
        Reading reading = new Reading(d, k, at + drift, at + delay, counter, rate, millivolts, 0);
        heard.add(new Emission(city.gatewayOf(d), reading, false));
        if (Noise.of(seed, d, k, 42) < REPEATED) {
            Reading again = new Reading(d, k, at + drift, at + delay + 30_000, counter, rate, millivolts, 0);
            heard.add(new Emission(city.gatewayOf(d), again, true));
        }
    }
}
