package com.rushbook.auth.exception;

import com.rushbook.web.problem.ProblemCode;

/** auth-service codes for the {@code code} field of Problem Details (design doc §14.1). */
public enum ErrorCode implements ProblemCode {
    INVALID_CREDENTIALS(401, "Invalid email or password"),
    INVALID_REFRESH_TOKEN(401, "Invalid refresh token"),
    USER_NOT_FOUND(404, "User not found"),
    EMAIL_ALREADY_REGISTERED(409, "Email already registered"),
    AUTH_UNAVAILABLE(503, "Authentication temporarily unavailable");

    private final int httpStatus;
    private final String title;

    ErrorCode(int httpStatus, String title) {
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
