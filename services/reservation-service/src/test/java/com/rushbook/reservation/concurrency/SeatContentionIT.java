package com.rushbook.reservation.concurrency;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.rushbook.reservation.dao.JdbcTypes;
import com.rushbook.reservation.fixtures.SeatFixtures;
import com.rushbook.reservation.support.MySqlTestcontainer;
import com.rushbook.reservation.support.RedisTestcontainer;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The headline proof (Task 6): 200 concurrent HTTP requests for the same seat; exactly one wins,
 * and SQL afterwards shows no double booking. Real Tomcat on a random port, real MySQL.
 * Repeated 5 times, each with a fresh event and seat.
 */
// accept-count: Tomcat's queue for connections not yet accepted (default 100). 200 brand-new
// connections arriving at once overflow it and the OS refuses the rest (ConnectException).
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.tomcat.accept-count=500")
@Import({MySqlTestcontainer.class, RedisTestcontainer.class})
class SeatContentionIT {

    static final int THREADS = 200;

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @RepeatedTest(5)
    void reserveSameSeat_200ConcurrentUsers_exactlyOneWinsAndNoDoubleBooking() throws Exception {
        // ── Arrange: a fresh event with exactly ONE seat ─────────────────────────────
        UUID event = UUID.randomUUID();
        UUID seat = new SeatFixtures(jdbc).createSeats(event, "A", 1, 150_000).getFirst();

        // ── Act: 200 threads wait at a start barrier, then fire together ─────────────
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        List<Integer> statuses = new ArrayList<>();
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                UUID user = UUID.randomUUID();   // own user per request, or uq_active_scope would interfere
                Callable<Integer> task = () -> {
                    ready.countDown();
                    start.await();
                    return reserve(user, event, seat);
                };
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();   // everyone at the line
            start.countDown();                                         // the gun
            for (Future<Integer> f : futures) {
                statuses.add(f.get(60, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        // ── Assert HTTP: exactly one winner, every loser a clean 409, no 500/503 ─────
        Map<Integer, Long> byStatus = statuses.stream()
                .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
        assertThat(byStatus).containsOnly(Map.entry(201, 1L), Map.entry(409, (long) THREADS - 1));

        // ── Assert SQL invariants ─────────────────────────────────────────────────────
        byte[] e = JdbcTypes.toBytes(event);
        assertThat(queryInt("SELECT COUNT(*) FROM reservations WHERE scope_id = :e AND status = 'HELD'", e)).isEqualTo(1);
        assertThat(queryInt("SELECT COUNT(*) FROM reservations WHERE scope_id = :e", e)).isEqualTo(1);
        assertThat(queryInt("""
                SELECT COUNT(*) FROM event_seats s JOIN reservations r ON r.id = s.reservation_id
                 WHERE s.event_id = :e AND s.status = 'HELD' AND r.status = 'HELD'""", e)).isEqualTo(1);
        assertThat(queryInt("SELECT COUNT(*) FROM reservation_seats WHERE event_id = :e AND active", e)).isEqualTo(1);
        assertThat(queryInt("""
                SELECT COUNT(*) FROM outbox_events o JOIN reservations r ON r.id = o.aggregate_id
                 WHERE r.scope_id = :e AND o.event_type = 'ReservationHeld'""", e)).isEqualTo(1);
        assertThat(queryInt("""
                SELECT COUNT(*) FROM idempotency_keys k JOIN reservations r ON r.id = k.resource_id
                 WHERE r.scope_id = :e""", e)).isEqualTo(1);   // the 199 losers left no trace
    }

    /** One real HTTP request through Tomcat; returns the status code. */
    private int reserve(UUID user, UUID event, UUID seat) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/reservations/seats"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("X-User-Id", user.toString())
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"eventId\":\"" + event + "\",\"seatIds\":[\"" + seat + "\"]}"))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    /** Runs a COUNT(*) query with the event id bound as :e. */
    private int queryInt(String sql, byte[] event) {
        return jdbc.sql(sql).param("e", event).query(Integer.class).single();
    }
}
