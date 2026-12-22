package com.rushbook.reservation.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Connection;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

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

/**
 * DB connection pool exhausted (S1 review fix). Hikari waits {@code connection-timeout}, then a
 * {@code @Transactional} method fails with {@code CannotCreateTransactionException}, which is not a
 * {@code DataAccessException}. It must still leave as 503 INVENTORY_UNAVAILABLE + Retry-After, never as 500:
 * the request did nothing, so the client may retry with the same Idempotency-Key.
 *
 * <p>Setup: a pool of ONE connection and the 250 ms minimum timeout; the test holds that connection, so every
 * request in the block below waits 250 ms and gives up.
 */
@SpringBootTest(properties = {
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.minimum-idle=1",
        "spring.datasource.hikari.connection-timeout=250"
})
@AutoConfigureMockMvc
@Import({MySqlTestcontainer.class, RedisTestcontainer.class})
class DbPoolExhaustedIT {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    DataSource dataSource;

    UUID event;
    UUID user;
    List<UUID> seats;
    UUID heldReservation;

    @BeforeEach
    void setUp() {
        SeatFixtures seatFixtures = new SeatFixtures(jdbc);
        event = UUID.randomUUID();
        user = UUID.randomUUID();
        seats = seatFixtures.createSeats(event, "A", 1, 150_000);
        heldReservation = new ReservationFixtures(jdbc).insert(user, event, "HELD", null);
    }

    @Test
    void get_poolExhausted_returns503WithRetryAfter() throws Exception {
        try (Connection hogged = dataSource.getConnection()) {   // the only connection in the pool
            assertUnavailable(mvc.perform(get("/api/v1/reservations/{id}", heldReservation)
                    .header("X-User-Id", user.toString())));
        }
    }

    @Test
    void release_poolExhausted_returns503AndReservationStaysHeld() throws Exception {
        try (Connection hogged = dataSource.getConnection()) {
            assertUnavailable(mvc.perform(post("/api/v1/reservations/{id}/release", heldReservation)
                    .header("X-User-Id", user.toString())));
        }
        assertThat(new ReservationFixtures(jdbc).row(heldReservation).get("status")).isEqualTo("HELD");
    }

    @Test
    void reserveSeats_poolExhausted_returns503AndWritesNothing() throws Exception {
        UUID otherUser = UUID.randomUUID();
        try (Connection hogged = dataSource.getConnection()) {
            assertUnavailable(mvc.perform(post("/api/v1/reservations/seats")
                    .header("X-User-Id", otherUser.toString())
                    .header("Idempotency-Key", "key-1")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"eventId\":\"" + event + "\",\"seatIds\":[\"" + seats.getFirst() + "\"]}")));
        }
        SeatFixtures seatFixtures = new SeatFixtures(jdbc);
        assertThat(seatFixtures.seatStatus(event, seats.getFirst())).isEqualTo("AVAILABLE");
        assertThat(seatFixtures.countReservations(otherUser)).isZero();
        assertThat(seatFixtures.countIdempotencyKeys(otherUser)).isZero();
    }

    @Test
    void afterPoolFrees_sameRequest_succeeds() throws Exception {
        try (Connection hogged = dataSource.getConnection()) {
            mvc.perform(get("/api/v1/reservations/{id}", heldReservation).header("X-User-Id", user.toString()))
                    .andExpect(status().isServiceUnavailable());
        }
        // connection back in the pool: the retry the 503 asked for now works
        mvc.perform(get("/api/v1/reservations/{id}", heldReservation).header("X-User-Id", user.toString()))
                .andExpect(status().isOk());
    }

    private static void assertUnavailable(ResultActions result) throws Exception {
        result.andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.code").value("INVENTORY_UNAVAILABLE"));
    }
}
