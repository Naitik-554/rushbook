package com.rushbook.reservation.service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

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
import com.rushbook.reservation.util.IdGenerator;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Seat reservation use cases. The transaction boundary lives here (design doc §5.2, DB part). */
@Service
public class ReservationService {

    static final String RESERVE_SEATS_SCOPE = "POST /api/v1/reservations/seats";
    static final String RESERVATION_HELD = "ReservationHeld";

    private final SeatDao seatDao;
    private final ReservationDao reservationDao;
    private final IdempotencyService idempotency;
    private final OutboxWriter outbox;
    private final InventoryReleaser inventory;
    private final IdGenerator ids;
    private final Clock clock;
    private final ReservationProperties properties;

    public ReservationService(SeatDao seatDao, ReservationDao reservationDao, IdempotencyService idempotency,
                              OutboxWriter outbox, InventoryReleaser inventory, IdGenerator ids, Clock clock,
                              ReservationProperties properties) {
        this.seatDao = seatDao;
        this.reservationDao = reservationDao;
        this.idempotency = idempotency;
        this.outbox = outbox;
        this.inventory = inventory;
        this.ids = ids;
        this.clock = clock;
        this.properties = properties;
    }

    /**
     * Reserves 1-6 seats of one section in ONE transaction (design doc §5.2 DB part, §13).
     *
     * <ol>
     *   <li>Replay: same user + key + request returns the stored response (200); a different request is 422.</li>
     *   <li>Validate the selection (shape only; availability is decided by the UPDATE, never by the read).</li>
     *   <li>Insert the idempotency row first, then the conditional UPDATE on {@code event_seats}: affected
     *       rows must equal the number of seats, otherwise throw, which rolls everything back.</li>
     *   <li>Insert reservation + reservation_seats + outbox(ReservationHeld); commit; 201.</li>
     * </ol>
     * Any RuntimeException rolls the whole transaction back (Spring's default rollback rule).
     */
    @Transactional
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

        // ── B. Load, validate, build, claim the key ──────────────────────────
        List<Seat> seats = SeatSelection.validate(seatIds,
                seatDao.findSeats(eventId, seatIds), properties.maxSeatsPerReservation());
        Reservation reservation = Reservation.holdSeats(ids.newId(), userId, eventId, seats,
                idempotencyKey, clock.instant(), properties.holdDuration());
        ReservationResponse response = ReservationResponse.of(reservation, seats);

        // Key row FIRST: a concurrent duplicate blocks here and then replays,
        // instead of blocking on the seats and getting a false 409.
        boolean claimed = idempotency.record(userId, RESERVE_SEATS_SCOPE, idempotencyKey, fingerprint,
                201, response, reservation.id(), reservation.createdAt());
        if (!claimed) {
            return ReservationResult.replayed(idempotency.findReplay(
                            userId, RESERVE_SEATS_SCOPE, idempotencyKey, fingerprint, ReservationResponse.class)
                    .orElseThrow());
        }

        // ── C. The guard, then persist ───────────────────────────────────────
        // MySQL decides: all seats or none. Throwing rolls back everything above, key row included.
        int held = seatDao.holdSeats(eventId, seatIds, reservation.id());
        if (held != seats.size()) {
            throw new SeatUnavailableException(seatDao.findUnavailable(eventId, seatIds, reservation.id()));
        }
        reservationDao.insert(reservation);
        reservationDao.insertSeats(reservation, seats);
        outbox.appendReservationEvent(reservation.id(), RESERVATION_HELD, 1,
                new ReservationHeldPayload(userId, reservation.type().name(), reservation.scopeId(),
                        reservation.quantity(), reservation.amountMinor(), reservation.currency(),
                        reservation.expiresAt(), seats.stream().map(Seat::seatId).toList()),
                reservation.createdAt());
        return ReservationResult.created(response);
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
