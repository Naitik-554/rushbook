package com.rushbook.reservation.controller;

import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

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

/** GET /api/v1/events/{eventId}/seats (Task 4). */
@SpringBootTest
@AutoConfigureMockMvc
@Import({MySqlTestcontainer.class, RedisTestcontainer.class})
class SeatMapIT {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    UUID event;
    List<UUID> sectionA;

    @BeforeEach
    void setUp() {
        SeatFixtures seats = new SeatFixtures(jdbc);
        event = UUID.randomUUID();
        sectionA = seats.createSeats(event, "A", 12, 150_000);   // labels 1..12: checks natural order
        seats.createSeats(event, "B", 2, 90_000);
    }

    @Test
    void seatMap_afterHold_showsHeldSeatAndCountsWithoutOwner() throws Exception {
        mvc.perform(post("/api/v1/reservations/seats")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .header("Idempotency-Key", "k1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventId\":\"" + event + "\",\"seatIds\":[\"" + sectionA.get(0) + "\"]}"))
                .andExpect(status().isCreated());

        mvc.perform(get("/api/v1/events/{id}/seats", event).param("section", "A"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.section").value("A"))
                .andExpect(jsonPath("$.counts.available").value(11))
                .andExpect(jsonPath("$.counts.held").value(1))
                .andExpect(jsonPath("$.counts.sold").value(0))
                .andExpect(jsonPath("$.seats[0].status").value("HELD"))
                .andExpect(jsonPath("$.seats[0].reservationId").doesNotExist())
                .andExpect(jsonPath("$.seats[*].seat",
                        contains("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12")));
    }

    @Test
    void seatMap_withoutSection_returnsAllSections() throws Exception {
        mvc.perform(get("/api/v1/events/{id}/seats", event))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.seats.length()").value(14))
                .andExpect(jsonPath("$.counts.available").value(14));
    }

    @Test
    void seatMap_unknownEvent_returns404() throws Exception {
        mvc.perform(get("/api/v1/events/{id}/seats", UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("EVENT_NOT_FOUND"));
    }
}
