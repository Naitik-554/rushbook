package com.rushbook.outbox;

import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rushbook.contracts.EventEnvelope;
import com.rushbook.data.IdGenerator;

import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Appends an event to the outbox in the CURRENT transaction (DD-15): the event exists if and only
 * if the business change committed. Never call Kafka from business code.
 *
 * <p>Generic: topic and aggregate type come from the caller (e.g. reservation-service's
 * {@code ReservationEvents}), so this module holds no domain knowledge.
 */
public class OutboxWriter {

    private final OutboxDao dao;
    private final IdGenerator ids;
    private final ObjectMapper json;

    public OutboxWriter(OutboxDao dao, IdGenerator ids, ObjectMapper json) {
        this.dao = dao;
        this.ids = ids;
        this.json = json;
    }

    /**
     * MANDATORY: fails fast if called outside a transaction (the row would commit alone).
     *
     * @param topic         Kafka topic, one per aggregate (e.g. {@code reservation.events})
     * @param aggregateType envelope {@code aggregateType}, e.g. {@code Reservation}
     * @param aggregateId   envelope {@code aggregateId}; also the Kafka key, so one aggregate stays ordered
     * @return the new event id
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID append(String topic, String aggregateType, UUID aggregateId, String eventType, int version,
                       Object payload, Instant occurredAt) {
        UUID eventId = ids.newId();
        EventEnvelope envelope = new EventEnvelope(eventId, eventType, version, aggregateType,
                aggregateId, occurredAt, null, payload);
        dao.insert(eventId, aggregateType, aggregateId, eventType, version, topic, write(envelope), occurredAt);
        return eventId;
    }

    private String write(EventEnvelope envelope) {
        try {
            return json.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise event " + envelope.type(), e);
        }
    }
}
