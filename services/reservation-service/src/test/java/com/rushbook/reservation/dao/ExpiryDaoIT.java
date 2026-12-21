package com.rushbook.reservation.dao;

import static org.assertj.core.api.Assertions.assertThat;

import com.rushbook.data.JdbcTypes;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.rushbook.reservation.fixtures.ReservationFixtures;
import com.rushbook.reservation.support.MySqlTestcontainer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Spec for ReservationDao.findExpiredCandidates and ReservationDao.expire (Task 5).
 * The database is shared with other tests, so each test uses its own far-past years and only
 * looks at its own ids.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(MySqlTestcontainer.class)
class ExpiryDaoIT {

    @Autowired
    ReservationDao reservationDao;

    @Autowired
    JdbcClient jdbc;

    ReservationFixtures fixtures;

    @BeforeEach
    void setUp() {
        fixtures = new ReservationFixtures(jdbc);
    }

    @Test
    void findExpiredCandidates_mixedStates_returnsOnlyActivePastCutoffOldestFirst() {
        UUID held = insert("HELD", null, at(2001, 10, 2));
        UUID pending = insert("PAYMENT_PENDING", null, at(2001, 10, 1));
        UUID released = insert("RELEASED", "USER_RELEASED", at(2001, 10, 0));
        UUID confirmed = insert("CONFIRMED", null, at(2001, 9, 59));
        UUID notYet = insert("HELD", null, at(2001, 10, 10));

        List<UUID> candidates = reservationDao.findExpiredCandidates(utc(2001, 10, 5), 1000);

        List<UUID> mine = candidates.stream()
                .filter(List.of(held, pending, released, confirmed, notYet)::contains)
                .toList();
        assertThat(mine).containsExactly(pending, held);
    }

    @Test
    void findExpiredCandidates_moreThanLimit_returnsOnlyTheOldest() {
        UUID first = insert("HELD", null, at(1999, 10, 0));
        UUID second = insert("HELD", null, at(1999, 10, 1));
        insert("HELD", null, at(1999, 10, 2));

        // 1999 is older than any other test's rows, so these are the globally oldest candidates
        assertThat(reservationDao.findExpiredCandidates(utc(1999, 11, 0), 2)).containsExactly(first, second);
    }

    @Test
    void expire_heldPastCutoff_returnsOneAndMarksExpired() {
        UUID id = insert("HELD", null, at(2003, 10, 0));
        Instant now = Instant.parse("2003-01-01T10:01:00.000001Z");

        int expired = reservationDao.expire(id, utc(2003, 10, 1), now);

        assertThat(expired).isEqualTo(1);
        Map<String, Object> row = fixtures.row(id);
        assertThat(row.get("status")).isEqualTo("RELEASED");
        assertThat(row.get("release_reason")).isEqualTo("EXPIRED");
        assertThat(((Number) row.get("version")).intValue()).isEqualTo(1);
        assertThat(row.get("updated_at")).isEqualTo(LocalDateTime.of(2003, 1, 1, 10, 1, 0, 1_000));
    }

    @Test
    void expire_paymentPendingPastCutoff_returnsOne() {
        UUID id = insert("PAYMENT_PENDING", null, at(2003, 10, 0));

        assertThat(reservationDao.expire(id, utc(2003, 10, 1), utc(2003, 10, 1))).isEqualTo(1);
        assertThat(fixtures.row(id).get("release_reason")).isEqualTo("EXPIRED");
    }

    @Test
    void expire_expiryExtendedAfterCandidateRead_returnsZero() {
        // the candidate was read with an old expires_at; checkout then extended it past the cutoff
        UUID id = insert("PAYMENT_PENDING", null, at(2003, 10, 8));

        assertThat(reservationDao.expire(id, utc(2003, 10, 1), utc(2003, 10, 1))).isZero();
        assertThat(fixtures.row(id).get("status")).isEqualTo("PAYMENT_PENDING");
    }

    @Test
    void expire_alreadyReleasedByUser_returnsZeroAndKeepsReason() {
        UUID id = insert("RELEASED", "USER_RELEASED", at(2003, 10, 0));

        assertThat(reservationDao.expire(id, utc(2003, 10, 1), utc(2003, 10, 1))).isZero();
        assertThat(fixtures.row(id).get("release_reason")).isEqualTo("USER_RELEASED");
    }

    @Test
    void expire_confirmed_returnsZero() {
        UUID id = insert("CONFIRMED", null, at(2003, 10, 0));

        assertThat(reservationDao.expire(id, utc(2003, 10, 1), utc(2003, 10, 1))).isZero();
        assertThat(fixtures.row(id).get("status")).isEqualTo("CONFIRMED");
    }

    private UUID insert(String status, String reason, LocalDateTime expiresAt) {
        return fixtures.insert(UUID.randomUUID(), UUID.randomUUID(), status, reason, expiresAt);
    }

    private static LocalDateTime at(int year, int hour, int minute) {
        return LocalDateTime.of(year, 1, 1, hour, minute);
    }

    private static Instant utc(int year, int hour, int minute) {
        return JdbcTypes.toInstant(at(year, hour, minute));
    }
}
