package dev.karadurmus.metergrid.api;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import javax.sql.DataSource;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;

import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.city.MeterKind;
import dev.karadurmus.metergrid.window.RollupStore;

/** Reads what the views need from the rollups. */
@Repository
@Profile("!sim")
public class FrameStore {

    private final DataSource dataSource;
    private final City city;

    public FrameStore(DataSource dataSource, City city) {
        this.dataSource = dataSource;
        this.city = city;
    }

    /** {@code time} is the start of an interval, {@code rate} watts or litres per hour, {@code battery} millivolts. */
    public record Point(long time, int rate, long register, int battery) {
    }

    public Frame frame(long quarterStart) throws SQLException {
        byte[] levels = new byte[city.buildings().size()];
        double[][] districts = new double[city.districts().size()][4];
        Timestamp from = new Timestamp(quarterStart);
        try (Connection connection = dataSource.getConnection()) {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT building, kind, readings, rate_sum FROM usage_quarter WHERE quarter = ?")) {
                select.setTimestamp(1, from);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        int building = rows.getInt(1);
                        boolean water = rows.getInt(2) == MeterKind.WATER.ordinal();
                        int district = city.buildings().get(building).district();
                        double sum = rows.getLong(4);
                        districts[district][water ? 3 : 1] += sum / 1000;
                        if (!water) {
                            levels[building] = (byte) Frame.level(Math.max(0, sum) / rows.getInt(3));
                        }
                    }
                }
            }
            try (PreparedStatement select = connection.prepareStatement("""
                    SELECT DISTINCT ON (device) device, rate FROM reading
                     WHERE ts >= ? AND ts < ? AND device >= ? ORDER BY device, ts DESC""")) {
                select.setTimestamp(1, from);
                select.setTimestamp(2, new Timestamp(quarterStart + RollupStore.QUARTER_MILLIS));
                select.setInt(3, city.meterCount());
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        int device = rows.getInt(1);
                        districts[city.districtOf(device)][city.kind(device) == MeterKind.INLET ? 2 : 0] =
                                rows.getInt(2) / 1000.0;
                    }
                }
            }
        }
        for (double[] district : districts) {
            for (int i = 0; i < district.length; i++) {
                district[i] = Math.round(district[i] * 10) / 10.0;
            }
        }
        return new Frame(quarterStart, Base64.getEncoder().encodeToString(levels), districts);
    }

    /** The stored readings of one device, oldest first. */
    public List<Point> series(int device, long fromMillis, long toMillis) throws SQLException {
        List<Point> points = new ArrayList<>();
        try (Connection connection = dataSource.getConnection(); PreparedStatement select = connection
                .prepareStatement("""
                        SELECT ts, rate, register, battery FROM reading
                         WHERE device = ? AND ts >= ? AND ts < ? ORDER BY ts LIMIT 2000""")) {
            select.setInt(1, device);
            select.setTimestamp(2, new Timestamp(fromMillis));
            select.setTimestamp(3, new Timestamp(toMillis));
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    points.add(new Point(rows.getTimestamp(1).getTime(), rows.getInt(2), rows.getLong(3),
                            rows.getInt(4)));
                }
            }
        }
        return points;
    }
}
