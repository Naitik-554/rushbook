package com.rushbook.reservation.exception;

import com.rushbook.web.problem.BusinessException;

/** 409: the user already has an active hold for this event (unique key uq_active_scope). */
public class ActiveHoldExistsException extends BusinessException {

    public ActiveHoldExistsException() {
        super(ErrorCode.ACTIVE_HOLD_EXISTS, "Release or complete your current hold for this event first");
    }
}
