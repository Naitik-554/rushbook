package com.rushbook.auth.controller;

import com.rushbook.auth.exception.ErrorCode;
import com.rushbook.web.problem.ProblemCode;
import com.rushbook.web.problem.ProblemDetailsExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Problem Details for every error (shared handler in rushbook-web-common). */
@RestControllerAdvice
class GlobalExceptionHandler extends ProblemDetailsExceptionHandler {

    @Override
    protected ProblemCode unavailableCode() {
        return ErrorCode.AUTH_UNAVAILABLE;
    }
}
