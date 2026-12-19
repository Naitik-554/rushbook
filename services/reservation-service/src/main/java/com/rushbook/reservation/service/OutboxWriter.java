package com.rushbook.reservation.service;

import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rushbook.reservation.dao.OutboxDao;
import com.rushbook.reservation.dto.event.EventEnvelope;
import com.rushbook.reservation.util.IdGenerator;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Appends an event to the outbox in the CURRENT transaction (DD-15): the event exists if and only
 * if the business change committed. Never call Kafka from business code.
 */
@Service
public class OutboxWriter {

    public static final String RESERVATION_TOPIC = "reservation.events";
    public static final String RESERVATION_AGGREGATE = "Reservation";

    private final OutboxDao dao;
    private final IdGenerator ids;
    private final ObjectMapper json;

    public OutboxWriter(OutboxDao dao, IdGenerator ids, ObjectMapper json) {
        this.dao = dao;
        this.ids = ids;
        this.json = json;
    }

    /** MANDATORY: fails fast if someone calls this outside a transaction (the row would commit alone). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void appendReservationEvent(UUID reservationId, String eventType, int version, Object payload,
                                       Instant occurredAt) {
        UUID eventId = ids.newId();
        EventEnvelope envelope = new EventEnvelope(eventId, eventType, version, RESERVATION_AGGREGATE,
                reservationId, occurredAt, null, payload);
        dao.insert(eventId, RESERVATION_AGGREGATE, reservationId, eventType, version, RESERVATION_TOPIC,
                write(envelope), occurredAt);
    }

    private String write(EventEnvelope envelope) {
        try {
            return json.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise event " + envelope.type(), e);
        }
    }
}
