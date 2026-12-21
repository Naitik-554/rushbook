package com.rushbook.idempotency;

import com.rushbook.web.problem.ProblemCode;

/** Problem Details code owned by this module (design doc §14.1). */
public enum IdempotencyProblemCode implements ProblemCode {
    IDEMPOTENCY_CONFLICT(422, "Idempotency-Key was already used with a different request");

    private final int httpStatus;
    private final String title;

    IdempotencyProblemCode(int httpStatus, String title) {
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
