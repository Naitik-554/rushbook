package com.rushbook.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** Unit spec for the replay rules (design doc §13). The SQL itself is covered by the services' ITs on MySQL. */
class IdempotencyServiceTest {

    record Body(String id, int amount) {
    }

    final IdempotencyDao dao = mock(IdempotencyDao.class);
    final IdempotencyService service = new IdempotencyService(dao, new ObjectMapper());
    final UUID user = UUID.randomUUID();

    @Test
    void fingerprint_sameScopeAndRequest_isStable() {
        assertThat(service.fingerprint("POST /x", "a")).isEqualTo(service.fingerprint("POST /x", "a"));
    }

    @Test
    void fingerprint_differentScopeOrRequest_differs() {
        byte[] base = service.fingerprint("POST /x", "a");

        assertThat(service.fingerprint("POST /y", "a")).isNotEqualTo(base);
        assertThat(service.fingerprint("POST /x", "b")).isNotEqualTo(base);
    }

    @Test
    void findReplay_unknownKey_returnsEmpty() {
        when(dao.find(user, "s", "k")).thenReturn(Optional.empty());

        assertThat(service.findReplay(user, "s", "k", new byte[] {1}, Body.class)).isEmpty();
    }

    @Test
    void findReplay_sameFingerprint_returnsStoredBody() {
        byte[] fp = service.fingerprint("s", "req");
        when(dao.find(user, "s", "k"))
                .thenReturn(Optional.of(new IdempotencyDao.StoredResponse(fp, 201, "{\"id\":\"r1\",\"amount\":5}")));

        assertThat(service.findReplay(user, "s", "k", fp, Body.class)).contains(new Body("r1", 5));
    }

    @Test
    void findReplay_differentFingerprint_throwsConflict() {
        when(dao.find(user, "s", "k")).thenReturn(Optional.of(
                new IdempotencyDao.StoredResponse(service.fingerprint("s", "old"), 201, "{}")));

        assertThatThrownBy(() -> service.findReplay(user, "s", "k", service.fingerprint("s", "new"), Body.class))
                .isInstanceOf(IdempotencyConflictException.class)
                .satisfies(e -> assertThat(((IdempotencyConflictException) e).code().name())
                        .isEqualTo("IDEMPOTENCY_CONFLICT"));
    }

    @Test
    void record_storesSerialisedBodyWith24hExpiry() {
        Instant now = Instant.parse("2026-12-21T10:00:00Z");
        UUID resource = UUID.randomUUID();
        when(dao.tryInsert(any(), any(), any(), any(), anyInt(), any(), any(), any(), any())).thenReturn(true);

        boolean inserted = service.record(user, "s", "k", new byte[] {1}, 201, new Body("r1", 5), resource, now);

        assertThat(inserted).isTrue();
        verify(dao).tryInsert(eq(user), eq("s"), eq("k"), any(), eq(201), eq("{\"id\":\"r1\",\"amount\":5}"),
                eq(resource), eq(now), eq(now.plus(Duration.ofHours(24))));
    }
}
