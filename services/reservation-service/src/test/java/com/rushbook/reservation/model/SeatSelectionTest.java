package com.rushbook.reservation.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;

import com.rushbook.reservation.exception.InvalidSeatSelectionException;
import org.junit.jupiter.api.Test;

class SeatSelectionTest {

    static final UUID EVENT = UUID.randomUUID();

    @Test
    void validate_twoSeatsSameSection_returnsSeats() {
        Seat a = seat("A");
        Seat b = seat("A");

        assertThat(SeatSelection.validate(List.of(a.seatId(), b.seatId()), List.of(a, b), 6)).containsExactly(a, b);
    }

    @Test
    void validate_heldSeat_isNotRejectedHere() {
        Seat held = new Seat(EVENT, UUID.randomUUID(), "A", "A", "1", 100, "INR", SeatStatus.HELD, UUID.randomUUID());

        // availability is decided by the conditional UPDATE, not by this stale read
        assertThat(SeatSelection.validate(List.of(held.seatId()), List.of(held), 6)).containsExactly(held);
    }

    @Test
    void validate_moreThanMax_throws() {
        List<UUID> seven = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

        assertThatThrownBy(() -> SeatSelection.validate(seven, List.of(), 6))
                .isInstanceOf(InvalidSeatSelectionException.class);
    }

    @Test
    void validate_duplicateSeatIds_throws() {
        Seat a = seat("A");

        assertThatThrownBy(() -> SeatSelection.validate(List.of(a.seatId(), a.seatId()), List.of(a), 6))
                .isInstanceOf(InvalidSeatSelectionException.class)
                .hasMessageContaining("more than once");
    }

    @Test
    void validate_unknownSeat_throwsListingIt() {
        Seat a = seat("A");
        UUID unknown = UUID.randomUUID();

        assertThatThrownBy(() -> SeatSelection.validate(List.of(a.seatId(), unknown), List.of(a), 6))
                .isInstanceOf(InvalidSeatSelectionException.class)
                .hasMessageContaining(unknown.toString());
    }

    @Test
    void validate_twoSections_throws() {
        Seat a = seat("A");
        Seat b = seat("B");

        assertThatThrownBy(() -> SeatSelection.validate(List.of(a.seatId(), b.seatId()), List.of(a, b), 6))
                .isInstanceOf(InvalidSeatSelectionException.class)
                .hasMessageContaining("one section");
    }

    static Seat seat(String section) {
        return new Seat(EVENT, UUID.randomUUID(), section, "A", "1", 100, "INR", SeatStatus.AVAILABLE, null);
    }
}
