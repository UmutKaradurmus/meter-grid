package dev.karadurmus.metergrid.config;

import java.time.Duration;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** What both roles have to agree on. Durations named after event time are in simulated time. */
@ConfigurationProperties("grid")
@Validated
public record GridProperties(long citySeed, @DefaultValue("12") @Min(1) @Max(12) int districts,
        @DefaultValue("200") @Min(1) @Max(200) int buildingsPerDistrict, @NotNull @Valid Mqtt mqtt, @NotNull Duration interval) {

    public record Mqtt(@NotBlank String host, @Min(1) @Max(65535) int port) {
    }
}
