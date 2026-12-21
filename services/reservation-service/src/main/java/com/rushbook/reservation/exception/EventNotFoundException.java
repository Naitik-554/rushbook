package com.rushbook.reservation.exception;

import com.rushbook.web.problem.BusinessException;

import java.util.UUID;

/** 404: reservation-service has no seats for this event (or section). */
public class EventNotFoundException extends BusinessException {

    public EventNotFoundException(UUID eventId, String section) {
        super(ErrorCode.EVENT_NOT_FOUND, section == null
                ? "No seats for event " + eventId
                : "No seats for event " + eventId + " in section " + section);
    }
}
