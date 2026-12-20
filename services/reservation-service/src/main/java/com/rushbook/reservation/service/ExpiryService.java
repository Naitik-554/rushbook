package com.rushbook.reservation.service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import com.rushbook.reservation.config.ReservationProperties;
import com.rushbook.reservation.dao.ReservationDao;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * One expiry pass (design doc §9.3): read candidate ids, then expire each in its own transaction.
 * Safe with several instances polling at once: the conditional UPDATE lets exactly one win per row.
 */
@Service
public class ExpiryService {

    private static final Logger log = LoggerFactory.getLogger(ExpiryService.class);

    private final ReservationDao reservationDao;
    private final ReservationExpirer expirer;
    private final ReservationProperties properties;

    public ExpiryService(ReservationDao reservationDao, ReservationExpirer expirer, ReservationProperties properties) {
        this.reservationDao = reservationDao;
        this.expirer = expirer;
        this.properties = properties;
    }

    /**
     * @param now current time; a parameter (not read from a clock here) so tests can expire "in the future"
     * @return how many reservations this pass expired
     */
    public int expireDue(Instant now) {
        Instant at = now.truncatedTo(ChronoUnit.MICROS);
        Instant cutoff = at.minus(properties.expiry().grace());
        List<UUID> candidates = reservationDao.findExpiredCandidates(cutoff, properties.expiry().batchSize());

        int expired = 0;
        for (UUID id : candidates) {
            try {
                if (expirer.expireOne(id, cutoff, at)) {
                    expired++;
                }
            } catch (RuntimeException e) {
                // One broken row must not stop the batch; it stays active and is retried next poll.
                log.error("Expiry failed for reservationId={}", id, e);
            }
        }
        if (expired > 0) {
            log.info("Expired {} of {} candidate reservations", expired, candidates.size());
        }
        return expired;
    }
}
