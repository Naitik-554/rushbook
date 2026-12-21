package com.rushbook.reservation.exception;

import com.rushbook.web.problem.BusinessException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 409: the conditional UPDATE did not get every requested seat. Lists the seats that are taken. */
public class SeatUnavailableException extends BusinessException {

    public SeatUnavailableException(List<UUID> unavailableSeatIds) {
        super(ErrorCode.SEAT_UNAVAILABLE, "Seats are no longer available: " + unavailableSeatIds,
                Map.of("seats", List.copyOf(unavailableSeatIds)));
    }
}
