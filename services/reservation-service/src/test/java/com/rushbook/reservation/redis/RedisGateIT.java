package com.rushbook.reservation.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import com.jayway.jsonpath.JsonPath;
import com.rushbook.reservation.dao.JdbcTypes;
import com.rushbook.reservation.fixtures.SeatFixtures;
import com.rushbook.reservation.support.MySqlTestcontainer;
import com.rushbook.reservation.support.RedisTestcontainer;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * "Redis gates, MySQL decides" end to end (design doc §3, §5.2): the gate rejects losers without a DB
 * write, and when Redis is stale (keys lost in a failover) MySQL still rejects, so no double booking.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({MySqlTestcontainer.class, RedisTestcontainer.class})
class RedisGateIT {

    static final String SECTION = "A";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    MeterRegistry meters;

    SeatFixtures fixtures;
    UUID event;
    List<UUID> seats;

    @BeforeEach
    void setUp() {
        fixtures = new SeatFixtures(jdbc);
        event = UUID.randomUUID();
        seats = fixtures.createSeats(event, SECTION, 3, 150_000);
    }

    @Test
    void reserveSeats_success_setsSeatKeysToReservationIdAndMapHeld() throws Exception {
        UUID reservationId = reserveOk(UUID.randomUUID(), seats.get(0), seats.get(1));

        assertThat(seatKey(seats.get(0))).isEqualTo(reservationId.toString());
        assertThat(seatKey(seats.get(1))).isEqualTo(reservationId.toString());
        assertThat(mapValue(seats.get(0))).isEqualTo("H");
        assertThat(seatKey(seats.get(2))).isNull();
    }

    @Test
    void reserveSeats_redisSaysSeatTaken_returns409WithoutAnyDbWrite() throws Exception {
        UUID user = UUID.randomUUID();
        redis.opsForValue().set(SeatGate.seatKey(event, SECTION, seats.get(1)), UUID.randomUUID().toString());
        double before = counter("rushbook.redis.gate.rejections");

        reserve(user, "key-1", seats.get(0), seats.get(1))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_UNAVAILABLE"))
                .andExpect(jsonPath("$.seats[0]").value(seats.get(1).toString()));

        assertThat(fixtures.countReservations(user)).isZero();
        assertThat(fixtures.countIdempotencyKeys(user)).as("rejected before the transaction").isZero();
        assertThat(fixtures.seatStatus(event, seats.get(0))).isEqualTo("AVAILABLE");
        assertThat(seatKey(seats.get(0))).as("all or none in Redis too").isNull();
        assertThat(counter("rushbook.redis.gate.rejections")).isEqualTo(before + 1);
    }

    @Test
    void reserveSeats_redisLostSeatKeys_mysqlGuardRejects409AndNoDoubleBooking() throws Exception {
        UUID winner = reserveOk(UUID.randomUUID(), seats.get(0));
        // Failover lost the write: Redis now believes the seat is free.
        redis.delete(List.of(SeatGate.seatKey(event, SECTION, seats.get(0)), SeatGate.seatMapKey(event, SECTION)));
        UUID loser = UUID.randomUUID();
        double before = counter("rushbook.db.guard.rejections");

        reserve(loser, "loser-key", seats.get(0))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_UNAVAILABLE"))
                .andExpect(jsonPath("$.seats[0]").value(seats.get(0).toString()));

        // MySQL decided: the seat still belongs to the first reservation, exactly once.
        assertThat(fixtures.seatStatus(event, seats.get(0))).isEqualTo("HELD");
        assertThat(seatOwner(seats.get(0))).isEqualTo(winner);
        assertThat(activeSeatRows(seats.get(0))).isEqualTo(1);
        assertThat(fixtures.countReservations(loser)).isZero();
        assertThat(fixtures.countIdempotencyKeys(loser)).isZero();
        // Compensation removed the loser's own seat key and idempotency key (compare-and-delete).
        assertThat(seatKey(seats.get(0))).isNull();
        assertThat(redis.hasKey(SeatGate.idempotencyKey(event, SECTION, loser, "loser-key"))).isFalse();
        assertThat(counter("rushbook.db.guard.rejections")).isEqualTo(before + 1);
    }

    @Test
    void reserveSeats_redisLostIdempotencyAndSeatKeys_sameKeyRetryStillReplays() throws Exception {
        UUID user = UUID.randomUUID();
        UUID first = reserveOk(user, "key-1", seats.get(0));
        redis.delete(List.of(SeatGate.seatKey(event, SECTION, seats.get(0)),
                SeatGate.idempotencyKey(event, SECTION, user, "key-1")));

        reserve(user, "key-1", seats.get(0))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reservationId").value(first.toString()));

        assertThat(fixtures.countReservations(user)).isEqualTo(1);
    }

    @Test
    void release_afterCommit_freesSeatKeysAndMarksMapAvailable() throws Exception {
        UUID user = UUID.randomUUID();
        UUID reservationId = reserveOk(user, seats.get(0), seats.get(1));

        mvc.perform(post("/api/v1/reservations/{id}/release", reservationId).header("X-User-Id", user.toString()))
                .andExpect(status().isOk());

        assertThat(seatKey(seats.get(0))).isNull();
        assertThat(seatKey(seats.get(1))).isNull();
        assertThat(mapValue(seats.get(0))).isEqualTo("A");
        // The seat is takeable again through the gate.
        reserveOk(UUID.randomUUID(), seats.get(0));
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private UUID reserveOk(UUID user, UUID... seatIds) throws Exception {
        return reserveOk(user, UUID.randomUUID().toString(), seatIds);
    }

    private UUID reserveOk(UUID user, String key, UUID... seatIds) throws Exception {
        String body = reserve(user, key, seatIds).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(JsonPath.read(body, "$.reservationId"));
    }

    private ResultActions reserve(UUID user, String key, UUID... seatIds) throws Exception {
        String seatsJson = Arrays.stream(seatIds).map(id -> "\"" + id + "\"").collect(Collectors.joining(","));
        return mvc.perform(post("/api/v1/reservations/seats")
                .header("X-User-Id", user.toString())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"eventId\":\"" + event + "\",\"seatIds\":[" + seatsJson + "]}"));
    }

    private String seatKey(UUID seat) {
        return redis.opsForValue().get(SeatGate.seatKey(event, SECTION, seat));
    }

    private String mapValue(UUID seat) {
        return redis.<String, String>opsForHash().get(SeatGate.seatMapKey(event, SECTION), seat.toString());
    }

    private double counter(String name) {
        return meters.counter(name, "type", "seat").count();
    }

    private UUID seatOwner(UUID seat) {
        return JdbcTypes.toUuid(jdbc.sql("SELECT reservation_id FROM event_seats WHERE event_id = :e AND seat_id = :s")
                .param("e", JdbcTypes.toBytes(event)).param("s", JdbcTypes.toBytes(seat))
                .query(byte[].class).single());
    }

    private int activeSeatRows(UUID seat) {
        return jdbc.sql("SELECT COUNT(*) FROM reservation_seats WHERE seat_id = :s AND active")
                .param("s", JdbcTypes.toBytes(seat)).query(Integer.class).single();
    }
}
