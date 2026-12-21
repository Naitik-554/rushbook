package com.rushbook.reservation.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.rushbook.reservation.redis.GateDecision.Outcome;
import com.rushbook.reservation.support.RedisTestcontainer;
import io.lettuce.core.cluster.SlotHash;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Spec for {@code reserve_seats.lua} and {@code release_seats.lua} (design doc §5.2, §11) against a real
 * Redis 7.4. No Spring context and no MySQL: this pins the scripts alone. Read {@link SeatGate} for the
 * KEYS / ARGV layout.
 */
@Testcontainers
class SeatGateIT {

    @Container
    static final GenericContainer<?> REDIS = RedisTestcontainer.newContainer();

    static final Duration IDEM_TTL = Duration.ofHours(24);
    static final String SECTION = "A";

    static final RedisScript<Long> PEXPIRETIME =
            new DefaultRedisScript<>("return redis.call('PEXPIRETIME', KEYS[1])", Long.class);

    static LettuceConnectionFactory factory;
    static StringRedisTemplate redis;
    static SeatGate gate;

    UUID event;
    UUID user;
    UUID seat1;
    UUID seat2;
    UUID seat3;
    Instant keysExpireAt;

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(RedisTestcontainer.PORT));
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
        gate = new SeatGate(redis);
    }

    @AfterAll
    static void disconnect() {
        factory.destroy();
    }

    @BeforeEach
    void freshEvent() {
        event = UUID.randomUUID();
        user = UUID.randomUUID();
        seat1 = UUID.randomUUID();
        seat2 = UUID.randomUUID();
        seat3 = UUID.randomUUID();
        keysExpireAt = Instant.now().plus(7, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MILLIS);
    }

    // ── reserve_seats.lua ────────────────────────────────────────────────────

    @Test
    void reserve_allSeatsFree_returnsOkAndSetsEverySeatKeyToReservationId() {
        UUID res = UUID.randomUUID();

        GateDecision decision = reserve(res, "k1", seat1, seat2);

        assertThat(decision.outcome()).isEqualTo(Outcome.OK);
        assertThat(seatKeyValue(seat1)).isEqualTo(res.toString());
        assertThat(seatKeyValue(seat2)).isEqualTo(res.toString());
        assertThat(seatKeyValue(seat3)).as("seat not requested").isNull();
    }

    @Test
    void reserve_allSeatsFree_marksRequestedSeatsHeldInSeatMap() {
        reserve(UUID.randomUUID(), "k1", seat1, seat2);

        assertThat(mapValue(seat1)).isEqualTo("H");
        assertThat(mapValue(seat2)).isEqualTo("H");
        assertThat(mapValue(seat3)).isNull();
    }

    @Test
    void reserve_allSeatsFree_seatKeysExpireExactlyAtGivenInstant() {
        reserve(UUID.randomUUID(), "k1", seat1, seat2);

        // PXAT, not PX: the absolute expiry must equal expires_at + grace, whatever the call latency.
        assertThat(pexpiretime(SeatGate.seatKey(event, SECTION, seat1))).isEqualTo(keysExpireAt.toEpochMilli());
        assertThat(pexpiretime(SeatGate.seatKey(event, SECTION, seat2))).isEqualTo(keysExpireAt.toEpochMilli());
    }

    @Test
    void reserve_allSeatsFree_storesIdempotencyKeyWith24hTtl() {
        UUID res = UUID.randomUUID();

        reserve(res, "k1", seat1);

        String idemKey = SeatGate.idempotencyKey(event, SECTION, user, "k1");
        assertThat(redis.opsForValue().get(idemKey)).isEqualTo(res.toString());
        assertThat(redis.getExpire(idemKey, TimeUnit.MILLISECONDS))
                .isBetween(IDEM_TTL.minusSeconds(5).toMillis(), IDEM_TTL.toMillis());
    }

    @Test
    void reserve_oneSeatTaken_returnsConflictListingOnlyTakenSeatsAndWritesNothing() {
        UUID other = UUID.randomUUID();
        reserve(other, "other-key", seat2);

        GateDecision decision = reserve(UUID.randomUUID(), "k1", seat1, seat2, seat3);

        assertThat(decision.outcome()).isEqualTo(Outcome.CONFLICT);
        assertThat(decision.takenSeats()).containsExactly(seat2);
        // All or none: the free seats were not taken, the idempotency key was not stored.
        assertThat(seatKeyValue(seat1)).isNull();
        assertThat(seatKeyValue(seat3)).isNull();
        assertThat(seatKeyValue(seat2)).isEqualTo(other.toString());
        assertThat(mapValue(seat1)).isNull();
        assertThat(redis.hasKey(SeatGate.idempotencyKey(event, SECTION, user, "k1"))).isFalse();
    }

    @Test
    void reserve_allSeatsTaken_listsEveryTakenSeat() {
        reserve(UUID.randomUUID(), "a", seat1);
        reserve(UUID.randomUUID(), "b", seat3);

        GateDecision decision = reserve(UUID.randomUUID(), "k1", seat1, seat2, seat3);

        assertThat(decision.outcome()).isEqualTo(Outcome.CONFLICT);
        assertThat(decision.takenSeats()).containsExactlyInAnyOrder(seat1, seat3);
    }

    @Test
    void reserve_sameIdempotencyKeyWhileSeatsHeld_returnsReplayNotConflict() {
        UUID first = UUID.randomUUID();
        reserve(first, "k1", seat1, seat2);

        // Retry: new reservation id, seats now held by the first attempt. Replay is checked first.
        GateDecision decision = reserve(UUID.randomUUID(), "k1", seat1, seat2);

        assertThat(decision.outcome()).isEqualTo(Outcome.REPLAY);
        assertThat(decision.replayOf()).isEqualTo(first);
        assertThat(seatKeyValue(seat1)).isEqualTo(first.toString());
    }

    @Test
    void keys_ofOneSection_shareOneClusterSlot() {
        int slot = SlotHash.getSlot(SeatGate.seatKey(event, SECTION, seat1));

        assertThat(SlotHash.getSlot(SeatGate.seatKey(event, SECTION, seat2))).isEqualTo(slot);
        assertThat(SlotHash.getSlot(SeatGate.seatMapKey(event, SECTION))).isEqualTo(slot);
        assertThat(SlotHash.getSlot(SeatGate.idempotencyKey(event, SECTION, user, "k1"))).isEqualTo(slot);
    }

    // ── release_seats.lua ────────────────────────────────────────────────────

    @Test
    void release_ownSeats_deletesSeatKeysAndMarksSeatMapAvailable() {
        UUID res = UUID.randomUUID();
        reserve(res, "k1", seat1, seat2);

        long freed = gate.release(event, SECTION, user, "k1", res, List.of(seat1, seat2));

        assertThat(freed).isEqualTo(2);
        assertThat(seatKeyValue(seat1)).isNull();
        assertThat(seatKeyValue(seat2)).isNull();
        assertThat(mapValue(seat1)).isEqualTo("A");
        assertThat(mapValue(seat2)).isEqualTo("A");
    }

    @Test
    void release_seatHeldByAnotherReservation_leavesKeyAndMapUntouched() {
        UUID holder = UUID.randomUUID();
        reserve(holder, "holder-key", seat1);

        // A late compensation from a loser must never free the winner's seat.
        long freed = gate.release(event, SECTION, user, "k1", UUID.randomUUID(), List.of(seat1));

        assertThat(freed).isZero();
        assertThat(seatKeyValue(seat1)).isEqualTo(holder.toString());
        assertThat(mapValue(seat1)).isEqualTo("H");
    }

    @Test
    void release_mixedOwnership_freesOnlyOwnSeats() {
        UUID mine = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        reserve(mine, "k1", seat1);
        reserve(other, "k2", seat2);

        long freed = gate.release(event, SECTION, user, "k1", mine, List.of(seat1, seat2));

        assertThat(freed).isEqualTo(1);
        assertThat(seatKeyValue(seat1)).isNull();
        assertThat(seatKeyValue(seat2)).isEqualTo(other.toString());
        assertThat(mapValue(seat2)).isEqualTo("H");
    }

    @Test
    void release_twice_secondCallIsNoOp() {
        UUID res = UUID.randomUUID();
        reserve(res, "k1", seat1);
        gate.release(event, SECTION, user, "k1", res, List.of(seat1));

        long freed = gate.release(event, SECTION, user, "k1", res, List.of(seat1));

        assertThat(freed).isZero();
        assertThat(mapValue(seat1)).isEqualTo("A");
    }

    @Test
    void release_deletesIdempotencyKeyOnlyWhenItPointsToReleasingReservation() {
        UUID res = UUID.randomUUID();
        reserve(res, "k1", seat1);
        String idemKey = SeatGate.idempotencyKey(event, SECTION, user, "k1");

        gate.release(event, SECTION, user, "k1", UUID.randomUUID(), List.of(seat1));
        assertThat(redis.opsForValue().get(idemKey)).as("not ours: kept").isEqualTo(res.toString());

        gate.release(event, SECTION, user, "k1", res, List.of(seat1));
        assertThat(redis.hasKey(idemKey)).as("ours: deleted so a retry is decided again").isFalse();
    }

    @Test
    void reserve_afterRelease_succeedsForAnotherReservation() {
        UUID first = UUID.randomUUID();
        reserve(first, "k1", seat1);
        gate.release(event, SECTION, user, "k1", first, List.of(seat1));

        UUID second = UUID.randomUUID();
        GateDecision decision = gate.reserve(event, SECTION, UUID.randomUUID(), "k2", second, List.of(seat1),
                keysExpireAt, IDEM_TTL);

        assertThat(decision.outcome()).isEqualTo(Outcome.OK);
        assertThat(seatKeyValue(seat1)).isEqualTo(second.toString());
        assertThat(mapValue(seat1)).isEqualTo("H");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private GateDecision reserve(UUID reservationId, String key, UUID... seats) {
        return gate.reserve(event, SECTION, user, key, reservationId, List.of(seats), keysExpireAt, IDEM_TTL);
    }

    private String seatKeyValue(UUID seat) {
        return redis.opsForValue().get(SeatGate.seatKey(event, SECTION, seat));
    }

    private String mapValue(UUID seat) {
        return redis.<String, String>opsForHash().get(SeatGate.seatMapKey(event, SECTION), seat.toString());
    }

    private Long pexpiretime(String key) {
        return redis.execute(PEXPIRETIME, List.of(key));
    }
}
