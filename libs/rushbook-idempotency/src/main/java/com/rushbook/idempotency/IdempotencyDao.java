package com.rushbook.idempotency;

import static com.rushbook.data.JdbcTypes.toBytes;
import static com.rushbook.data.JdbcTypes.toUtcDateTime;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * SQL for {@code idempotency_keys} (design doc §13). Each service owns this table in its own schema
 * (its own Flyway migration; DDL in design doc §10.2).
 */
public class IdempotencyDao {

    public record StoredResponse(byte[] fingerprint, int status, String body) {
    }

    private final JdbcClient jdbc;

    public IdempotencyDao(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<StoredResponse> find(UUID userId, String scope, String key) {
        return jdbc.sql("""
                        SELECT fingerprint, response_status, response_body FROM idempotency_keys
                         WHERE user_id = :userId AND scope = :scope AND idem_key = :key""")
                .param("userId", toBytes(userId))
                .param("scope", scope)
                .param("key", key)
                .query((rs, n) -> new StoredResponse(
                        rs.getBytes("fingerprint"), rs.getInt("response_status"), rs.getString("response_body")))
                .optional();
    }

    /**
     * Inserts the key with its response, inside the caller's transaction.
     *
     * <p>If another transaction already inserted the same key and has not committed, InnoDB makes
     * this INSERT wait on that row. When the other one commits, this fails with a duplicate key and
     * we return {@code false} (caller replays). When it rolls back, this INSERT succeeds.
     * Catching the exception here keeps the caller's transaction usable: MySQL rolls back only the
     * failed statement, and Spring marks a transaction rollback-only only when an exception leaves
     * the {@code @Transactional} method.
     *
     * @return true if inserted, false if the key already existed (committed by someone else)
     */
    public boolean tryInsert(UUID userId, String scope, String key, byte[] fingerprint, int status,
                             String body, UUID resourceId, Instant now, Instant expiresAt) {
        try {
            jdbc.sql("""
                            INSERT INTO idempotency_keys (user_id, scope, idem_key, fingerprint, response_status,
                                                          response_body, resource_id, created_at, expires_at)
                            VALUES (:userId, :scope, :key, :fingerprint, :status, :body, :resourceId, :now, :expiresAt)""")
                    .param("userId", toBytes(userId))
                    .param("scope", scope)
                    .param("key", key)
                    .param("fingerprint", fingerprint)
                    .param("status", status)
                    .param("body", body)
                    .param("resourceId", resourceId == null ? null : toBytes(resourceId))
                    .param("now", toUtcDateTime(now))
                    .param("expiresAt", toUtcDateTime(expiresAt))
                    .update();
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }
}
