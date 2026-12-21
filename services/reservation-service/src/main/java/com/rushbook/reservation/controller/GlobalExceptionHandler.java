package com.rushbook.reservation.controller;

import com.rushbook.reservation.exception.ErrorCode;
import com.rushbook.web.problem.ProblemCode;
import com.rushbook.web.problem.ProblemDetailsExceptionHandler;

import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Problem Details for reservation-service (design doc §14.1). The shared handling lives in
 * rushbook-web-common; this service only names its 503 code: Redis or MySQL temporarily down (DD-11).
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ProblemDetailsExceptionHandler {

    @Override
    protected ProblemCode unavailableCode() {
        return ErrorCode.INVENTORY_UNAVAILABLE;
    }
}
