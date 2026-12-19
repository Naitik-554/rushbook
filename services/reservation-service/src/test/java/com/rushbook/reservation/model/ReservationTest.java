package com.rushbook.reservation.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class ReservationTest {

    static final UUID EVENT = UUID.randomUUID();

    @Test
    void holdSeats_twoSeats_sumsSnapshotPricesAndStartsHeld() {
        Instant now = Instant.parse("2026-12-19T10:00:00Z");

        Reservation r = Reservation.holdSeats(UUID.randomUUID(), UUID.randomUUID(), EVENT,
                List.of(seat(250_000, "INR"), seat(150_000, "INR")), "key-1", now, Duration.ofMinutes(5));

        assertThat(r.status()).isEqualTo(ReservationStatus.HELD);
        assertThat(r.type()).isEqualTo(ReservationType.SEAT);
        assertThat(r.scopeId()).isEqualTo(EVENT);
        assertThat(r.quantity()).isEqualTo(2);
        assertThat(r.amountMinor()).isEqualTo(400_000);
        assertThat(r.currency()).isEqualTo("INR");
        assertThat(r.expiresAt()).isEqualTo(Instant.parse("2026-12-19T10:05:00Z"));
        assertThat(r.releaseReason()).isNull();
    }

    @Test
    void holdSeats_nanosecondClock_truncatesToMicrosForDatetime6() {
        Instant now = Instant.parse("2026-12-19T10:00:00.123456789Z");

        Reservation r = Reservation.holdSeats(UUID.randomUUID(), UUID.randomUUID(), EVENT,
                List.of(seat(100, "INR")), "k", now, Duration.ofMinutes(5));

        assertThat(r.createdAt()).isEqualTo(Instant.parse("2026-12-19T10:00:00.123456Z"));
        assertThat(r.expiresAt()).isEqualTo(Instant.parse("2026-12-19T10:05:00.123456Z"));
    }

    @Test
    void holdSeats_mixedCurrencies_throws() {
        assertThatThrownBy(() -> Reservation.holdSeats(UUID.randomUUID(), UUID.randomUUID(), EVENT,
                List.of(seat(100, "INR"), seat(100, "USD")), "k", Instant.now(), Duration.ofMinutes(5)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void holdSeats_amountOverflow_throwsInsteadOfWrapping() {
        assertThatThrownBy(() -> Reservation.holdSeats(UUID.randomUUID(), UUID.randomUUID(), EVENT,
                List.of(seat(Long.MAX_VALUE, "INR"), seat(1, "INR")), "k", Instant.now(), Duration.ofMinutes(5)))
                .isInstanceOf(ArithmeticException.class);
    }

    static Seat seat(long price, String currency) {
        return new Seat(EVENT, UUID.randomUUID(), "A", "A", "1", price, currency, SeatStatus.AVAILABLE, null);
    }
}
