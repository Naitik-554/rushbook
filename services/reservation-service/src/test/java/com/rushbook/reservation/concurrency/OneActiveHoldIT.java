package com.rushbook.reservation.concurrency;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.rushbook.data.JdbcTypes;
import com.rushbook.reservation.fixtures.SeatFixtures;
import com.rushbook.reservation.redis.SeatGate;
import com.rushbook.reservation.support.MySqlTestcontainer;
import com.rushbook.reservation.support.RedisTestcontainer;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * One active hold per user per event, under a race (S1 review fix). The same user fires two requests at once
 * for DIFFERENT seats with different Idempotency-Keys: the Redis gate lets both through (no shared seat key),
 * so only MySQL's {@code uq_active_scope} unique key can stop the second hold.
 * Expected: one 201, one 409 ACTIVE_HOLD_EXISTS, one active reservation, and the loser's seat free in both
 * MySQL and Redis (compensation).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({MySqlTestcontainer.class, RedisTestcontainer.class})
class OneActiveHoldIT {

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    StringRedisTemplate redis;

    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    record Reply(UUID seat, int status, String body) {
    }

    @RepeatedTest(5)
    void reserveSeats_sameUserTwoSeatsConcurrently_oneHoldWinsOtherGets409() throws Exception {
        UUID event = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        List<UUID> seats = new SeatFixtures(jdbc).createSeats(event, "A", 2, 150_000);

        List<Reply> replies = race(user, event, seats);

        // ── HTTP: exactly one winner, the other a clean 409 ACTIVE_HOLD_EXISTS ───────
        List<Reply> won = replies.stream().filter(r -> r.status() == 201).toList();
        List<Reply> lost = replies.stream().filter(r -> r.status() == 409).toList();
        assertThat(won).as("replies %s", replies).hasSize(1);
        assertThat(lost).as("replies %s", replies).hasSize(1);
        assertThat(lost.getFirst().body()).contains("ACTIVE_HOLD_EXISTS");
        UUID winnerSeat = won.getFirst().seat();
        UUID loserSeat = lost.getFirst().seat();

        // ── MySQL: one active reservation, only the winner's seat held ───────────────
        byte[] e = JdbcTypes.toBytes(event);
        byte[] u = JdbcTypes.toBytes(user);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM reservations WHERE scope_id = :e AND user_id = :u")
                .param("e", e).param("u", u).query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM reservation_seats WHERE event_id = :e AND active")
                .param("e", e).query(Integer.class).single()).isEqualTo(1);
        SeatFixtures fixtures = new SeatFixtures(jdbc);
        assertThat(fixtures.seatStatus(event, winnerSeat)).isEqualTo("HELD");
        assertThat(fixtures.seatStatus(event, loserSeat)).isEqualTo("AVAILABLE");
        assertThat(fixtures.countIdempotencyKeys(user)).isEqualTo(1);   // the loser's key row rolled back

        // ── Redis: the loser's seat key was compensated, the winner's kept ───────────
        assertThat(redis.hasKey(SeatGate.seatKey(event, "A", winnerSeat))).isTrue();
        assertThat(redis.hasKey(SeatGate.seatKey(event, "A", loserSeat))).isFalse();
    }

    /** Two threads, one per seat, released together by a start barrier. */
    private List<Reply> race(UUID user, UUID event, List<UUID> seats) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(seats.size());
        CountDownLatch ready = new CountDownLatch(seats.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Reply>> futures = new ArrayList<>();
            for (UUID seat : seats) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return reserve(user, event, seat);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Reply> replies = new ArrayList<>();
            for (Future<Reply> f : futures) {
                replies.add(f.get(30, TimeUnit.SECONDS));
            }
            return replies;
        } finally {
            pool.shutdownNow();
        }
    }

    private Reply reserve(UUID user, UUID event, UUID seat) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/reservations/seats"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("X-User-Id", user.toString())
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"eventId\":\"" + event + "\",\"seatIds\":[\"" + seat + "\"]}"))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        return new Reply(seat, response.statusCode(), response.body());
    }
}
