package com.rushbook.reservation.dao;

import static com.rushbook.reservation.dao.JdbcTypes.toBytes;
import static com.rushbook.reservation.dao.JdbcTypes.toUtcDateTime;

import java.time.Instant;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for {@code outbox_events} (DD-15). Rows are only written in S1; the publisher arrives in S3. */
@Repository
public class OutboxDao {

    private final JdbcClient jdbc;

    public OutboxDao(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID id, String aggregateType, UUID aggregateId, String eventType, int eventVersion,
                       String topic, String envelopeJson, Instant occurredAt) {
        jdbc.sql("""
                        INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, event_version,
                                                   topic, payload, headers, status, occurred_at)
                        VALUES (:id, :aggregateType, :aggregateId, :eventType, :eventVersion,
                                :topic, :payload, NULL, 'NEW', :occurredAt)""")
                .param("id", toBytes(id))
                .param("aggregateType", aggregateType)
                .param("aggregateId", toBytes(aggregateId))
                .param("eventType", eventType)
                .param("eventVersion", eventVersion)
                .param("topic", topic)
                .param("payload", envelopeJson)
                .param("occurredAt", toUtcDateTime(occurredAt))
                .update();
    }
}
