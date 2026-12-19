package com.rushbook.reservation.exception;

/**
 * Stable error codes returned in the {@code code} field of every Problem Details body (design doc §14.1).
 * Clients branch on the code, never on the human-readable detail text.
 */
public enum ErrorCode {
    VALIDATION_FAILED(400, "Request validation failed"),
    RESERVATION_NOT_FOUND(404, "Reservation not found"),
    EVENT_NOT_FOUND(404, "Event not found"),
    SEAT_UNAVAILABLE(409, "One or more seats are not available"),
    ACTIVE_HOLD_EXISTS(409, "You already hold seats for this event"),
    INVALID_RESERVATION_STATE(409, "Reservation is not in a state that allows this action"),
    INVALID_SEAT_SELECTION(422, "Invalid seat selection"),
    IDEMPOTENCY_CONFLICT(422, "Idempotency-Key was already used with a different request"),
    INTERNAL_ERROR(500, "Internal error"),
    INVENTORY_UNAVAILABLE(503, "Inventory temporarily unavailable");

    private final int httpStatus;
    private final String title;

    ErrorCode(int httpStatus, String title) {
        this.httpStatus = httpStatus;
        this.title = title;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String title() {
        return title;
    }
}
