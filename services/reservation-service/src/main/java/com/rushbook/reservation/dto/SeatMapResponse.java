package com.rushbook.reservation.dto;

import java.util.List;
import java.util.UUID;

import com.rushbook.reservation.model.Seat;

/**
 * Seat map of one event (optionally one section). Never exposes who holds a seat.
 * Clients treat it as a hint: the reservation call is authoritative (design doc §5.4).
 */
public record SeatMapResponse(UUID eventId, String section, Counts counts, List<SeatView> seats) {

    public record Counts(int available, int held, int sold) {
    }

    public record SeatView(UUID seatId, String section, String row, String seat, String status,
                           long priceMinor, String currency) {
    }

    public static SeatMapResponse of(UUID eventId, String section, List<Seat> seats) {
        int available = 0;
        int held = 0;
        int sold = 0;
        for (Seat seat : seats) {
            switch (seat.status()) {
                case AVAILABLE -> available++;
                case HELD -> held++;
                case SOLD -> sold++;
            }
        }
        List<SeatView> views = seats.stream()
                .map(s -> new SeatView(s.seatId(), s.sectionId(), s.rowLabel(), s.seatLabel(), s.status().name(),
                        s.priceMinor(), s.currency()))
                .toList();
        return new SeatMapResponse(eventId, section, new Counts(available, held, sold), views);
    }

}
