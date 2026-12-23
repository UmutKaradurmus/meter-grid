package dev.karadurmus.metergrid.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import dev.karadurmus.metergrid.city.City;

@Configuration
public class CityConfiguration {

    @Bean
    City city(GridProperties properties) {
        return City.generate(properties.citySeed(), properties.districts(), properties.buildingsPerDistrict());
    }
}
