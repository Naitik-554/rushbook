package com.rushbook.reservation.exception;

import com.rushbook.web.problem.BusinessException;

/** 409: the action is not allowed in the reservation's current status (e.g. release after checkout). */
public class InvalidReservationStateException extends BusinessException {

    public InvalidReservationStateException(String detail) {
        super(ErrorCode.INVALID_RESERVATION_STATE, detail);
    }
}
