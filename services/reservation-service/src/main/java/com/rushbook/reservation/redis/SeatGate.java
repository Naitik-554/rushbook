package com.rushbook.reservation.redis;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis seat gate (design doc §5.2, §11, DD-03): rejects losers fast, never decides.
 *
 * <p>Key layout, one hash-tag slot per (event, section) so the multi-key scripts are legal in Redis Cluster:
 * <pre>
 *   seat:{eventId:sectionId}:seatId              string → reservationId, TTL expires_at + grace
 *   seatmap:{eventId:sectionId}                  hash seatId → A / H / S (read model, rebuilt from MySQL)
 *   idem:{eventId:sectionId}:userId:key          string → reservationId, TTL 24 h
 * </pre>
 *
 * <p>Script arguments (both scripts use the same KEYS layout):
 * <pre>
 *   KEYS[1] = idem key   KEYS[2] = seatmap key   KEYS[3..n] = seat keys
 *   reserve: ARGV[1] = reservationId, ARGV[2] = seat key expiry (epoch ms, for PXAT),
 *            ARGV[3] = idem TTL (ms, for PX), ARGV[4..] = seatIds, same order as KEYS[3..]
 *   release: ARGV[1] = reservationId, ARGV[2..] = seatIds, same order as KEYS[3..]
 * </pre>
 *
 * <p>Redis errors are not caught here: a connection failure is a {@code DataAccessResourceFailureException},
 * which the exception handler turns into 503 INVENTORY_UNAVAILABLE (DD-11, fail closed).
 */
@Component
public class SeatGate {

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> RESERVE = script("redis/reserve_seats.lua", List.class);
    private static final RedisScript<Long> RELEASE = script("redis/release_seats.lua", Long.class);

    private final StringRedisTemplate redis;

    public SeatGate(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Takes all seat keys or none, atomically (one Lua call). */
    public GateDecision reserve(UUID eventId, String sectionId, UUID userId, String idempotencyKey,
                                UUID reservationId, List<UUID> seatIds, Instant seatKeysExpireAt,
                                Duration idempotencyTtl) {
        List<String> args = new ArrayList<>();
        args.add(reservationId.toString());
        args.add(Long.toString(seatKeysExpireAt.toEpochMilli()));
        args.add(Long.toString(idempotencyTtl.toMillis()));
        seatIds.forEach(id -> args.add(id.toString()));

        List<?> reply = redis.execute(RESERVE, keys(eventId, sectionId, userId, idempotencyKey, seatIds),
                args.toArray());
        return parse(reply);
    }

    /**
     * Compare-and-delete: frees only the seat keys whose value is {@code reservationId}, so a late
     * compensation can never free a seat someone else now holds. Idempotent.
     *
     * @return number of seat keys freed
     */
    public long release(UUID eventId, String sectionId, UUID userId, String idempotencyKey,
                        UUID reservationId, List<UUID> seatIds) {
        List<String> args = new ArrayList<>();
        args.add(reservationId.toString());
        seatIds.forEach(id -> args.add(id.toString()));

        Long freed = redis.execute(RELEASE, keys(eventId, sectionId, userId, idempotencyKey, seatIds),
                args.toArray());
        return freed == null ? 0 : freed;
    }

    public static String slot(UUID eventId, String sectionId) {
        return "{" + eventId + ":" + sectionId + "}";
    }

    public static String seatKey(UUID eventId, String sectionId, UUID seatId) {
        return "seat:" + slot(eventId, sectionId) + ":" + seatId;
    }

    public static String seatMapKey(UUID eventId, String sectionId) {
        return "seatmap:" + slot(eventId, sectionId);
    }

    public static String idempotencyKey(UUID eventId, String sectionId, UUID userId, String key) {
        return "idem:" + slot(eventId, sectionId) + ":" + userId + ":" + key;
    }

    /** Spring sends EVALSHA and falls back to EVAL once per node when the script is not cached yet. */
    private static <T> RedisScript<T> script(String path, Class<T> resultType) {
        DefaultRedisScript<T> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(path));
        script.setResultType(resultType);
        return script;
    }

    private static List<String> keys(UUID eventId, String sectionId, UUID userId, String idempotencyKey,
                                     List<UUID> seatIds) {
        List<String> keys = new ArrayList<>(seatIds.size() + 2);
        keys.add(idempotencyKey(eventId, sectionId, userId, idempotencyKey));
        keys.add(seatMapKey(eventId, sectionId));
        seatIds.forEach(id -> keys.add(seatKey(eventId, sectionId, id)));
        return keys;
    }

    /** Reply shapes: {"OK"} | {"REPLAY", reservationId} | {"CONFLICT", seatId, seatId, ...}. */
    private static GateDecision parse(List<?> reply) {
        if (reply == null || reply.isEmpty()) {
            throw new IllegalStateException("reserve_seats.lua returned no reply");
        }
        String status = String.valueOf(reply.getFirst());
        return switch (status) {
            case "OK" -> GateDecision.ok();
            case "REPLAY" -> GateDecision.replay(UUID.fromString(String.valueOf(reply.get(1))));
            case "CONFLICT" -> GateDecision.conflict(reply.subList(1, reply.size()).stream()
                    .map(s -> UUID.fromString(String.valueOf(s))).toList());
            default -> throw new IllegalStateException("reserve_seats.lua returned unexpected reply " + reply);
        };
    }
}
