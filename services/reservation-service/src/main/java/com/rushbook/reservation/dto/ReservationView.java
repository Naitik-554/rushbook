package com.rushbook.reservation.dto;

import java.time.Instant;
import java.util.UUID;

import com.rushbook.reservation.model.Reservation;

/** Current state of a reservation, for GET /reservations/{id} and the release response. */
public record ReservationView(
        UUID reservationId,
        String status,
        String releaseReason,
        UUID eventId,
        int quantity,
        long amountMinor,
        String currency,
        Instant expiresAt) {

    public static ReservationView of(Reservation r) {
        return new ReservationView(r.id(), r.status().name(),
                r.releaseReason() == null ? null : r.releaseReason().name(),
                r.scopeId(), r.quantity(), r.amountMinor(), r.currency(), r.expiresAt());
    }
}
