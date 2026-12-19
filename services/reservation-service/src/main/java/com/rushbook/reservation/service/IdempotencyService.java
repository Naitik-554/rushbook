package com.rushbook.reservation.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rushbook.reservation.dao.IdempotencyDao;
import com.rushbook.reservation.exception.IdempotencyConflictException;

import org.springframework.stereotype.Service;

/**
 * Idempotency-Key handling (DD-22, design doc §13). MySQL is the guarantee; a Redis fast path
 * is added with the Redis gate. Generic so it can move to libs/rushbook-idempotency in S2.
 */
@Service
public class IdempotencyService {

    static final Duration RETENTION = Duration.ofHours(24);

    private final IdempotencyDao dao;
    private final ObjectMapper json;

    public IdempotencyService(IdempotencyDao dao, ObjectMapper json) {
        this.dao = dao;
        this.json = json;
    }

    /** SHA-256 of the scope and a canonical form of the request (the caller makes it canonical, e.g. sorted ids). */
    public byte[] fingerprint(String scope, String canonicalRequest) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            return sha256.digest((scope + '\n' + canonicalRequest).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available in the JDK", e);
        }
    }

    /**
     * The stored response for this key, if the key was used before.
     *
     * @throws IdempotencyConflictException if the key was used with a different request
     */
    public <T> Optional<T> findReplay(UUID userId, String scope, String key, byte[] fingerprint, Class<T> type) {
        return dao.find(userId, scope, key).map(stored -> {
            if (!Arrays.equals(stored.fingerprint(), fingerprint)) {
                throw new IdempotencyConflictException();
            }
            return read(stored.body(), type);
        });
    }

    /**
     * Stores the response under the key, in the caller's transaction. Call it BEFORE the guarded
     * inventory update, so a concurrent duplicate blocks on this key instead of on the seats.
     *
     * @return false if a concurrent request with the same key committed first (caller should replay)
     */
    public boolean record(UUID userId, String scope, String key, byte[] fingerprint, int status,
                          Object response, UUID resourceId, Instant now) {
        return dao.tryInsert(userId, scope, key, fingerprint, status, write(response), resourceId,
                now, now.plus(RETENTION));
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise idempotent response", e);
        }
    }

    private <T> T read(String body, Class<T> type) {
        try {
            return json.readValue(body, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot read stored idempotent response", e);
        }
    }
}
