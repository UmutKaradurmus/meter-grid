package dev.karadurmus.metergrid.sim;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.config.GridProperties;

/** The simulator as its own process: {@code --spring.profiles.active=sim}. */
@Configuration
@Profile("sim")
class SimRunner {

    @Bean(destroyMethod = "close")
    Simulator simulator(City city, GridProperties grid, SimProperties properties) {
        return new Simulator(city, grid, properties);
    }

    @Bean
    ApplicationRunner play(Simulator simulator) {
        return args -> Thread.ofPlatform().name("simulator").start(() -> simulator.run(() -> {
        }));
    }
}
