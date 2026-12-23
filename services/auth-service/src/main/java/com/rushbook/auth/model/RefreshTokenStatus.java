package com.rushbook.auth.model;

/**
 * Life of one refresh token. Only {@code ACTIVE} can be exchanged; presenting any other is treated as
 * reuse (a copy of an already-used token is in someone else's hands).
 */
public enum RefreshTokenStatus {
    /** Issued, not used yet. At most one per family (unique key {@code uq_refresh_active_family}). */
    ACTIVE,
    /** Exchanged once for a new pair. */
    ROTATED,
    /** Ended by logout or by reuse detection. */
    REVOKED
}
