package com.rushbook.reservation.service;

import java.time.Instant;
import java.util.UUID;

import com.rushbook.outbox.OutboxWriter;

import org.springframework.stereotype.Service;

/**
 * Reservation events into the outbox (DD-15, design doc §12): topic {@code reservation.events}, keyed by
 * reservation id so one reservation's events stay in order. Joins the caller's transaction
 * ({@link OutboxWriter#append} is {@code MANDATORY}).
 */
@Service
public class ReservationEvents {

    public static final String TOPIC = "reservation.events";
    public static final String AGGREGATE = "Reservation";

    private final OutboxWriter outbox;

    public ReservationEvents(OutboxWriter outbox) {
        this.outbox = outbox;
    }

    public void append(UUID reservationId, String eventType, int version, Object payload, Instant occurredAt) {
        outbox.append(TOPIC, AGGREGATE, reservationId, eventType, version, payload, occurredAt);
    }
}
