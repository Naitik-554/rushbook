package com.rushbook.reservation.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.rushbook.reservation.model.Reservation;
import com.rushbook.reservation.model.Seat;

/**
 * Result of a seat reservation. Also stored as JSON in {@code idempotency_keys.response_body}
 * and returned unchanged on replay, so it must round-trip through Jackson.
 */
public record ReservationResponse(
        UUID reservationId,
        String status,
        UUID eventId,
        List<ReservedSeat> seats,
        long amountMinor,
        String currency,
        Instant expiresAt) {

    public record ReservedSeat(UUID seatId, String section, String row, String seat, long priceMinor) {
    }

    public static ReservationResponse of(Reservation reservation, List<Seat> seats) {
        List<ReservedSeat> reserved = seats.stream()
                .map(s -> new ReservedSeat(s.seatId(), s.sectionId(), s.rowLabel(), s.seatLabel(), s.priceMinor()))
                .toList();
        return new ReservationResponse(reservation.id(), reservation.status().name(), reservation.scopeId(),
                reserved, reservation.amountMinor(), reservation.currency(), reservation.expiresAt());
    }
}
