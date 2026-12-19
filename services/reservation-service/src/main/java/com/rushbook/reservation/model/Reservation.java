package com.rushbook.reservation.model;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/** One row of {@code reservations} (design doc §5.1). Immutable: a state change is a new row version in MySQL. */
public record Reservation(
        UUID id,
        UUID userId,
        ReservationType type,
        UUID scopeId,
        int quantity,
        long amountMinor,
        String currency,
        ReservationStatus status,
        ReleaseReason releaseReason,
        UUID orderId,
        Instant expiresAt,
        String idempotencyKey,
        int version,
        Instant createdAt,
        Instant updatedAt) {

    /**
     * A new HELD seat reservation. The amount comes only from the server-side price snapshot of
     * each seat, never from the request.
     *
     * @param now current time; truncated to microseconds because DATETIME(6) stores microseconds
     *            (MySQL would round, and the value in the response would differ from the row)
     */
    public static Reservation holdSeats(UUID id, UUID userId, UUID eventId, List<Seat> seats,
                                        String idempotencyKey, Instant now, Duration holdDuration) {
        if (seats.isEmpty()) {
            throw new IllegalArgumentException("A seat reservation needs at least one seat");
        }
        String currency = seats.getFirst().currency();
        long amount = 0;
        for (Seat seat : seats) {
            if (!seat.currency().equals(currency)) {
                throw new IllegalStateException("Seats of one event must share a currency: "
                        + currency + " vs " + seat.currency());
            }
            amount = Math.addExact(amount, seat.priceMinor());   // overflow fails loudly, never wraps
        }
        Instant created = now.truncatedTo(ChronoUnit.MICROS);
        return new Reservation(id, userId, ReservationType.SEAT, eventId, seats.size(), amount, currency,
                ReservationStatus.HELD, null, null, created.plus(holdDuration), idempotencyKey, 0, created, created);
    }
}
