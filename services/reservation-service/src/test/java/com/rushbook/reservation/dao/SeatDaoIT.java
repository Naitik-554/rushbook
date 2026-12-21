package com.rushbook.reservation.dao;

import static org.assertj.core.api.Assertions.assertThat;

import com.rushbook.data.JdbcTypes;
import java.util.List;
import java.util.UUID;

import com.rushbook.reservation.fixtures.SeatFixtures;
import com.rushbook.reservation.support.MySqlTestcontainer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Spec for SeatDao.holdSeats (Task 3, step 1): the conditional UPDATE on its own, without the service. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(MySqlTestcontainer.class)
class SeatDaoIT {

    @Autowired
    SeatDao seatDao;

    @Autowired
    JdbcClient jdbc;

    SeatFixtures fixtures;
    UUID event;
    List<UUID> seats;

    @BeforeEach
    void setUp() {
        fixtures = new SeatFixtures(jdbc);
        event = UUID.randomUUID();
        seats = fixtures.createSeats(event, "A", 3, 100_000);
    }

    @Test
    void holdSeats_allAvailable_returnsCountAndMarksThemHeldByReservation() {
        UUID reservation = UUID.randomUUID();

        int held = seatDao.holdSeats(event, List.of(seats.get(0), seats.get(1)), reservation);

        assertThat(held).isEqualTo(2);
        assertThat(fixtures.seatStatus(event, seats.get(0))).isEqualTo("HELD");
        assertThat(fixtures.seatStatus(event, seats.get(1))).isEqualTo("HELD");
        assertThat(fixtures.seatStatus(event, seats.get(2))).isEqualTo("AVAILABLE");
        assertThat(owner(seats.get(0))).isEqualTo(reservation);
        assertThat(version(seats.get(0))).isEqualTo(1);
    }

    @Test
    void holdSeats_sameSeatsAgain_returnsZeroAndKeepsFirstOwner() {
        UUID first = UUID.randomUUID();
        seatDao.holdSeats(event, List.of(seats.get(0)), first);

        int held = seatDao.holdSeats(event, List.of(seats.get(0)), UUID.randomUUID());

        assertThat(held).isZero();
        assertThat(owner(seats.get(0))).isEqualTo(first);
    }

    @Test
    void holdSeats_oneOfTwoAlreadyHeld_returnsOne() {
        seatDao.holdSeats(event, List.of(seats.get(0)), UUID.randomUUID());

        // the DAO only reports; the SERVICE must see 1 != 2 and roll back the transaction
        int held = seatDao.holdSeats(event, List.of(seats.get(0), seats.get(1)), UUID.randomUUID());

        assertThat(held).isEqualTo(1);
    }

    @Test
    void holdSeats_sameSeatIdOfAnotherEvent_isNotTouched() {
        UUID otherEvent = UUID.randomUUID();

        int held = seatDao.holdSeats(otherEvent, List.of(seats.get(0)), UUID.randomUUID());

        assertThat(held).isZero();
        assertThat(fixtures.seatStatus(event, seats.get(0))).isEqualTo("AVAILABLE");
    }

    private UUID owner(UUID seatId) {
        return JdbcTypes.toUuid(jdbc.sql("SELECT reservation_id FROM event_seats WHERE event_id = :e AND seat_id = :s")
                .param("e", JdbcTypes.toBytes(event)).param("s", JdbcTypes.toBytes(seatId))
                .query(byte[].class).single());
    }

    private int version(UUID seatId) {
        return jdbc.sql("SELECT version FROM event_seats WHERE event_id = :e AND seat_id = :s")
                .param("e", JdbcTypes.toBytes(event)).param("s", JdbcTypes.toBytes(seatId))
                .query(Integer.class).single();
    }
}
