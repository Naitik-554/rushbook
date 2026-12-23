package com.rushbook.auth.dao;

import static com.rushbook.data.JdbcTypes.toBytes;
import static com.rushbook.data.JdbcTypes.toInstant;
import static com.rushbook.data.JdbcTypes.toUtcDateTime;
import static com.rushbook.data.JdbcTypes.toUuid;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import com.rushbook.auth.model.RefreshToken;
import com.rushbook.auth.model.RefreshTokenStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** rb_auth.refresh_tokens. Takes and finds tokens by their SHA-256 only; the raw token never reaches SQL. */
@Repository
public class RefreshTokenDao {

    private final JdbcClient jdbc;

    public RefreshTokenDao(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(RefreshToken token, byte[] tokenHash, Instant now) {
        jdbc.sql("""
                        INSERT INTO refresh_tokens (id, family_id, user_id, token_hash, status, expires_at,
                                                    created_at, updated_at)
                        VALUES (:id, :family, :user, :hash, :status, :expires, :now, :now)""")
                .param("id", toBytes(token.id()))
                .param("family", toBytes(token.familyId()))
                .param("user", toBytes(token.userId()))
                .param("hash", tokenHash)
                .param("status", token.status().name())
                .param("expires", toUtcDateTime(token.expiresAt()))
                .param("now", toUtcDateTime(now))
                .update();
    }

    public Optional<RefreshToken> findByHash(byte[] tokenHash) {
        return jdbc.sql("""
                        SELECT id, family_id, user_id, status, expires_at
                        FROM refresh_tokens WHERE token_hash = :hash""")
                .param("hash", tokenHash)
                .query(RefreshTokenDao::map)
                .optional();
    }

    /**
     * ACTIVE → ROTATED, only if still ACTIVE. Two requests with the same token: the row lock makes the second
     * wait, then its {@code WHERE status = 'ACTIVE'} no longer matches. Exactly one gets {@code true}.
     */
    public boolean markRotated(UUID id, Instant now) {
        return jdbc.sql("""
                        UPDATE refresh_tokens SET status = 'ROTATED', updated_at = :now
                        WHERE id = :id AND status = 'ACTIVE'""")
                .param("id", toBytes(id))
                .param("now", toUtcDateTime(now))
                .update() == 1;
    }

    /**
     * Ends the family: its live token (if any) becomes REVOKED. Returns how many rows changed (0 or 1).
     *
     * <p>Searches {@code active_family_id} (unique, holds only the ACTIVE row), not {@code family_id}: a
     * {@code family_id} scan also locks the family's used rows, and two concurrent revokes then took the
     * secondary-index lock and the primary-key lock of the old row in opposite orders: a deadlock
     * ({@code RefreshRaceIT} caught it). Through this key a revoke touches only the live row.
     */
    public int revokeFamily(UUID familyId, Instant now) {
        return jdbc.sql("""
                        UPDATE refresh_tokens SET status = 'REVOKED', updated_at = :now
                        WHERE active_family_id = :family""")
                .param("family", toBytes(familyId))
                .param("now", toUtcDateTime(now))
                .update();
    }

    private static RefreshToken map(ResultSet rs, int rowNum) throws SQLException {
        return new RefreshToken(
                toUuid(rs.getBytes("id")),
                toUuid(rs.getBytes("family_id")),
                toUuid(rs.getBytes("user_id")),
                RefreshTokenStatus.valueOf(rs.getString("status")),
                toInstant(rs.getObject("expires_at", LocalDateTime.class)));
    }
}
