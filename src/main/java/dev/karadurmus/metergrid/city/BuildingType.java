package dev.karadurmus.metergrid.city;

public enum BuildingType {
    HOUSE(1, 1), APARTMENT(45, 10), SHOP(5, 1);

    private final int electricMeters;
    private final int waterMeters;

    BuildingType(int electricMeters, int waterMeters) {
        this.electricMeters = electricMeters;
        this.waterMeters = waterMeters;
    }

    public int electricMeters() {
        return electricMeters;
    }

    public int waterMeters() {
        return waterMeters;
    }
}
