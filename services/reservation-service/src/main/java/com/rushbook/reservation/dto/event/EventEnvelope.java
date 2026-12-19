package com.rushbook.reservation.dto.event;

import java.time.Instant;
import java.util.UUID;

/**
 * Kafka event envelope (design doc §12.3). Written to {@code outbox_events.payload} now; published
 * by the outbox poller from S3. Moves to libs/rushbook-contracts with its JSON Schema in S2/S3.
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
