package dev.karadurmus.metergrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.io.ClassPathResource;

import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.sim.SimProperties;

/** The tests run against exactly what compose starts, and the test broker differs only where a test needs it. */
class ImagePinTest {

    @Test
    void composeUsesTheImagesTheTestsRunAgainst() throws IOException {
        assertThat(Files.readString(Path.of("compose.yaml"))).contains(Images.POSTGRES, Images.MOSQUITTO);
    }

    @Test
    void theBrokerQueueHoldsMoreThanAllGatewaysMayHaveOutstanding() throws IOException {
        long queue = Files.readAllLines(Path.of("docker/mosquitto.conf")).stream()
                .filter(l -> l.startsWith("max_queued_messages")).mapToLong(l -> Long.parseLong(l.split(" ")[1]))
                .findFirst().orElseThrow();
        // What all gateways together may have outstanding, from the settings they actually run with.
        int credit = new Binder(new MapConfigurationPropertySource()).bindOrCreate("grid.sim", SimProperties.class)
                .credit();
        var application = new YamlPropertiesFactoryBean();
        application.setResources(new ClassPathResource("application.yaml"));
        int citySeed = Integer.parseInt(application.getObject().getProperty("grid.city-seed"));
        assertThat(queue).isGreaterThan((long) credit * City.generate(citySeed).gatewayCount());
    }
}
