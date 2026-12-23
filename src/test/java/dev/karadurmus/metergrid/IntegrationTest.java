package dev.karadurmus.metergrid;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;

import dev.karadurmus.metergrid.city.City;

/**
 * The server against the same images compose uses, with a town of two districts. One pair of containers and one
 * Spring context serve every subclass. Windows are closed by the tests themselves, so nothing moves behind their back.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "grid.districts=2", "grid.buildings-per-district=25", "grid.server.consumers=2",
        "grid.server.receive-maximum=400", "grid.server.writers=2", "grid.server.batch-size=500",
        "grid.server.retention=400d", "grid.server.close-every=1h" })
public abstract class IntegrationTest {

    /** The broker discards past this many waiting messages; small so that a test can get there. */
    protected static final int BROKER_QUEUE = 3_000;

    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse(Images.POSTGRES).asCompatibleSubstituteFor("postgres"));

    private static final GenericContainer<?> MOSQUITTO = new GenericContainer<>(
            DockerImageName.parse(Images.MOSQUITTO))
            .withExposedPorts(1883)
            .withCopyFileToContainer(MountableFile.forClasspathResource("mosquitto-test.conf"),
                    "/mosquitto/config/mosquitto.conf")
            .waitingFor(Wait.forListeningPort());

    static {
        POSTGRES.withCommand("postgres", "-c", "fsync=off").start();
        MOSQUITTO.start();
    }

    /** The server reaches the broker through this; tests that must not be cut off go straight to the broker. */
    static final Proxy PROXY = new Proxy(MOSQUITTO.getHost(), MOSQUITTO.getMappedPort(1883));

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("grid.mqtt.host", () -> "127.0.0.1");
        registry.add("grid.mqtt.port", PROXY::port);
    }

    protected static Mqtt5AsyncClient broker(String identifier) {
        return MqttClient.builder().useMqttVersion5().identifier(identifier).serverHost(MOSQUITTO.getHost())
                .serverPort(MOSQUITTO.getMappedPort(1883)).buildAsync();
    }

    protected static void publish(Mqtt5AsyncClient client, String topic, byte[] payload, boolean retain) {
        client.publishWith().topic(topic).payload(payload).qos(MqttQos.AT_LEAST_ONCE).retain(retain).send().join();
    }

    @Autowired
    protected DataSource dataSource;

    @Autowired
    protected City city;

    @BeforeEach
    void emptyTables() throws SQLException {
        execute("TRUNCATE reading, late_reading, usage_minute, usage_quarter, usage_day, dirty_minute, rejected, "
                + "ingest_ledger, alarm, reading_identity, gateway_flow");
        execute("UPDATE window_state SET closed_until = NULL, rolled_until = NULL, detected_until = NULL");
    }

    protected void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    protected long number(String sql) {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                var rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getLong(1);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    protected static void await(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("still waiting for " + what);
            }
            sleep(50);
        }
    }

    protected static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
