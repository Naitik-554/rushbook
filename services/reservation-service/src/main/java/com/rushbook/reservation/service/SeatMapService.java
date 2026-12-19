package com.rushbook.reservation.service;

import java.util.List;
import java.util.UUID;

import com.rushbook.reservation.dao.SeatDao;
import com.rushbook.reservation.dto.SeatMapResponse;
import com.rushbook.reservation.exception.EventNotFoundException;
import com.rushbook.reservation.model.Seat;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Seat map reads. From MySQL in S1; S2 serves it from Redis + a short in-process cache (§5.4). */
@Service
public class SeatMapService {

    private final SeatDao seatDao;

    public SeatMapService(SeatDao seatDao) {
        this.seatDao = seatDao;
    }

    @Transactional(readOnly = true)
    public SeatMapResponse getSeatMap(UUID eventId, String section) {
        List<Seat> seats = seatDao.findSeatMap(eventId, section);
        if (seats.isEmpty()) {
            throw new EventNotFoundException(eventId, section);
        }
        return SeatMapResponse.of(eventId, section, seats);
    }
}
