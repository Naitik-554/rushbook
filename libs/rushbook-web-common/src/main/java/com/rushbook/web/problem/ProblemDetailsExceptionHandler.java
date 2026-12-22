package com.rushbook.web.problem;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.Nullable;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Every error leaves as RFC 9457 Problem Details with a stable {@code code} (design doc §14.1).
 * Extends Spring's handler so framework errors (bad JSON, missing header, 404, 405 ...) get the same shape.
 *
 * <p>Abstract: each servlet service declares one {@code @RestControllerAdvice} subclass and names the code
 * it returns when a dependency is temporarily down ({@link #unavailableCode()}), e.g.
 * {@code INVENTORY_UNAVAILABLE} in reservation-service. A subclass may add handlers for its own exceptions.
 */
public abstract class ProblemDetailsExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemDetailsExceptionHandler.class);

    /** 503 code for {@code DataAccessResourceFailureException} / {@code TransientDataAccessException}. */
    protected abstract ProblemCode unavailableCode();

    /** Expected business outcomes: 409, 422, 404 ... Not logged as errors. */
    @ExceptionHandler(BusinessException.class)
    protected ResponseEntity<ProblemDetail> handleBusiness(BusinessException ex) {
        ProblemDetail problem = problem(ex.code(), ex.getMessage());
        ex.properties().forEach(problem::setProperty);
        return ResponseEntity.status(problem.getStatus()).body(problem);
    }

    /**
     * DB or Redis unreachable, lock wait timeout, deadlock victim, DB pool exhausted (Hikari connection-timeout) also lands here: safe for the client to retry with the same key.
     * (Spring Data Redis connection failures are {@code DataAccessResourceFailureException}s too.)
     */
    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class, CannotCreateTransactionException.class})
    protected ResponseEntity<ProblemDetail> handleTransient(Exception ex) {
        log.warn("Transient data access failure: {}", ex.getClass().getSimpleName());
        return ResponseEntity.status(unavailableCode().httpStatus())
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(problem(unavailableCode(), "Please retry with the same Idempotency-Key"));
    }

    /** Anything else is a bug: log it with the stack trace, never leak internals to the client. */
    @ExceptionHandler(Exception.class)
    protected ResponseEntity<ProblemDetail> handleUnexpected(Exception ex) {
        log.error("Unexpected error", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(problem(CommonProblemCode.INTERNAL_ERROR, "Unexpected error"));
    }

    /** Body validation: list each invalid field. */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail problem = problem(CommonProblemCode.VALIDATION_FAILED, "Request body is invalid");
        List<String> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(e -> e.getField() + ": " + e.getDefaultMessage())
                .toList();
        problem.setProperty("errors", errors);
        return ResponseEntity.status(problem.getStatus()).body(problem);
    }

    /**
     * Parameter validation. Because the controller has constraints on a header parameter, Spring 6.1+
     * validates the whole method, so body errors also arrive here instead of handleMethodArgumentNotValid.
     */
    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail problem = problem(CommonProblemCode.VALIDATION_FAILED, "Request is invalid");
        List<String> errors = ex.getParameterValidationResults().stream()
                .flatMap(result -> result.getResolvableErrors().stream().map(error -> {
                    String name = error instanceof FieldError field
                            ? field.getField() : result.getMethodParameter().getParameterName();
                    return name + ": " + error.getDefaultMessage();
                }))
                .toList();
        problem.setProperty("errors", errors);
        return ResponseEntity.status(problem.getStatus()).body(problem);
    }

    /**
     * All other framework errors: keep Spring's status and detail, add our {@code code}.
     * The body is often still null here (Spring builds it inside super), so decorate the result.
     */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, @Nullable Object body,
            HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
        if (response != null && response.getBody() instanceof ProblemDetail problem
                && (problem.getProperties() == null || !problem.getProperties().containsKey("code"))) {
            HttpStatus status = HttpStatus.resolve(statusCode.value());
            String code = statusCode.value() == 400 ? CommonProblemCode.VALIDATION_FAILED.name()
                    : status != null ? status.name() : "HTTP_" + statusCode.value();
            problem.setProperty("code", code);
        }
        return response;
    }

    protected static ProblemDetail problem(ProblemCode code, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.valueOf(code.httpStatus()), detail);
        problem.setTitle(code.title());
        problem.setProperty("code", code.name());
        return problem;
    }
}
