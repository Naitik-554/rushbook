package com.rushbook.reservation.exception;

import com.rushbook.web.problem.ProblemCode;

/**
 * reservation-service's domain codes for the {@code code} field of Problem Details (design doc §14.1).
 * Shared codes live in libs: {@code VALIDATION_FAILED} and {@code INTERNAL_ERROR} (rushbook-web-common),
 * {@code IDEMPOTENCY_CONFLICT} (rushbook-idempotency).
 */
public enum ErrorCode implements ProblemCode {
    RESERVATION_NOT_FOUND(404, "Reservation not found"),
    EVENT_NOT_FOUND(404, "Event not found"),
    SEAT_UNAVAILABLE(409, "One or more seats are not available"),
    ACTIVE_HOLD_EXISTS(409, "You already hold seats for this event"),
    INVALID_RESERVATION_STATE(409, "Reservation is not in a state that allows this action"),
    INVALID_SEAT_SELECTION(422, "Invalid seat selection"),
    INVENTORY_UNAVAILABLE(503, "Inventory temporarily unavailable");

    private final int httpStatus;
    private final String title;

    ErrorCode(int httpStatus, String title) {
        this.httpStatus = httpStatus;
        this.title = title;
    }

    @Override
    public int httpStatus() {
        return httpStatus;
    }

    @Override
    public String title() {
        return title;
    }
}
