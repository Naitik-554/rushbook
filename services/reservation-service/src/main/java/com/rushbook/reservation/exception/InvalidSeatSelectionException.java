package com.rushbook.reservation.exception;

import com.rushbook.web.problem.BusinessException;

/** 422: the request is well-formed JSON but the seat selection breaks a rule (count, duplicates, sections, unknown seats). */
public class InvalidSeatSelectionException extends BusinessException {

    public InvalidSeatSelectionException(String detail) {
        super(ErrorCode.INVALID_SEAT_SELECTION, detail);
    }
}
