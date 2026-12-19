package com.rushbook.reservation.controller;

import java.util.UUID;

import com.rushbook.reservation.dto.SeatMapResponse;
import com.rushbook.reservation.service.SeatMapService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /api/v1/events/{eventId}/seats?section=A} (design doc §14.1, availability; served by reservation-service). */
@RestController
@RequestMapping("/api/v1/events")
public class SeatMapController {

    private final SeatMapService seatMapService;

    public SeatMapController(SeatMapService seatMapService) {
        this.seatMapService = seatMapService;
    }

    @GetMapping("/{eventId}/seats")
    public SeatMapResponse seats(@PathVariable UUID eventId, @RequestParam(required = false) String section) {
        return seatMapService.getSeatMap(eventId, section);
    }
}
