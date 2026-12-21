package com.rushbook.web.problem;

import java.util.Map;

/**
 * An expected, client-visible business outcome (409, 422 ...), not a bug. Plain Java on purpose:
 * {@code model} and {@code service} can throw it without depending on Spring web.
 * {@link ProblemDetailsExceptionHandler} turns it into RFC 9457 Problem Details.
 */
public abstract class BusinessException extends RuntimeException {

    private final ProblemCode code;
    private final Map<String, Object> properties;

    protected BusinessException(ProblemCode code, String detail) {
        this(code, detail, Map.of());
    }

    protected BusinessException(ProblemCode code, String detail, Map<String, Object> properties) {
        super(detail);
        this.code = code;
        this.properties = Map.copyOf(properties);
    }

    public ProblemCode code() {
        return code;
    }

    /** Extra Problem Details members, e.g. {@code seats} for SEAT_UNAVAILABLE. */
    public Map<String, Object> properties() {
        return properties;
    }
}
