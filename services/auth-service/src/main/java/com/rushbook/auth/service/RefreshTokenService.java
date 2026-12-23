package com.rushbook.auth.service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import com.rushbook.auth.config.AuthProperties;
import com.rushbook.auth.dao.RefreshTokenDao;
import com.rushbook.auth.exception.InvalidRefreshTokenException;
import com.rushbook.auth.model.RefreshToken;
import com.rushbook.auth.model.RefreshTokenStatus;
import com.rushbook.auth.util.OpaqueTokens;
import com.rushbook.data.IdGenerator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Refresh tokens (design doc §14.2): opaque, stored hashed, rotated on every use, reuse revokes the family.
 *
 * <p>A family is one login. Each refresh marks the presented token ROTATED and issues the next one in the same
 * family. If a ROTATED or REVOKED token is ever presented again, two parties hold copies (the user and a thief,
 * and we cannot tell which is which), so the whole family is revoked: both must log in again.
 */
@Service
public class RefreshTokenService {

    static final String REUSE_METRIC = "rushbook.auth.refresh.reuse";

    private static final Logger log = LoggerFactory.getLogger(RefreshTokenService.class);

    private final RefreshTokenDao dao;
    private final IdGenerator ids;
    private final AuthProperties properties;
    private final Clock clock;
    private final Counter reuseDetected;

    public RefreshTokenService(RefreshTokenDao dao, IdGenerator ids, AuthProperties properties, Clock clock,
                               MeterRegistry meters) {
        this.dao = dao;
        this.ids = ids;
        this.properties = properties;
        this.clock = clock;
        this.reuseDetected = Counter.builder(REUSE_METRIC)
                .description("Refresh tokens presented after they were used or revoked; family revoked")
                .register(meters);
    }

    /** A login starts a new family with its first token. */
    @Transactional
    public IssuedRefreshToken startFamily(UUID userId) {
        return issue(ids.newId(), userId, now());
    }

    /** What a successful rotation hands back: whose token it was, and the next token of the family. */
    public record Rotation(UUID userId, IssuedRefreshToken next) {
    }

    /**
     * Exchanges a refresh token for the next one in its family.
     *
     * <p>{@code noRollbackFor}: on reuse we revoke the family AND throw. By default Spring rolls back on a
     * RuntimeException, which would silently undo the revoke. This keeps the revoke committed.
     *
     * <p>Order matters: reuse is checked before expiry (a used token is theft even if it is also old), and the
     * conditional {@code markRotated} decides races, never the status read above it.
     */
    @Transactional(noRollbackFor = InvalidRefreshTokenException.class)
    public Rotation rotate(String rawToken) {
        Instant now = now();

        // 1. Look up by hash: the database never sees the token itself. Unknown → 401.
        RefreshToken token = dao.findByHash(OpaqueTokens.sha256(rawToken))
                .orElseThrow(InvalidRefreshTokenException::new);

        // 2. Already ROTATED or REVOKED: someone presents a token that was used up → theft. Kill the family.
        if (token.status() != RefreshTokenStatus.ACTIVE) {
            throw reuse(token, now);
        }

        // 3. Expired: just old, not stolen. 401, family untouched.
        if (token.isExpiredAt(now)) {
            throw new InvalidRefreshTokenException();
        }

        // 4. Claim it: UPDATE ... WHERE status = 'ACTIVE'. Step 2 read ACTIVE, but a parallel request may have
        //    read ACTIVE too. Only one UPDATE can match; the other gets false → same token used twice → reuse.
        if (!dao.markRotated(token.id(), now)) {
            throw reuse(token, now);
        }

        // 5. Next token in the SAME family (so a later reuse can still find and revoke it).
        IssuedRefreshToken next = issue(token.familyId(), token.userId(), now);
        return new Rotation(token.userId(), next);
    }

    /**
     * Logout: ends the token's family. Unknown or already-ended tokens are fine (idempotent), and the caller
     * gets the same answer either way.
     */
    @Transactional
    public void revoke(String rawToken) {
        dao.findByHash(OpaqueTokens.sha256(rawToken))
                .ifPresent(token -> dao.revokeFamily(token.familyId(), now()));
    }

    /** Revokes the family, counts and logs it (never the token), and returns the exception to throw. */
    private InvalidRefreshTokenException reuse(RefreshToken token, Instant now) {
        int revoked = dao.revokeFamily(token.familyId(), now);
        reuseDetected.increment();
        log.warn("Refresh token reuse detected, family revoked familyId={} userId={} status={} revoked={}",
                token.familyId(), token.userId(), token.status(), revoked);
        return new InvalidRefreshTokenException();
    }

    /** Stores the hash of a fresh token and returns the token itself, the only time it exists in clear. */
    private IssuedRefreshToken issue(UUID familyId, UUID userId, Instant now) {
        String value = OpaqueTokens.generate();
        Instant expiresAt = now.plus(properties.refreshTokenTtl());   // sliding: each rotation gets a full TTL
        dao.insert(new RefreshToken(ids.newId(), familyId, userId, RefreshTokenStatus.ACTIVE, expiresAt),
                OpaqueTokens.sha256(value), now);
        return new IssuedRefreshToken(value, expiresAt);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);   // DATETIME(6)
    }
}
