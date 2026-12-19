package com.rushbook.reservation.service;

import com.rushbook.reservation.dto.ReservationResponse;

/** What the service returns to the controller: the body, and whether it is an idempotent replay (200) or new (201). */
public record ReservationResult(ReservationResponse response, boolean replayed) {

    public static ReservationResult created(ReservationResponse response) {
        return new ReservationResult(response, false);
    }

    public static ReservationResult replayed(ReservationResponse response) {
        return new ReservationResult(response, true);
    }
}
