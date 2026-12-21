package com.rushbook.reservation.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.UUID;

import com.rushbook.reservation.fixtures.SeatFixtures;
import com.rushbook.reservation.support.MySqlTestcontainer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * DD-11: Redis down means fail closed. Reservations answer 503 INVENTORY_UNAVAILABLE with Retry-After
 * and allocate nothing; there is no DB-only fallback (it would expose MySQL to the full crowd).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(MySqlTestcontainer.class)
class RedisDownIT {

    @DynamicPropertySource
    static void deadRedis(DynamicPropertyRegistry registry) throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {   // grab a free port, then close it: nothing listens
            closedPort = socket.getLocalPort();
        }
        registry.add("spring.data.redis.host", () -> "localhost");
        registry.add("spring.data.redis.port", () -> closedPort);
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Test
    void reserveSeats_redisUnreachable_returns503WithRetryAfterAndWritesNothing() throws Exception {
        SeatFixtures fixtures = new SeatFixtures(jdbc);
        UUID event = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        List<UUID> seats = fixtures.createSeats(event, "A", 1, 150_000);

        mvc.perform(post("/api/v1/reservations/seats")
                        .header("X-User-Id", user.toString())
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventId\":\"" + event + "\",\"seatIds\":[\"" + seats.getFirst() + "\"]}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("INVENTORY_UNAVAILABLE"));

        assertThat(fixtures.seatStatus(event, seats.getFirst())).isEqualTo("AVAILABLE");
        assertThat(fixtures.countReservations(user)).isZero();
        assertThat(fixtures.countIdempotencyKeys(user)).isZero();
    }
}
