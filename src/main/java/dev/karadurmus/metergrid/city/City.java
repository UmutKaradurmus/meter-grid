package dev.karadurmus.metergrid.city;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * The utility's registry: which meters exist, where they are and which gateway hears them. It is derived from a seed,
 * so the server and the simulator build the same registry without talking to each other. It holds nothing about
 * behaviour or faults.
 */
public final class City {

    public static final int DISTRICTS = 12;
    public static final int BLOCK_COLUMNS = 20;
    public static final int BLOCK_ROWS = 10;
    public static final int BUILDINGS_PER_DISTRICT = BLOCK_COLUMNS * BLOCK_ROWS;
    /** Each gateway hears a 5 by 5 block of buildings. */
    public static final int GATEWAYS_PER_DISTRICT = 8;

    private static final List<String> NAMES = List.of("Alder Hill", "Brookside", "Cedar Quay", "Dunmore",
            "Eastfield", "Fernley", "Gullwing", "Harbour Row", "Ivy Cross", "Juniper Park", "Kestrel Rise",
            "Larkmead");

    private final List<District> districts;
    private final List<Building> buildings;
    private final int[] buildingOfDevice;
    private final BitSet solar = new BitSet();
    private final int meterCount;

    private City(List<District> districts, List<Building> buildings, long seed) {
        this.districts = List.copyOf(districts);
        this.buildings = List.copyOf(buildings);
        Building last = buildings.getLast();
        this.meterCount = last.firstDevice() + last.meters();
        this.buildingOfDevice = new int[meterCount];
        Random random = new Random(seed * 31 + 7);
        for (Building building : buildings) {
            for (int i = 0; i < building.meters(); i++) {
                buildingOfDevice[building.firstDevice() + i] = building.id();
            }
            // Rooftop solar is registered with the utility, so the detector may know about it.
            if (building.type() == BuildingType.HOUSE && random.nextDouble() < 0.12) {
                solar.set(building.firstDevice());
            }
        }
    }

    public static City generate(long seed) {
        return generate(seed, DISTRICTS, BUILDINGS_PER_DISTRICT);
    }

    /** A smaller town with the same structure, for tests. */
    public static City generate(long seed, int districtCount, int buildingsPerDistrict) {
        Random random = new Random(seed);
        List<District> districts = new ArrayList<>();
        List<Building> buildings = new ArrayList<>();
        int device = 0;
        for (int d = 0; d < districtCount; d++) {
            districts.add(new District(d, NAMES.get(d % NAMES.size()), d % 4, d / 4));
            List<BuildingType> mix = new ArrayList<>(buildingsPerDistrict);
            for (int i = 0; i < buildingsPerDistrict; i++) {
                int share = i * 200 / buildingsPerDistrict;
                mix.add(share < 70 ? BuildingType.APARTMENT : share < 90 ? BuildingType.SHOP : BuildingType.HOUSE);
            }
            Collections.shuffle(mix, random);
            for (int i = 0; i < buildingsPerDistrict; i++) {
                int x = i % BLOCK_COLUMNS;
                int y = i / BLOCK_COLUMNS;
                int gateway = d * GATEWAYS_PER_DISTRICT + y / 5 * 4 + x / 5;
                BuildingType type = mix.get(i);
                int floors = switch (type) {
                    case APARTMENT -> 4 + random.nextInt(6);
                    case SHOP -> 1 + random.nextInt(2);
                    case HOUSE -> 1 + random.nextInt(3);
                };
                Building building = new Building(buildings.size(), d, gateway, x, y, type, floors, device);
                buildings.add(building);
                device += building.meters();
            }
        }
        return new City(districts, buildings, seed);
    }

    public List<District> districts() {
        return districts;
    }

    public List<Building> buildings() {
        return buildings;
    }

    /** Meters inside buildings; their ids are {@code 0 .. meterCount() - 1}. */
    public int meterCount() {
        return meterCount;
    }

    /** Meters plus one feeder and one inlet per district. */
    public int deviceCount() {
        return meterCount + 2 * districts.size();
    }

    public int gatewayCount() {
        return districts.size() * GATEWAYS_PER_DISTRICT;
    }

    public int feederDevice(int district) {
        return meterCount + 2 * district;
    }

    public int inletDevice(int district) {
        return meterCount + 2 * district + 1;
    }

    public MeterKind kind(int device) {
        if (device >= meterCount) {
            return (device - meterCount) % 2 == 0 ? MeterKind.FEEDER : MeterKind.INLET;
        }
        Building building = buildings.get(buildingOfDevice[device]);
        return device - building.firstDevice() < building.type().electricMeters() ? MeterKind.ELECTRIC
                : MeterKind.WATER;
    }

    /** The building of a meter; parents have none and give -1. */
    public int buildingOf(int device) {
        return device >= meterCount ? -1 : buildingOfDevice[device];
    }

    public int districtOf(int device) {
        return device >= meterCount ? (device - meterCount) / 2 : buildings.get(buildingOfDevice[device]).district();
    }

    /** Parents report through the first gateway of their district. */
    public int gatewayOf(int device) {
        return device >= meterCount ? districtOf(device) * GATEWAYS_PER_DISTRICT
                : buildings.get(buildingOfDevice[device]).gateway();
    }

    public boolean registeredSolar(int device) {
        return solar.get(device);
    }
}
