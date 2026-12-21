package com.rushbook.reservation.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.rushbook.reservation.dao.ReservationDao;
import com.rushbook.reservation.dao.SeatDao;
import com.rushbook.reservation.dto.event.ReservationReleasedPayload;
import com.rushbook.reservation.model.ReleaseReason;
import com.rushbook.reservation.model.Reservation;
import com.rushbook.reservation.model.Seat;
import com.rushbook.reservation.redis.SeatGate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Side effects of a release, shared by user release (Task 4) and expiry (Task 5). Call it only
 * AFTER the conditional UPDATE on the reservation row returned 1: that row decides, this follows.
 */
@Service
public class InventoryReleaser {

    private static final Logger log = LoggerFactory.getLogger(InventoryReleaser.class);

    static final String RESERVATION_RELEASED = "ReservationReleased";

    private final SeatDao seatDao;
    private final ReservationDao reservationDao;
    private final OutboxWriter outbox;
    private final SeatGate gate;

    public InventoryReleaser(SeatDao seatDao, ReservationDao reservationDao, OutboxWriter outbox, SeatGate gate) {
        this.seatDao = seatDao;
        this.reservationDao = reservationDao;
        this.outbox = outbox;
        this.gate = gate;
    }

    /** MANDATORY: must join the transaction that released the reservation row, or the effects could commit alone. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseSeats(Reservation reservation, ReleaseReason reason, Instant now) {
        List<UUID> seatIds = reservationDao.findActiveSeatIds(reservation.id());
        if (!seatIds.isEmpty()) {
            int freed = seatDao.releaseSeats(reservation.scopeId(), seatIds, reservation.id());
            if (freed != seatIds.size()) {
                // Our own seats were not all HELD by us: data is inconsistent. Roll back loudly (500).
                throw new IllegalStateException("Reservation " + reservation.id() + " held " + seatIds.size()
                        + " seats but only " + freed + " were released");
            }
            reservationDao.deactivateSeats(reservation.id());
            freeSeatKeysAfterCommit(reservation, seatIds);
        }
        outbox.appendReservationEvent(reservation.id(), RESERVATION_RELEASED, 1,
                new ReservationReleasedPayload(reservation.userId(), reservation.type().name(),
                        reservation.scopeId(), reservation.quantity(), reason.name(), seatIds),
                now);
    }

    /**
     * Redis follows MySQL: the seat keys are freed only once the release has committed (design doc §9.3).
     * Before the commit, freeing them could let a newcomer through the gate while our seats are still HELD
     * (safe, the guard rejects, but wasted work); a rollback would leave Redis freer than MySQL.
     * A Redis failure here is logged, not thrown: the key TTL is the backstop.
     */
    private void freeSeatKeysAfterCommit(Reservation reservation, List<UUID> seatIds) {
        String sectionId = seatDao.findSeats(reservation.scopeId(), seatIds).stream()
                .map(Seat::sectionId).findFirst().orElseThrow();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    gate.release(reservation.scopeId(), sectionId, reservation.userId(),
                            reservation.idempotencyKey(), reservation.id(), seatIds);
                } catch (RuntimeException ex) {
                    log.warn("Redis release failed, seat keys expire by TTL reservationId={} cause={}",
                            reservation.id(), ex.getClass().getSimpleName());
                }
            }
        });
    }
}
