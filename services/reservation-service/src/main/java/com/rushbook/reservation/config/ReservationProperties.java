package com.rushbook.reservation.config;

import java.time.Duration;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Tunables of the reservation engine (design doc §9.2). Bound from {@code rushbook.reservation.*};
 * validated at startup so a bad value fails the boot instead of a request.
 */
@Validated
@ConfigurationProperties("rushbook.reservation")
public record ReservationProperties(
        @NotNull Duration holdDuration,
        @Min(1) @Max(6) int maxSeatsPerReservation,
        @NotNull @Valid Expiry expiry) {

    public record Expiry(
            @NotNull Duration pollInterval,
            @Min(1) @Max(5000) int batchSize,
            @NotNull Duration grace) {
    }
}
