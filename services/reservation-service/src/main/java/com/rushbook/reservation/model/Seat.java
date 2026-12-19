package com.rushbook.reservation.model;

import java.util.UUID;

/** One row of {@code event_seats}: a seat of one event with its price snapshot. */
public record Seat(
        UUID eventId,
        UUID seatId,
        String sectionId,
        String rowLabel,
        String seatLabel,
        long priceMinor,
        String currency,
        SeatStatus status,
        UUID reservationId) {
}
