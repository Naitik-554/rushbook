package com.rushbook.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Kafka event envelope (design doc §12.3), shared by every producer and consumer. Written to
 * {@code outbox_events.payload} by the outbox; published by the outbox poller from S3. The JSON Schema
 * and contract tests join it in S3.
 */
public record EventEnvelope(
        UUID eventId,
        String type,
        int version,
        String aggregateType,
        UUID aggregateId,
        Instant occurredAt,
        UUID causationId,
        Object payload) {
}
