package dev.karadurmus.metergrid.sim;

import dev.karadurmus.metergrid.city.BuildingType;
import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.city.MeterKind;

/**
 * What a healthy meter measures: a daily curve shaped by the kind of household behind it, the weather and ordinary
 * chance. Some behaviour is deliberately awkward for a detector without being a fault: empty flats, cars that charge
 * at full power, a few quick top-ups at twice that, and home batteries nobody registered that feed the grid at night.
 */
final class LoadModel {

    private enum Household {
        FAMILY, SINGLE, NIGHT_SHIFT, CAR_OWNER, VACANT, SHOP
    }

    private final long seed;
    private final City city;

    LoadModel(long seed, City city) {
        this.seed = seed;
        this.city = city;
    }

    private Household household(int device) {
        int building = city.buildingOf(device);
        if (city.buildings().get(building).type() == BuildingType.SHOP) {
            return Household.SHOP;
        }
        double r = Noise.of(seed, device, 0, 1);
        return r < 0.46 ? Household.FAMILY : r < 0.83 ? Household.SINGLE : r < 0.91 ? Household.NIGHT_SHIFT
                : r < 0.95 ? Household.CAR_OWNER : Household.VACANT;
    }

    private static double bump(double hour, double centre, double width) {
        double d = Math.abs(hour - centre);
        d = Math.min(d, 24 - d);
        return Math.exp(-d * d / (2 * width * width));
    }

    /** Outside temperature in degrees: cold nights, mild afternoons, a little different every day. */
    double temperature(long millis) {
        double hour = Math.floorMod(millis, 86_400_000L) / 3_600_000.0;
        long day = Math.floorDiv(millis, 86_400_000L);
        return 7 + 6 * Math.cos((hour - 15) / 24 * 2 * Math.PI) + 3 * Noise.gauss(seed, day, 0, 2);
    }

    /** Watts for an electricity meter, litres per hour for a water meter, in the interval starting at {@code millis}. */
    int rate(int device, long interval, long millis) {
        double hour = Math.floorMod(millis, 86_400_000L) / 3_600_000.0;
        return city.kind(device) == MeterKind.WATER ? water(device, interval, hour)
                : electricity(device, interval, millis, hour);
    }

    private int electricity(int device, long interval, long millis, double hour) {
        Household household = household(device);
        double scale = 0.7 + 0.7 * Noise.of(seed, device, 0, 3);
        double noise = Math.exp(0.22 * Noise.gauss(seed, device, interval, 4));
        double heating = Math.max(0, 12 - temperature(millis)) * 28;
        double watts = switch (household) {
            case FAMILY -> 120 + 700 * bump(hour, 7.5, 1.1) + 300 * bump(hour, 13, 2) + 1100 * bump(hour, 19.5, 1.8)
                    + heating * bump(hour, 21, 5);
            case SINGLE -> 70 + 350 * bump(hour, 7, 0.9) + 650 * bump(hour, 20.5, 1.9) + heating * 0.6 * bump(hour, 21, 4);
            case NIGHT_SHIFT -> 90 + 600 * bump(hour, 15, 1.5) + 450 * bump(hour, 2, 2.5) + heating * 0.5;
            case CAR_OWNER -> 110 + 500 * bump(hour, 7.5, 1.1) + 900 * bump(hour, 19, 1.8) + heating * bump(hour, 21, 5);
            case VACANT -> 4 + 3 * Noise.of(seed, device, 0, 5);
            case SHOP -> hour >= 8 && hour < 20 ? 1800 + 900 * bump(hour, 13, 3) + heating : 160;
        };
        if (household != Household.VACANT) {
            watts *= scale * noise;
            // A kettle, an oven, a washing machine.
            if (Noise.of(seed, device, interval, 6) < 0.035) {
                watts += 1200 + 2000 * Noise.of(seed, device, interval, 7);
            }
        }
        if (household == Household.CAR_OWNER && charging(device, interval, hour)) {
            watts += Noise.of(seed, device, 0, 8) < 0.6 ? 7400 : 11000;
        }
        if (household == Household.CAR_OWNER && quickTopUp(device, interval, hour)) {
            watts += 22_000;
        }
        // A home battery the utility was never told about, discharging in the evening.
        if (household == Household.FAMILY && Noise.of(seed, device, 0, 19) < 0.0006 && hour >= 19 && hour < 23) {
            watts = -1_500 - 300 * Noise.of(seed, device, interval, 20);
        }
        if (city.registeredSolar(device)) {
            double sun = Math.max(0, Math.cos((hour - 12.5) / 11 * Math.PI));
            double sky = 0.35 + 0.65 * Noise.of(seed, Math.floorDiv(millis, 3_600_000L), 0, 9);
            watts -= 3800 * sun * sky * (0.6 + 0.4 * Noise.of(seed, device, 0, 10));
        }
        return (int) Math.round(watts);
    }

    /** Some evenings the car is plugged in for a few hours. */
    private boolean charging(int device, long interval, double hour) {
        long day = interval / 96;
        double begin = 18 + 5 * Noise.of(seed, device, day, 11);
        double length = 1.5 + 2.5 * Noise.of(seed, device, day, 12);
        double since = (hour - begin + 24) % 24;
        return Noise.of(seed, device, day, 13) < 0.45 && since < length;
    }

    /** Rarely, a fast charger is used for a quarter of an hour. */
    private boolean quickTopUp(int device, long interval, double hour) {
        return hour >= 17 && hour < 22 && Noise.of(seed, device, interval, 21) < 0.0006;
    }

    private int water(int device, long interval, double hour) {
        if (household(device) == Household.VACANT) {
            return 0;
        }
        double use = 0.04 + 0.5 * bump(hour, 7.5, 1.1) + 0.2 * bump(hour, 13, 2.5) + 0.42 * bump(hour, 20, 1.8);
        // Water comes in bursts: most quarters of an hour at night have none at all.
        if (Noise.of(seed, device, interval, 14) > Math.min(0.95, use * 1.4)) {
            return 0;
        }
        double litres = (household(device) == Household.SHOP ? 90 : 45)
                * Math.exp(0.6 * Noise.gauss(seed, device, interval, 15));
        return (int) Math.round(litres);
    }

    /** Millivolts of a healthy water meter's battery. Cold nights pull it down; a few old ones sit low. */
    int battery(int device, long millis) {
        double nominal = Noise.of(seed, device, 0, 16) < 0.004 ? 3230 : 3560 + 90 * Noise.of(seed, device, 0, 17);
        double cold = Math.max(0, 6 - temperature(millis)) * 9;
        return (int) Math.round(nominal - cold + 8 * Noise.gauss(seed, device, millis / 900_000, 18));
    }
}
