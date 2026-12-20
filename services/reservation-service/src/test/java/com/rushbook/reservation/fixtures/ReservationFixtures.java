package com.rushbook.reservation.fixtures;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import com.rushbook.reservation.dao.JdbcTypes;
import com.rushbook.reservation.util.IdGenerator;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Inserts reservation rows directly in a chosen state, for DAO-level tests. */
public class ReservationFixtures {

    private final JdbcClient jdbc;
    private final IdGenerator ids = new IdGenerator();

    public ReservationFixtures(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public UUID insert(UUID userId, UUID eventId, String status, String releaseReason) {
        return insert(userId, eventId, status, releaseReason, LocalDateTime.of(2026, 12, 19, 10, 5));
    }

    /** @param expiresAt UTC; created_at is set 5 minutes earlier */
    public UUID insert(UUID userId, UUID eventId, String status, String releaseReason, LocalDateTime expiresAt) {
        UUID id = ids.newId();
        LocalDateTime now = expiresAt.minusMinutes(5);
        jdbc.sql("""
                        INSERT INTO reservations (id, user_id, type, scope_id, quantity, amount_minor, currency, status,
                                                  release_reason, order_id, expires_at, idempotency_key,
                                                  created_at, updated_at)
                        VALUES (:id, :user, 'SEAT', :event, 1, 100000, 'INR', :status,
                                :reason, :orderId, :expires, :key, :now, :now)""")
                .param("id", JdbcTypes.toBytes(id))
                .param("user", JdbcTypes.toBytes(userId))
                .param("event", JdbcTypes.toBytes(eventId))
                .param("status", status)
                .param("reason", releaseReason)
                .param("orderId", "PAYMENT_PENDING".equals(status) ? JdbcTypes.toBytes(ids.newId()) : null)
                .param("expires", expiresAt)
                .param("key", UUID.randomUUID().toString())
                .param("now", now)
                .update();
        return id;
    }

    public Map<String, Object> row(UUID id) {
        return jdbc.sql("""
                        SELECT status, release_reason, version, updated_at, active_scope_key IS NULL AS inactive
                          FROM reservations WHERE id = :id""")
                .param("id", JdbcTypes.toBytes(id))
                .query().singleRow();
    }

    public void setStatus(UUID id, String status) {
        jdbc.sql("UPDATE reservations SET status = :status, order_id = :orderId WHERE id = :id")
                .param("status", status)
                .param("orderId", JdbcTypes.toBytes(ids.newId()))
                .param("id", JdbcTypes.toBytes(id))
                .update();
    }
}
