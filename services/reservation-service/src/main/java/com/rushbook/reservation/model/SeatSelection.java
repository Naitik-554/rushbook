package com.rushbook.reservation.model;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.rushbook.reservation.exception.InvalidSeatSelectionException;

/**
 * Shape rules for a seat request: 1..max seats, no duplicates, all seats exist for the event,
 * all in one section (one section per reservation because Redis keys are grouped per section, DD-03).
 *
 * <p>Deliberately NOT checked here: whether the seats are AVAILABLE. The rows were read without a
 * lock, so that answer may already be stale. Availability is decided only by the conditional
 * UPDATE in {@code SeatDao.holdSeats}.
 */
public final class SeatSelection {

    private SeatSelection() {
    }

    /**
     * @param requestedSeatIds seat ids from the request, in request order
     * @param foundSeats       rows of {@code event_seats} that exist for (eventId, requestedSeatIds)
     * @param maxSeats         configured maximum per reservation
     * @return the found seats (validated)
     */
    public static List<Seat> validate(List<UUID> requestedSeatIds, List<Seat> foundSeats, int maxSeats) {
        if (requestedSeatIds.isEmpty() || requestedSeatIds.size() > maxSeats) {
            throw new InvalidSeatSelectionException(
                    "Select between 1 and " + maxSeats + " seats, got " + requestedSeatIds.size());
        }
        Set<UUID> distinct = new LinkedHashSet<>(requestedSeatIds);
        if (distinct.size() != requestedSeatIds.size()) {
            throw new InvalidSeatSelectionException("The same seat is requested more than once");
        }
        Set<UUID> missing = new LinkedHashSet<>(distinct);
        foundSeats.forEach(seat -> missing.remove(seat.seatId()));
        if (!missing.isEmpty()) {
            throw new InvalidSeatSelectionException("Unknown seats for this event: " + missing);
        }
        Set<String> sections = new HashSet<>();
        foundSeats.forEach(seat -> sections.add(seat.sectionId()));
        if (sections.size() > 1) {
            throw new InvalidSeatSelectionException("All seats must be in one section, got " + sections);
        }
        return foundSeats;
    }
}
