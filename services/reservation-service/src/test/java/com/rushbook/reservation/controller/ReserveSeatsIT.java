package com.rushbook.reservation.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import com.rushbook.reservation.dao.JdbcTypes;
import com.rushbook.reservation.fixtures.SeatFixtures;
import com.rushbook.reservation.support.MySqlTestcontainer;
import com.rushbook.reservation.support.RedisTestcontainer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Spec for POST /api/v1/reservations/seats (Task 3). Goes through HTTP (MockMvc) into a real MySQL,
 * then checks the rows. Each test uses a fresh event and fresh users.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({MySqlTestcontainer.class, RedisTestcontainer.class})
class ReserveSeatsIT {

    static final String PATH = "/api/v1/reservations/seats";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    SeatFixtures fixtures;
    UUID event;
    UUID user;
    List<UUID> seats;

    @BeforeEach
    void setUp() {
        fixtures = new SeatFixtures(jdbc);
        event = UUID.randomUUID();
        user = UUID.randomUUID();
        seats = fixtures.createSeats(event, "A", 4, 150_000);
    }

    @Test
    void reserveSeats_availableSeats_returns201AndWritesHoldInOneTransaction() throws Exception {
        MvcResult result = reserve(user, "key-1", event, seats.get(0), seats.get(1))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location"))
                .andExpect(jsonPath("$.status").value("HELD"))
                .andExpect(jsonPath("$.eventId").value(event.toString()))
                .andExpect(jsonPath("$.amountMinor").value(300_000))
                .andExpect(jsonPath("$.currency").value("INR"))
                .andExpect(jsonPath("$.seats.length()").value(2))
                .andExpect(jsonPath("$.expiresAt").exists())
                .andReturn();
        UUID reservationId = UUID.fromString(
                com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.reservationId"));

        assertThat(fixtures.seatStatus(event, seats.get(0))).isEqualTo("HELD");
        assertThat(fixtures.seatStatus(event, seats.get(1))).isEqualTo("HELD");
        assertThat(fixtures.seatStatus(event, seats.get(2))).isEqualTo("AVAILABLE");
        assertThat(seatOwner(seats.get(0))).isEqualTo(reservationId);

        Map<String, Object> row = jdbc.sql("""
                        SELECT status, quantity, amount_minor, TIMESTAMPDIFF(SECOND, created_at, expires_at) AS hold_s
                          FROM reservations WHERE id = :id""")
                .param("id", JdbcTypes.toBytes(reservationId)).query().singleRow();
        assertThat(row.get("status")).isEqualTo("HELD");
        assertThat(((Number) row.get("quantity")).intValue()).isEqualTo(2);
        assertThat(((Number) row.get("amount_minor")).longValue()).isEqualTo(300_000);
        assertThat(((Number) row.get("hold_s")).longValue()).isEqualTo(300);

        assertThat(count("SELECT COUNT(*) FROM reservation_seats WHERE reservation_id = :id AND active", reservationId))
                .isEqualTo(2);
        assertThat(jdbc.sql("""
                        SELECT event_type FROM outbox_events WHERE aggregate_id = :id AND status = 'NEW'""")
                .param("id", JdbcTypes.toBytes(reservationId)).query(String.class).list())
                .containsExactly("ReservationHeld");
        assertThat(fixtures.countIdempotencyKeys(user)).isEqualTo(1);
    }

    @Test
    void reserveSeats_sameKeySameBody_replays200WithOriginalBody() throws Exception {
        String first = reserve(user, "key-1", event, seats.get(0)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        String second = reserve(user, "key-1", event, seats.get(0))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andReturn().getResponse().getContentAsString();

        assertThat(second).isEqualTo(first);
        assertThat(fixtures.countReservations(user)).isEqualTo(1);
    }

    @Test
    void reserveSeats_sameKeySeatsInOtherOrder_isTheSameRequest() throws Exception {
        reserve(user, "key-1", event, seats.get(0), seats.get(1)).andExpect(status().isCreated());

        reserve(user, "key-1", event, seats.get(1), seats.get(0)).andExpect(status().isOk());
    }

    @Test
    void reserveSeats_sameKeyDifferentSeats_returns422IdempotencyConflict() throws Exception {
        reserve(user, "key-1", event, seats.get(0)).andExpect(status().isCreated());

        reserve(user, "key-1", event, seats.get(1))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
    }

    @Test
    void reserveSeats_oneSeatAlreadyHeld_returns409ListingItAndWritesNothing() throws Exception {
        reserve(UUID.randomUUID(), "other-key", event, seats.get(0)).andExpect(status().isCreated());

        reserve(user, "key-1", event, seats.get(0), seats.get(1))
                .andExpect(status().isConflict())
                .andExpect(header().string("Content-Type", MediaType.APPLICATION_PROBLEM_JSON_VALUE))
                .andExpect(jsonPath("$.code").value("SEAT_UNAVAILABLE"))
                .andExpect(jsonPath("$.seats", contains(seats.get(0).toString())));

        // all-or-nothing: the free seat was not kept, and the failed request left no trace
        assertThat(fixtures.seatStatus(event, seats.get(1))).isEqualTo("AVAILABLE");
        assertThat(fixtures.countReservations(user)).isZero();
        assertThat(fixtures.countIdempotencyKeys(user)).isZero();
    }

    @Test
    void reserveSeats_userAlreadyHoldsSeatsForEvent_returns409AndRollsBackSeatUpdate() throws Exception {
        reserve(user, "key-1", event, seats.get(0)).andExpect(status().isCreated());

        reserve(user, "key-2", event, seats.get(1))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ACTIVE_HOLD_EXISTS"));

        assertThat(fixtures.seatStatus(event, seats.get(1))).isEqualTo("AVAILABLE");
    }

    @Test
    void reserveSeats_seatsInTwoSections_returns422() throws Exception {
        UUID otherSection = fixtures.createSeats(event, "B", 1, 150_000).getFirst();

        reserve(user, "key-1", event, seats.get(0), otherSection)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INVALID_SEAT_SELECTION"));
    }

    @Test
    void reserveSeats_unknownSeat_returns422() throws Exception {
        reserve(user, "key-1", event, seats.get(0), UUID.randomUUID())
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INVALID_SEAT_SELECTION"));
    }

    @Test
    void reserveSeats_sevenSeats_returns400ValidationFailed() throws Exception {
        UUID[] seven = fixtures.createSeats(event, "C", 7, 100).toArray(UUID[]::new);

        reserve(user, "key-1", event, seven)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void reserveSeats_missingIdempotencyKey_returns400ValidationFailed() throws Exception {
        mvc.perform(post(PATH).header("X-User-Id", user.toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body(event, seats.get(0))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void reserveSeats_missingUserHeader_returns400ValidationFailed() throws Exception {
        mvc.perform(post(PATH).header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON).content(body(event, seats.get(0))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    private ResultActions reserve(UUID userId, String key, UUID eventId, UUID... seatIds) throws Exception {
        return mvc.perform(post(PATH)
                .header("X-User-Id", userId.toString())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(eventId, seatIds)));
    }

    private static String body(UUID eventId, UUID... seatIds) {
        String ids = java.util.Arrays.stream(seatIds).map(id -> "\"" + id + "\"").collect(Collectors.joining(","));
        return "{\"eventId\":\"" + eventId + "\",\"seatIds\":[" + ids + "]}";
    }

    private UUID seatOwner(UUID seatId) {
        return JdbcTypes.toUuid(jdbc.sql("SELECT reservation_id FROM event_seats WHERE event_id = :e AND seat_id = :s")
                .param("e", JdbcTypes.toBytes(event)).param("s", JdbcTypes.toBytes(seatId))
                .query(byte[].class).single());
    }

    private int count(String sql, UUID id) {
        return jdbc.sql(sql).param("id", JdbcTypes.toBytes(id)).query(Integer.class).single();
    }
}
