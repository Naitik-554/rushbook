package com.rushbook.reservation.service;

import java.time.Instant;
import java.util.UUID;

import com.rushbook.reservation.dao.ReservationDao;
import com.rushbook.reservation.model.ReleaseReason;
import com.rushbook.reservation.model.Reservation;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Expires ONE reservation in its own transaction (design doc §9.3).
 *
 * <p>A separate bean on purpose: {@code @Transactional} works through a Spring proxy, so a call from
 * {@code ExpiryService} to its own method would bypass the proxy and run without a transaction.
 */
@Service
public class ReservationExpirer {

    private final ReservationDao reservationDao;
    private final InventoryReleaser inventory;

    public ReservationExpirer(ReservationDao reservationDao, InventoryReleaser inventory) {
        this.reservationDao = reservationDao;
        this.inventory = inventory;
    }

    /** @return true if this call expired it; false if confirm, release or another poller got there first */
    @Transactional
    public boolean expireOne(UUID reservationId, Instant cutoff, Instant now) {
        if (reservationDao.expire(reservationId, cutoff, now) == 0) {
            return false;
        }
        Reservation reservation = reservationDao.findById(reservationId).orElseThrow();
        inventory.releaseSeats(reservation, ReleaseReason.EXPIRED, now);
        return true;
    }
}
