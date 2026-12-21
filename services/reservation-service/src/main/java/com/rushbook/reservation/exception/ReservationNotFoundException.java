package com.rushbook.reservation.exception;

import com.rushbook.web.problem.BusinessException;

import java.util.UUID;

/** 404: no such reservation for this user (another user's reservation also gives 404, not 403, to avoid leaking ids). */
public class ReservationNotFoundException extends BusinessException {

    public ReservationNotFoundException(UUID reservationId) {
        super(ErrorCode.RESERVATION_NOT_FOUND, "Reservation " + reservationId + " not found");
    }
}
