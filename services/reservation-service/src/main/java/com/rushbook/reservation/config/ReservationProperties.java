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
        @NotNull @Valid Expiry expiry,
        @NotNull @Valid Gate gate) {

    /**
     * @param enabled      run the expiry poller in this instance (false in tests, which call ExpiryService directly)
     * @param pollInterval delay between the end of one poll and the start of the next
     * @param batchSize    max candidates per poll
     * @param grace        extra time after expires_at, so in-flight payment callbacks land first (§9.2)
     */
    public record Expiry(
            boolean enabled,
            @NotNull Duration pollInterval,
            @Min(1) @Max(5000) int batchSize,
            @NotNull Duration grace) {
    }

    /**
     * Redis seat gate (design doc §5.2, §11). Redis only gates; MySQL decides.
     *
     * @param seatKeyGrace   seat key TTL is {@code expires_at + seatKeyGrace}: a backstop, never shorter than the hold
     * @param idempotencyTtl TTL of the {@code idem:} fast-path key
     */
    public record Gate(
            @NotNull Duration seatKeyGrace,
            @NotNull Duration idempotencyTtl) {
    }
}
