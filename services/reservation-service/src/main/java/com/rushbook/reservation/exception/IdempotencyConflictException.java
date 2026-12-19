package com.rushbook.reservation.exception;

/** 422: same Idempotency-Key, different request body (design doc §13). */
public class IdempotencyConflictException extends BusinessException {

    public IdempotencyConflictException() {
        super(ErrorCode.IDEMPOTENCY_CONFLICT, "This Idempotency-Key was used for a different request");
    }
}
