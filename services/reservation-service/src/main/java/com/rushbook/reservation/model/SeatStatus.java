package com.rushbook.reservation.model;

/** Seat-level status. A seat has no PAYMENT_PENDING: that is a reservation-level concept (§8.1). */
public enum SeatStatus {
    AVAILABLE,
    HELD,
    SOLD
}
