package com.rushbook.auth.exception;

import com.rushbook.web.problem.BusinessException;

/**
 * 401 for every refresh failure: unknown, expired, already used or revoked. One answer, so a caller cannot
 * probe which tokens exist or what happened to them.
 */
public class InvalidRefreshTokenException extends BusinessException {

    public InvalidRefreshTokenException() {
        super(ErrorCode.INVALID_REFRESH_TOKEN, "Invalid refresh token");
    }
}
