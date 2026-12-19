package com.rushbook.reservation.dao;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import com.rushbook.reservation.fixtures.ReservationFixtures;
import com.rushbook.reservation.model.ReleaseReason;
import com.rushbook.reservation.support.MySqlTestcontainer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Spec for ReservationDao.releaseHeld (Task 4): the conditional UPDATE on the reservation row. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(MySqlTestcontainer.class)
class ReservationDaoIT {

    static final Instant NOW = Instant.parse("2026-12-19T10:01:00.123456Z");

    @Autowired
    ReservationDao reservationDao;

    @Autowired
    JdbcClient jdbc;

    ReservationFixtures fixtures;
    UUID user;
    UUID event;

    @BeforeEach
    void setUp() {
        fixtures = new ReservationFixtures(jdbc);
        user = UUID.randomUUID();
        event = UUID.randomUUID();
    }

    @Test
    void releaseHeld_heldReservation_returnsOneAndMarksReleased() {
        UUID id = fixtures.insert(user, event, "HELD", null);

        int released = reservationDao.releaseHeld(id, ReleaseReason.USER_RELEASED, NOW);

        assertThat(released).isEqualTo(1);
        Map<String, Object> row = fixtures.row(id);
        assertThat(row.get("status")).isEqualTo("RELEASED");
        assertThat(row.get("release_reason")).isEqualTo("USER_RELEASED");
        assertThat(((Number) row.get("version")).intValue()).isEqualTo(1);
        assertThat(row.get("updated_at")).isEqualTo(LocalDateTime.of(2026, 12, 19, 10, 1, 0, 123_456_000));
        // the generated column is NULL again: the user may hold seats for this event once more
        assertThat(((Number) row.get("inactive")).intValue()).isEqualTo(1);
    }

    @Test
    void releaseHeld_alreadyReleased_returnsZeroAndKeepsOriginalReason() {
        UUID id = fixtures.insert(user, event, "RELEASED", "EXPIRED");

        int released = reservationDao.releaseHeld(id, ReleaseReason.USER_RELEASED, NOW);

        assertThat(released).isZero();
        assertThat(fixtures.row(id).get("release_reason")).isEqualTo("EXPIRED");
    }

    @Test
    void releaseHeld_paymentPending_returnsZero() {
        UUID id = fixtures.insert(user, event, "PAYMENT_PENDING", null);

        int released = reservationDao.releaseHeld(id, ReleaseReason.USER_RELEASED, NOW);

        assertThat(released).isZero();
        assertThat(fixtures.row(id).get("status")).isEqualTo("PAYMENT_PENDING");
    }

    @Test
    void releaseHeld_unknownId_returnsZero() {
        assertThat(reservationDao.releaseHeld(UUID.randomUUID(), ReleaseReason.USER_RELEASED, NOW)).isZero();
    }
}
