package com.rushbook.auth.model;

import java.time.Instant;
import java.util.UUID;

/**
 * One stored refresh token, without the token itself (only its SHA-256 is in the database).
 *
 * @param familyId shared by every token rotated from the same login; revoked together on reuse or logout
 */
public record RefreshToken(UUID id, UUID familyId, UUID userId, RefreshTokenStatus status, Instant expiresAt) {

    /** Valid up to, not including, {@code expiresAt}. */
    public boolean isExpiredAt(Instant now) {
        return !now.isBefore(expiresAt);
    }
}
