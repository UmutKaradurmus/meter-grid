package dev.karadurmus.metergrid;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/** One jar, two roles: the server, and with the {@code sim} profile the city's meters and gateways. */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class MeterGridApplication {

    public static void main(String[] args) {
        SpringApplication.run(MeterGridApplication.class, args);
    }
}
