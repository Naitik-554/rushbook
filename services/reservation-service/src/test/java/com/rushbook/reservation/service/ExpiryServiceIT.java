package com.rushbook.reservation.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.rushbook.reservation.dao.JdbcTypes;
import com.rushbook.reservation.dto.ReservationResponse;
import com.rushbook.reservation.dto.ReserveSeatsRequest;
import com.rushbook.reservation.fixtures.SeatFixtures;
import com.rushbook.reservation.support.MySqlTestcontainer;
import com.rushbook.reservation.support.RedisTestcontainer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Expiry end to end (Task 5, design doc §9). Holds are created through the real service; time is
 * moved by passing a later "now" to expireDue, so no test sleeps for 5 minutes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import({MySqlTestcontainer.class, RedisTestcontainer.class})
class ExpiryServiceIT {

    static final Duration GRACE = Duration.ofSeconds(30);

    @Autowired
    ExpiryService expiryService;

    @Autowired
    ReservationService reservationService;

    @Autowired
    JdbcClient jdbc;

    SeatFixtures seats;
    UUID event;
    List<UUID> seatIds;

    @BeforeEach
    void setUp() {
        seats = new SeatFixtures(jdbc);
        event = UUID.randomUUID();
        seatIds = seats.createSeats(event, "A", 20, 150_000);
    }

    @Test
    void expireDue_pastExpiryAndGrace_releasesHoldSeatsAndWritesEvent() {
        ReservationResponse hold = reserve(UUID.randomUUID(), seatIds.get(0), seatIds.get(1));

        expiryService.expireDue(hold.expiresAt().plus(GRACE).plusSeconds(1));

        assertThat(status(hold.reservationId())).isEqualTo("RELEASED");
        assertThat(reason(hold.reservationId())).isEqualTo("EXPIRED");
        assertThat(seats.seatStatus(event, seatIds.get(0))).isEqualTo("AVAILABLE");
        assertThat(seats.seatStatus(event, seatIds.get(1))).isEqualTo("AVAILABLE");
        assertThat(count("SELECT COUNT(*) FROM reservation_seats WHERE reservation_id = :id AND active",
                hold.reservationId())).isZero();
        assertThat(releasedEvents(hold.reservationId())).isEqualTo(1);
        assertThat(jdbc.sql("""
                        SELECT JSON_UNQUOTE(JSON_EXTRACT(payload, '$.payload.reason')) FROM outbox_events
                         WHERE aggregate_id = :id AND event_type = 'ReservationReleased'""")
                .param("id", JdbcTypes.toBytes(hold.reservationId())).query(String.class).single())
                .isEqualTo("EXPIRED");
    }

    @Test
    void expireDue_pastExpiryButWithinGrace_keepsHold() {
        ReservationResponse hold = reserve(UUID.randomUUID(), seatIds.get(0));

        expiryService.expireDue(hold.expiresAt().plusSeconds(10));

        assertThat(status(hold.reservationId())).isEqualTo("HELD");
        assertThat(seats.seatStatus(event, seatIds.get(0))).isEqualTo("HELD");
    }

    @Test
    void expireDue_afterUserReleased_doesNotReleaseTwice() {
        UUID user = UUID.randomUUID();
        ReservationResponse hold = reserve(user, seatIds.get(0));
        reservationService.release(user, hold.reservationId());

        expiryService.expireDue(hold.expiresAt().plus(GRACE).plusSeconds(1));

        assertThat(reason(hold.reservationId())).isEqualTo("USER_RELEASED");
        assertThat(releasedEvents(hold.reservationId())).isEqualTo(1);
    }

    @Test
    void expireDue_afterExpiry_seatAndUserCanReserveAgain() {
        UUID user = UUID.randomUUID();
        ReservationResponse hold = reserve(user, seatIds.get(0));
        expiryService.expireDue(hold.expiresAt().plus(GRACE).plusSeconds(1));

        ReservationResponse again = reserve(user, seatIds.get(0));

        assertThat(status(again.reservationId())).isEqualTo("HELD");
    }

    @Test
    void expireDue_twoPollersAtTheSameTime_expireEachReservationExactlyOnce() throws Exception {
        List<ReservationResponse> holds = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            holds.add(reserve(UUID.randomUUID(), seatIds.get(i)));
        }
        Instant later = holds.getLast().expiresAt().plus(GRACE).plusSeconds(1);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> runs = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                runs.add(pool.submit(() -> {
                    start.await();
                    return expiryService.expireDue(later);
                }));
            }
            start.countDown();
            for (Future<Integer> run : runs) {
                run.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        for (ReservationResponse hold : holds) {
            assertThat(status(hold.reservationId())).isEqualTo("RELEASED");
            assertThat(releasedEvents(hold.reservationId())).as("events for %s", hold.reservationId()).isEqualTo(1);
        }
        for (int i = 0; i < 10; i++) {
            assertThat(seats.seatStatus(event, seatIds.get(i))).isEqualTo("AVAILABLE");
        }
    }

    private ReservationResponse reserve(UUID user, UUID... seats) {
        return reservationService.reserveSeats(user, UUID.randomUUID().toString(),
                new ReserveSeatsRequest(event, List.of(seats))).response();
    }

    private String status(UUID id) {
        return jdbc.sql("SELECT status FROM reservations WHERE id = :id")
                .param("id", JdbcTypes.toBytes(id)).query(String.class).single();
    }

    private String reason(UUID id) {
        return jdbc.sql("SELECT release_reason FROM reservations WHERE id = :id")
                .param("id", JdbcTypes.toBytes(id)).query(String.class).single();
    }

    private int releasedEvents(UUID id) {
        return count("SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = :id AND event_type = 'ReservationReleased'", id);
    }

    private int count(String sql, UUID id) {
        return jdbc.sql(sql).param("id", JdbcTypes.toBytes(id)).query(Integer.class).single();
    }
}
