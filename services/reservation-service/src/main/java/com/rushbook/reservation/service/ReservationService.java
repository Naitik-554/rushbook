package com.rushbook.reservation.service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.rushbook.idempotency.IdempotencyService;
import com.rushbook.reservation.config.ReservationProperties;
import com.rushbook.reservation.dao.ReservationDao;
import com.rushbook.reservation.dao.SeatDao;
import com.rushbook.reservation.dto.ReservationResponse;
import com.rushbook.reservation.dto.ReservationView;
import com.rushbook.reservation.dto.ReserveSeatsRequest;
import com.rushbook.reservation.dto.event.ReservationHeldPayload;
import com.rushbook.reservation.exception.InvalidReservationStateException;
import com.rushbook.reservation.exception.ReservationNotFoundException;
import com.rushbook.reservation.exception.SeatUnavailableException;
import com.rushbook.reservation.model.ReleaseReason;
import com.rushbook.reservation.model.Reservation;
import com.rushbook.reservation.model.ReservationStatus;
import com.rushbook.reservation.model.Seat;
import com.rushbook.reservation.model.SeatSelection;
import com.rushbook.reservation.redis.GateDecision;
import com.rushbook.reservation.redis.SeatGate;
import com.rushbook.data.IdGenerator;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Seat reservation use cases (design doc §5.2). Reserve runs the Redis gate first, OUTSIDE any
 * transaction, then the MySQL part in one transaction. Redis gates, MySQL decides.
 */
@Service
public class ReservationService {

    private static final Logger log = LoggerFactory.getLogger(ReservationService.class);

    static final String RESERVE_SEATS_SCOPE = "POST /api/v1/reservations/seats";
    static final String RESERVATION_HELD = "ReservationHeld";

    private final SeatDao seatDao;
    private final ReservationDao reservationDao;
    private final IdempotencyService idempotency;
    private final ReservationEvents events;
    private final InventoryReleaser inventory;
    private final IdGenerator ids;
    private final Clock clock;
    private final ReservationProperties properties;
    private final SeatGate gate;
    private final TransactionTemplate transactions;
    private final Counter gateRejections;
    private final Counter dbGuardRejections;

    public ReservationService(SeatDao seatDao, ReservationDao reservationDao, IdempotencyService idempotency,
                              ReservationEvents events, InventoryReleaser inventory, IdGenerator ids, Clock clock,
                              ReservationProperties properties, SeatGate gate,
                              PlatformTransactionManager transactionManager, MeterRegistry meters) {
        this.seatDao = seatDao;
        this.reservationDao = reservationDao;
        this.idempotency = idempotency;
        this.events = events;
        this.inventory = inventory;
        this.ids = ids;
        this.clock = clock;
        this.properties = properties;
        this.gate = gate;
        this.transactions = new TransactionTemplate(transactionManager);
        // Design doc §16: gate rejections = contention absorbed; DB guard rejections = Redis drift signal (~0).
        this.gateRejections = Counter.builder("rushbook.redis.gate.rejections").tag("type", "seat")
                .description("Requests rejected by the Redis gate").register(meters);
        this.dbGuardRejections = Counter.builder("rushbook.db.guard.rejections").tag("type", "seat")
                .description("Redis winners rejected by the MySQL guard (Redis drift)").register(meters);
    }

    /**
     * Reserves 1-6 seats of one section (design doc §5.2, §13).
     *
     * <ol>
     *   <li>Replay: same user + key + request returns the stored response (200); a different request is 422.</li>
     *   <li>Validate the selection (shape only; availability is decided by the UPDATE, never by the read).</li>
     *   <li>Redis gate ({@code reserve_seats.lua}), no transaction open: CONFLICT is a 409 without any DB write.
     *       Redis unreachable throws, which becomes 503 (DD-11: fail closed, no DB-only fallback).</li>
     *   <li>MySQL decides in ONE transaction ({@link #persist}). If it rejects a seat Redis let through,
     *       Redis was stale: count it, compensate with compare-and-delete, answer 409.</li>
     * </ol>
     */
    public ReservationResult reserveSeats(UUID userId, String idempotencyKey, ReserveSeatsRequest request) {
        UUID eventId = request.eventId();
        List<UUID> seatIds = request.seatIds();

        // ── A. Fingerprint + replay ──────────────────────────────────────────
        // Sorted: the same seats in another order are the same request.
        String canonical = eventId + ":" + seatIds.stream().map(UUID::toString).sorted().toList();
        byte[] fingerprint = idempotency.fingerprint(RESERVE_SEATS_SCOPE, canonical);

        Optional<ReservationResponse> replay = idempotency.findReplay(
                userId, RESERVE_SEATS_SCOPE, idempotencyKey, fingerprint, ReservationResponse.class);
        if (replay.isPresent()) {
            return ReservationResult.replayed(replay.get());
        }

        // ── B. Load, validate, build ─────────────────────────────────────────
        List<Seat> seats = SeatSelection.validate(seatIds,
                seatDao.findSeats(eventId, seatIds), properties.maxSeatsPerReservation());
        Reservation reservation = Reservation.holdSeats(ids.newId(), userId, eventId, seats,
                idempotencyKey, clock.instant(), properties.holdDuration());
        ReservationResponse response = ReservationResponse.of(reservation, seats);
        String sectionId = seats.getFirst().sectionId();

        // ── C. Redis gate: reject losers without touching MySQL ──────────────
        GateDecision decision = gate.reserve(eventId, sectionId, userId, idempotencyKey, reservation.id(), seatIds,
                reservation.expiresAt().plus(properties.gate().seatKeyGrace()), properties.gate().idempotencyTtl());
        if (decision.outcome() == GateDecision.Outcome.CONFLICT) {
            gateRejections.increment();
            throw new SeatUnavailableException(decision.takenSeats());
        }
        // REPLAY: Redis saw this key, but only MySQL knows the outcome. Run the DB part without our own
        // seat keys: its idempotency row waits for the first request and replays it (or decides afresh
        // if that one rolled back). OK: the seat keys now carry our reservation id.
        boolean tookSeatKeys = decision.outcome() == GateDecision.Outcome.OK;

        // ── D. MySQL decides ─────────────────────────────────────────────────
        ReservationResult result;
        try {
            result = transactions.execute(tx -> persist(userId, idempotencyKey, fingerprint, reservation, seats,
                    response));
        } catch (SeatUnavailableException e) {
            if (tookSeatKeys) {
                dbGuardRejections.increment();
                log.warn("DB guard rejected a Redis gate winner (Redis drift) reservationId={} eventId={} seats={}",
                        reservation.id(), eventId, e.properties().get("seats"));
                compensate(reservation, sectionId, seatIds);
            }
            throw e;
        } catch (RuntimeException e) {
            if (tookSeatKeys) {
                compensate(reservation, sectionId, seatIds);
            }
            throw e;
        }
        if (tookSeatKeys && result.replayed()) {
            compensate(reservation, sectionId, seatIds);   // a concurrent duplicate won the key row: drop our keys
        }
        return result;
    }

    /**
     * The DB part of reserve, in ONE transaction: idempotency row, conditional UPDATE, inserts.
     * Any RuntimeException rolls the whole transaction back.
     */
    private ReservationResult persist(UUID userId, String idempotencyKey, byte[] fingerprint,
                                      Reservation reservation, List<Seat> seats, ReservationResponse response) {
        UUID eventId = reservation.scopeId();
        List<UUID> seatIds = seats.stream().map(Seat::seatId).toList();

        // Key row FIRST: a concurrent duplicate blocks here and then replays,
        // instead of blocking on the seats and getting a false 409.
        boolean claimed = idempotency.record(userId, RESERVE_SEATS_SCOPE, idempotencyKey, fingerprint,
                201, response, reservation.id(), reservation.createdAt());
        if (!claimed) {
            return ReservationResult.replayed(idempotency.findReplay(
                            userId, RESERVE_SEATS_SCOPE, idempotencyKey, fingerprint, ReservationResponse.class)
                    .orElseThrow());
        }

        // MySQL decides: all seats or none. Throwing rolls back everything above, key row included.
        int held = seatDao.holdSeats(eventId, seatIds, reservation.id());
        if (held != seats.size()) {
            throw new SeatUnavailableException(seatDao.findUnavailable(eventId, seatIds, reservation.id()));
        }
        reservationDao.insert(reservation);
        reservationDao.insertSeats(reservation, seats);
        events.append(reservation.id(), RESERVATION_HELD, 1,
                new ReservationHeldPayload(userId, reservation.type().name(), reservation.scopeId(),
                        reservation.quantity(), reservation.amountMinor(), reservation.currency(),
                        reservation.expiresAt(), seatIds),
                reservation.createdAt());
        return ReservationResult.created(response);
    }

    /** Best effort: a Redis failure here must not hide the real outcome. The key TTL is the backstop (§9.3). */
    private void compensate(Reservation reservation, String sectionId, List<UUID> seatIds) {
        try {
            gate.release(reservation.scopeId(), sectionId, reservation.userId(), reservation.idempotencyKey(),
                    reservation.id(), seatIds);
        } catch (RuntimeException ex) {
            log.warn("Redis compensation failed, seat keys expire by TTL reservationId={} cause={}",
                    reservation.id(), ex.getClass().getSimpleName());
        }
    }

    @Transactional(readOnly = true)
    public ReservationView get(UUID userId, UUID reservationId) {
        return ReservationView.of(load(userId, reservationId));
    }

    /**
     * User release (design doc §8.1): allowed only in HELD. Idempotent by state: releasing an
     * already-released reservation returns its current state (200), whatever the reason was.
     *
     * <p>The first read only picks the answer for obvious cases; it is not trusted. The conditional
     * UPDATE decides. If it changes 0 rows, expiry or checkout committed in between: re-read and answer.
     */
    @Transactional
    public ReservationView release(UUID userId, UUID reservationId) {
        Reservation reservation = load(userId, reservationId);
        if (reservation.status() == ReservationStatus.RELEASED) {
            return ReservationView.of(reservation);
        }
        if (!reservation.status().canReleaseWith(ReleaseReason.USER_RELEASED)) {
            throw notReleasable(reservation);
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        int released = reservationDao.releaseHeld(reservationId, ReleaseReason.USER_RELEASED, now);
        if (released == 0) {
            Reservation current = load(userId, reservationId);   // READ COMMITTED: sees the winner's commit
            if (current.status() == ReservationStatus.RELEASED) {
                return ReservationView.of(current);
            }
            throw notReleasable(current);
        }

        inventory.releaseSeats(reservation, ReleaseReason.USER_RELEASED, now);
        return ReservationView.of(load(userId, reservationId));
    }

    private Reservation load(UUID userId, UUID reservationId) {
        return reservationDao.findByIdAndUser(reservationId, userId)
                .orElseThrow(() -> new ReservationNotFoundException(reservationId));
    }

    private static InvalidReservationStateException notReleasable(Reservation reservation) {
        return new InvalidReservationStateException("Reservation is " + reservation.status()
                + "; only a HELD reservation can be released by the user");
    }
}
