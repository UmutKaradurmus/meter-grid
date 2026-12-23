package dev.karadurmus.metergrid.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.window.Watermarks;

@Configuration
@Profile("!sim")
public class ServerConfiguration {

    @Bean
    Watermarks watermarks(City city, ServerProperties properties) {
        return new Watermarks(city.gatewayCount(), properties.watermarkDelay().toMillis(),
                properties.sourceIdle().toMillis(), System::currentTimeMillis);
    }
}
