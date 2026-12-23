package com.rushbook.auth.controller;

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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.jayway.jsonpath.JsonPath;
import com.rushbook.auth.support.MySqlTestcontainer;
import com.rushbook.auth.util.OpaqueTokens;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * One refresh token, 10 requests at the same instant. The conditional {@code UPDATE ... WHERE status = 'ACTIVE'}
 * lets exactly one rotate; the other nine see a used token, which is reuse, so they revoke the family,
 * including the winner's new token. Strict on purpose (design doc §14.2): a client must not refresh in parallel.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(MySqlTestcontainer.class)
class RefreshRaceIT {

    static final int THREADS = 10;
    static final String PASSWORD = "correct-horse-42";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @RepeatedTest(5)
    void refresh_sameTokenConcurrently_exactlyOneRotationThenFamilyRevoked() throws Exception {
        String email = "refresh-race-" + UUID.randomUUID() + "@example.com";
        assertThat(post("/api/v1/auth/register", "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}")
                .statusCode()).isEqualTo(201);
        HttpResponse<String> login = post("/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        String token = JsonPath.read(login.body(), "$.refreshToken");

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        List<HttpResponse<String>> responses = new ArrayList<>();
        try {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return post("/api/v1/auth/refresh", "{\"refreshToken\":\"" + token + "\"}");
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<HttpResponse<String>> f : futures) {
                responses.add(f.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        Map<Integer, Long> byStatus = responses.stream()
                .collect(Collectors.groupingBy(HttpResponse::statusCode, Collectors.counting()));
        assertThat(byStatus).containsOnly(Map.entry(200, 1L), Map.entry(401, (long) THREADS - 1));

        // Exactly two rows: the presented token (ROTATED) and the winner's new one, revoked by the losers.
        String winnersToken = responses.stream().filter(r -> r.statusCode() == 200)
                .map(r -> (String) JsonPath.read(r.body(), "$.refreshToken")).findFirst().orElseThrow();
        assertThat(statusOf(token)).isEqualTo("ROTATED");
        assertThat(statusOf(winnersToken)).isEqualTo("REVOKED");
        Map<String, Long> rows = jdbc.sql("""
                        SELECT rt.status FROM refresh_tokens rt JOIN users u ON u.id = rt.user_id
                        WHERE u.email = :e""").param("e", email).query(String.class).list().stream()
                .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
        assertThat(rows).containsOnly(Map.entry("ROTATED", 1L), Map.entry("REVOKED", 1L));
    }

    private String statusOf(String token) {
        return jdbc.sql("SELECT status FROM refresh_tokens WHERE token_hash = :h")
                .param("h", OpaqueTokens.sha256(token)).query(String.class).single();
    }

    private HttpResponse<String> post(String path, String json) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
