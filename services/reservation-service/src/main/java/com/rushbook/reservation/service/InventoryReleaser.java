package com.rushbook.reservation.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.rushbook.reservation.dao.ReservationDao;
import com.rushbook.reservation.dao.SeatDao;
import com.rushbook.reservation.dto.event.ReservationReleasedPayload;
import com.rushbook.reservation.model.ReleaseReason;
import com.rushbook.reservation.model.Reservation;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Side effects of a release, shared by user release (Task 4) and expiry (Task 5). Call it only
 * AFTER the conditional UPDATE on the reservation row returned 1: that row decides, this follows.
 */
@Service
public class InventoryReleaser {

    static final String RESERVATION_RELEASED = "ReservationReleased";

    private final SeatDao seatDao;
    private final ReservationDao reservationDao;
    private final OutboxWriter outbox;

    public InventoryReleaser(SeatDao seatDao, ReservationDao reservationDao, OutboxWriter outbox) {
        this.seatDao = seatDao;
        this.reservationDao = reservationDao;
        this.outbox = outbox;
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
        }
        outbox.appendReservationEvent(reservation.id(), RESERVATION_RELEASED, 1,
                new ReservationReleasedPayload(reservation.userId(), reservation.type().name(),
                        reservation.scopeId(), reservation.quantity(), reason.name(), seatIds),
                now);
    }
}
