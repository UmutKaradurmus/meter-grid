package dev.karadurmus.metergrid.api;

import java.util.List;

import dev.karadurmus.metergrid.city.Building;
import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.city.District;

/**
 * The registry, compact enough to embed in a recording: each building is {@code [x, y, type, floors]} in id order,
 * {@link City#BUILDINGS_PER_DISTRICT} per district.
 */
public record CityView(List<District> districts, int[][] buildings, int meters, int devices, int gateways) {

    static CityView of(City city) {
        int[][] buildings = new int[city.buildings().size()][];
        for (Building b : city.buildings()) {
            buildings[b.id()] = new int[] { b.x(), b.y(), b.type().ordinal(), b.floors() };
        }
        return new CityView(city.districts(), buildings, city.meterCount(), city.deviceCount(), city.gatewayCount());
    }
}
