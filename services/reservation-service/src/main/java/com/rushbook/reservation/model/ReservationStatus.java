package com.rushbook.reservation.model;

/**
 * Reservation lifecycle (design doc §8.1). Tracks inventory, not money: the order tracks money.
 *
 * <pre>
 * HELD ──checkout──► PAYMENT_PENDING ──OrderPaid──► CONFIRMED
 *  │                      │                            │
 *  └─expired/user─► RELEASED ◄─expired/cancelled─┘      └─refunded─► RELEASED
 * </pre>
 *
 * The database applies every transition as {@code UPDATE ... WHERE status = <expected>}; these
 * methods state the same rules in Java so they can be unit-tested and reused for validation.
 */
public enum ReservationStatus {
    HELD,
    PAYMENT_PENDING,
    CONFIRMED,
    RELEASED;

    public boolean canTransitionTo(ReservationStatus target) {
        return switch (this) {
            case HELD -> target == PAYMENT_PENDING || target == RELEASED;
            case PAYMENT_PENDING -> target == CONFIRMED || target == RELEASED;
            case CONFIRMED -> target == RELEASED;
            case RELEASED -> false;
        };
    }

    /** Which release reasons are legal from this status. */
    public boolean canReleaseWith(ReleaseReason reason) {
        return switch (this) {
            case HELD -> reason == ReleaseReason.EXPIRED || reason == ReleaseReason.USER_RELEASED;
            case PAYMENT_PENDING -> reason == ReleaseReason.EXPIRED
                    || reason == ReleaseReason.PAYMENT_FAILED
                    || reason == ReleaseReason.ORDER_CANCELLED;
            case CONFIRMED -> reason == ReleaseReason.REFUNDED;
            case RELEASED -> false;
        };
    }

    /** Active reservations hold inventory and count against "one active hold per user per event". */
    public boolean isActive() {
        return this == HELD || this == PAYMENT_PENDING;
    }
}
