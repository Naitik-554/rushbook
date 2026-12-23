package com.rushbook.auth.exception;

import com.rushbook.web.problem.BusinessException;
import com.rushbook.web.problem.CommonProblemCode;

import java.util.List;
import java.util.Map;

/**
 * 400: BCrypt only reads the first 72 BYTES of a password (Spring Security rejects longer input).
 * {@code @Size} counts characters, and a non-ASCII character is 2-4 bytes in UTF-8, so the byte check
 * lives in the service.
 */
public class PasswordTooLongException extends BusinessException {

    public PasswordTooLongException() {
        super(CommonProblemCode.VALIDATION_FAILED, "Request body is invalid",
                Map.of("errors", List.of("password: must be at most 72 bytes in UTF-8")));
    }
}
