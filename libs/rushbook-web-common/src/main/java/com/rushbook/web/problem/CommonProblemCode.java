package com.rushbook.web.problem;

/** Codes every service returns the same way (design doc §14.1). Domain codes live in each service. */
public enum CommonProblemCode implements ProblemCode {
    VALIDATION_FAILED(400, "Request validation failed"),
    INTERNAL_ERROR(500, "Internal error");

    private final int httpStatus;
    private final String title;

    CommonProblemCode(int httpStatus, String title) {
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
