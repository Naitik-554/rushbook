package com.rushbook.web.problem;

/**
 * A stable error code returned in the {@code code} member of every Problem Details body (design doc §14.1).
 * Clients branch on the code, never on the human-readable detail text.
 *
 * <p>Implemented by enums: {@link CommonProblemCode} here for codes every service shares, and one enum per
 * service for its domain codes (e.g. {@code SEAT_UNAVAILABLE}). An enum's {@code name()} is the code.
 */
public interface ProblemCode {

    /** The code clients see, e.g. {@code SEAT_UNAVAILABLE}. */
    String name();

    int httpStatus();

    /** Short, fixed summary used as the Problem Details {@code title}. */
    String title();
}
