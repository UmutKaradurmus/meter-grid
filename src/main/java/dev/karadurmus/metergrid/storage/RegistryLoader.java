package dev.karadurmus.metergrid.storage;

import java.io.IOException;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

import org.postgresql.PGConnection;

import dev.karadurmus.metergrid.city.City;

/** Writes the generated registry into the {@code meter} table, once. */
public final class RegistryLoader {

    private RegistryLoader() {
    }

    public static void load(DataSource dataSource, City city) throws SQLException, IOException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            try (ResultSet rows = statement.executeQuery("SELECT count(*) FROM meter")) {
                rows.next();
                if (rows.getInt(1) == city.deviceCount()) {
                    return;
                }
                if (rows.getInt(1) != 0) {
                    throw new IllegalStateException("the database holds a different city; remove its volume");
                }
            }
            StringBuilder csv = new StringBuilder();
            for (int device = 0; device < city.deviceCount(); device++) {
                csv.append(device).append(',').append(city.buildingOf(device)).append(',')
                        .append(city.districtOf(device)).append(',').append(city.gatewayOf(device)).append(',')
                        .append(city.kind(device).ordinal()).append('\n');
            }
            connection.unwrap(PGConnection.class).getCopyAPI().copyIn("COPY meter FROM STDIN WITH (FORMAT csv)",
                    new StringReader(csv.toString()));
            // Plans that join the registry must know its size from the first second, not after autovacuum got round to it.
            statement.execute("ANALYZE meter");
        }
    }
}
