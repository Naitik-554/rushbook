package com.rushbook.reservation.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import com.jayway.jsonpath.JsonPath;
import com.rushbook.reservation.dao.JdbcTypes;
import com.rushbook.reservation.fixtures.ReservationFixtures;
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
import org.springframework.test.web.servlet.ResultActions;

/** POST /api/v1/reservations/{id}/release and GET /api/v1/reservations/{id} (Task 4). */
@SpringBootTest
@AutoConfigureMockMvc
@Import({MySqlTestcontainer.class, RedisTestcontainer.class})
class ReleaseReservationIT {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    SeatFixtures seats;
    ReservationFixtures reservations;
    UUID event;
    UUID user;
    List<UUID> seatIds;

    @BeforeEach
    void setUp() {
        seats = new SeatFixtures(jdbc);
        reservations = new ReservationFixtures(jdbc);
        event = UUID.randomUUID();
        user = UUID.randomUUID();
        seatIds = seats.createSeats(event, "A", 3, 150_000);
    }

    @Test
    void release_heldReservation_returns200AndFreesSeatsInOneTransaction() throws Exception {
        UUID id = reserve(user, seatIds.get(0), seatIds.get(1));

        release(user, id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"))
                .andExpect(jsonPath("$.releaseReason").value("USER_RELEASED"));

        assertThat(seats.seatStatus(event, seatIds.get(0))).isEqualTo("AVAILABLE");
        assertThat(seats.seatStatus(event, seatIds.get(1))).isEqualTo("AVAILABLE");
        assertThat(count("SELECT COUNT(*) FROM reservation_seats WHERE reservation_id = :id AND active", id)).isZero();
        assertThat(jdbc.sql("SELECT event_type FROM outbox_events WHERE aggregate_id = :id ORDER BY id")
                .param("id", JdbcTypes.toBytes(id)).query(String.class).list())
                .containsExactly("ReservationHeld", "ReservationReleased");
    }

    @Test
    void release_thenSameSeats_canBeReservedAgainByAnotherUserAndBySameUser() throws Exception {
        UUID first = reserve(user, seatIds.get(0));
        release(user, first).andExpect(status().isOk());

        // uq_active_seat freed: another user can hold the same seat
        reserve(UUID.randomUUID(), seatIds.get(0));
        assertThat(seats.seatStatus(event, seatIds.get(0))).isEqualTo("HELD");
        // uq_active_scope freed: the same user can hold seats for this event again
        reserve(user, seatIds.get(1));
    }

    @Test
    void release_twice_secondCallReturns200WithSameState() throws Exception {
        UUID id = reserve(user, seatIds.get(0));
        release(user, id).andExpect(status().isOk());

        release(user, id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"))
                .andExpect(jsonPath("$.releaseReason").value("USER_RELEASED"));
        assertThat(count("SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = :id AND event_type = 'ReservationReleased'", id))
                .isEqualTo(1);
    }

    @Test
    void release_afterCheckout_returns409InvalidReservationState() throws Exception {
        UUID id = reserve(user, seatIds.get(0));
        reservations.setStatus(id, "PAYMENT_PENDING");   // stands in for checkout (S3)

        release(user, id)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_RESERVATION_STATE"));
        assertThat(seats.seatStatus(event, seatIds.get(0))).isEqualTo("HELD");
    }

    @Test
    void release_otherUsersReservation_returns404() throws Exception {
        UUID id = reserve(user, seatIds.get(0));

        release(UUID.randomUUID(), id)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESERVATION_NOT_FOUND"));
        assertThat(seats.seatStatus(event, seatIds.get(0))).isEqualTo("HELD");
    }

    @Test
    void get_ownReservation_returnsCurrentState() throws Exception {
        UUID id = reserve(user, seatIds.get(0), seatIds.get(1));

        mvc.perform(get("/api/v1/reservations/{id}", id).header("X-User-Id", user.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("HELD"))
                .andExpect(jsonPath("$.quantity").value(2))
                .andExpect(jsonPath("$.amountMinor").value(300_000));
    }

    private UUID reserve(UUID userId, UUID... seatIdsToReserve) throws Exception {
        StringBuilder ids = new StringBuilder();
        for (UUID s : seatIdsToReserve) {
            ids.append(ids.isEmpty() ? "" : ",").append('"').append(s).append('"');
        }
        String body = mvc.perform(post("/api/v1/reservations/seats")
                        .header("X-User-Id", userId.toString())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventId\":\"" + event + "\",\"seatIds\":[" + ids + "]}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(JsonPath.read(body, "$.reservationId"));
    }

    private ResultActions release(UUID userId, UUID reservationId) throws Exception {
        return mvc.perform(post("/api/v1/reservations/{id}/release", reservationId)
                .header("X-User-Id", userId.toString()));
    }

    private int count(String sql, UUID id) {
        return jdbc.sql(sql).param("id", JdbcTypes.toBytes(id)).query(Integer.class).single();
    }
}
