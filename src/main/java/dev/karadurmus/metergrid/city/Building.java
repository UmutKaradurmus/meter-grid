package dev.karadurmus.metergrid.city;

/**
 * One building. Its meters have consecutive device ids starting at {@code firstDevice}: first the electricity
 * meters, then the water meters.
 */
public record Building(int id, int district, int gateway, int x, int y, BuildingType type, int floors,
        int firstDevice) {

    public int meters() {
        return type.electricMeters() + type.waterMeters();
    }
}
