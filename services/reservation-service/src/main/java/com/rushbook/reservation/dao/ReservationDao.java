package com.rushbook.reservation.dao;

import static com.rushbook.reservation.dao.JdbcTypes.toBytes;
import static com.rushbook.reservation.dao.JdbcTypes.toInstant;
import static com.rushbook.reservation.dao.JdbcTypes.toUtcDateTime;
import static com.rushbook.reservation.dao.JdbcTypes.toUuid;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.rushbook.reservation.exception.ActiveHoldExistsException;
import com.rushbook.reservation.model.ReleaseReason;
import com.rushbook.reservation.model.Reservation;
import com.rushbook.reservation.model.ReservationStatus;
import com.rushbook.reservation.model.ReservationType;
import com.rushbook.reservation.model.Seat;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for {@code reservations} and its child table {@code reservation_seats}. */
@Repository
public class ReservationDao {

    private final JdbcClient jdbc;

    public ReservationDao(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts a new reservation. The generated column + unique key {@code uq_active_scope} rejects a
     * second active hold of the same user for the same event; that is translated to a business error.
     */
    public void insert(Reservation r) {
        try {
            jdbc.sql("""
                            INSERT INTO reservations (id, user_id, type, scope_id, quantity, amount_minor, currency,
                                                      status, release_reason, order_id, expires_at, idempotency_key,
                                                      version, created_at, updated_at)
                            VALUES (:id, :userId, :type, :scopeId, :quantity, :amountMinor, :currency,
                                    :status, :releaseReason, :orderId, :expiresAt, :idempotencyKey,
                                    :version, :createdAt, :updatedAt)""")
                    .param("id", toBytes(r.id()))
                    .param("userId", toBytes(r.userId()))
                    .param("type", r.type().name())
                    .param("scopeId", toBytes(r.scopeId()))
                    .param("quantity", r.quantity())
                    .param("amountMinor", r.amountMinor())
                    .param("currency", r.currency())
                    .param("status", r.status().name())
                    .param("releaseReason", r.releaseReason() == null ? null : r.releaseReason().name())
                    .param("orderId", r.orderId() == null ? null : toBytes(r.orderId()))
                    .param("expiresAt", toUtcDateTime(r.expiresAt()))
                    .param("idempotencyKey", r.idempotencyKey())
                    .param("version", r.version())
                    .param("createdAt", toUtcDateTime(r.createdAt()))
                    .param("updatedAt", toUtcDateTime(r.updatedAt()))
                    .update();
        } catch (DuplicateKeyException e) {
            if (e.getMessage() != null && e.getMessage().contains("uq_active_scope")) {
                throw new ActiveHoldExistsException();
            }
            throw e;
        }
    }

    /**
     * One {@code reservation_seats} row per seat, active. If {@code uq_active_seat} ever fires here,
     * a previous release forgot to deactivate its rows: that is a bug, so it is not translated.
     */
    public void insertSeats(Reservation r, List<Seat> seats) {
        for (Seat seat : seats) {
            jdbc.sql("""
                            INSERT INTO reservation_seats (reservation_id, event_id, seat_id, price_minor, active)
                            VALUES (:reservationId, :eventId, :seatId, :priceMinor, TRUE)""")
                    .param("reservationId", toBytes(r.id()))
                    .param("eventId", toBytes(seat.eventId()))
                    .param("seatId", toBytes(seat.seatId()))
                    .param("priceMinor", seat.priceMinor())
                    .update();
        }
    }

    /** The reservation if it exists AND belongs to the user; another user's reservation looks absent (404). */
    public Optional<Reservation> findByIdAndUser(UUID id, UUID userId) {
        return jdbc.sql("""
                        SELECT id, user_id, type, scope_id, quantity, amount_minor, currency, status, release_reason,
                               order_id, expires_at, idempotency_key, version, created_at, updated_at
                          FROM reservations
                         WHERE id = :id AND user_id = :userId""")
                .param("id", toBytes(id))
                .param("userId", toBytes(userId))
                .query(ReservationDao::mapReservation)
                .optional();
    }

    /**
     * Releases the reservation only if it is still HELD (design doc §8.1); returns 1, else 0.
     * {@code status = 'HELD'} in the WHERE clause is the guard: a reservation that checkout moved to
     * PAYMENT_PENDING, or that expiry already released, matches 0 rows. The service decides what 0 means.
     * Setting {@code release_reason} in the same statement satisfies {@code ck_res_release_reason};
     * {@code active_scope_key} becomes NULL, so the user may hold seats for this event again.
     */
    public int releaseHeld(UUID id, ReleaseReason reason, Instant now) {
        return jdbc.sql("""
                        UPDATE reservations
                            SET status = 'RELEASED', release_reason = :reason, version = version + 1,
                            updated_at = :now
                        WHERE id = :id AND status = 'HELD'
                        """)
            .param("reason", reason.name())
            .param("now", toUtcDateTime(now))
            .param("id", toBytes(id))
            .update();
    }

    /** By id only, for system actors (expiry). User-facing reads use {@link #findByIdAndUser}. */
    public Optional<Reservation> findById(UUID id) {
        return jdbc.sql("""
                        SELECT id, user_id, type, scope_id, quantity, amount_minor, currency, status, release_reason,
                               order_id, expires_at, idempotency_key, version, created_at, updated_at
                          FROM reservations
                         WHERE id = :id""")
                .param("id", toBytes(id))
                .query(ReservationDao::mapReservation)
                .optional();
    }

    /**
     * Ids of active reservations past {@code cutoff}, oldest first, at most {@code limit} (design doc §9.3).
     * A plain read, served by index {@code ix_expiry (status, expires_at)}. It only proposes
     * candidates: the result is stale as soon as it returns, so {@link #expire} re-checks everything.
     */
    public List<UUID> findExpiredCandidates(Instant cutoff, int limit) {
        return jdbc.sql("""
            SELECT id from reservations
                WHERE status IN ('HELD', 'PAYMENT_PENDING') AND expires_at < :cutoff
                ORDER BY expires_at
                LIMIT :limit
            """)
            .param("cutoff", toUtcDateTime(cutoff))
            .param("limit", limit)
            .query((rs, n) -> toUuid(rs.getBytes("id")))
            .list();
    }

    /**
     * The expiry side of the single arbiter (design doc §9.1, DD-10): returns 1 if this call expired
     * the reservation, else 0. Repeats {@code expires_at < :cutoff} because checkout may have extended
     * the hold after the candidate read; the WHERE is evaluated on the latest committed row under its lock.
     */
    public int expire(UUID id, Instant cutoff, Instant now) {
        return jdbc.sql("""
                        UPDATE reservations
                            SET status = 'RELEASED', release_reason = 'EXPIRED', version = version + 1, updated_at = :now
                            WHERE id = :id AND status IN ('HELD', 'PAYMENT_PENDING') AND expires_at < :cutoff
                        """)
            .param("id", toBytes(id))
            .param("now", toUtcDateTime(now))
            .param("cutoff", toUtcDateTime(cutoff))
            .update();
    }

    /** Seats this reservation currently holds (active rows only). */
    public List<UUID> findActiveSeatIds(UUID reservationId) {
        return jdbc.sql("""
                        SELECT seat_id FROM reservation_seats
                         WHERE reservation_id = :id AND active
                         ORDER BY seat_id""")
                .param("id", toBytes(reservationId))
                .query((rs, n) -> toUuid(rs.getBytes("seat_id")))
                .list();
    }

    /** Flips the child rows to inactive in the same transaction as the parent's release (frees uq_active_seat). */
    public int deactivateSeats(UUID reservationId) {
        return jdbc.sql("UPDATE reservation_seats SET active = FALSE WHERE reservation_id = :id AND active")
                .param("id", toBytes(reservationId))
                .update();
    }

    static Reservation mapReservation(ResultSet rs, int rowNum) throws SQLException {
        String releaseReason = rs.getString("release_reason");
        return new Reservation(
                toUuid(rs.getBytes("id")),
                toUuid(rs.getBytes("user_id")),
                ReservationType.valueOf(rs.getString("type")),
                toUuid(rs.getBytes("scope_id")),
                rs.getInt("quantity"),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                ReservationStatus.valueOf(rs.getString("status")),
                releaseReason == null ? null : ReleaseReason.valueOf(releaseReason),
                toUuid(rs.getBytes("order_id")),
                toInstant(rs.getObject("expires_at", LocalDateTime.class)),
                rs.getString("idempotency_key"),
                rs.getInt("version"),
                toInstant(rs.getObject("created_at", LocalDateTime.class)),
                toInstant(rs.getObject("updated_at", LocalDateTime.class)));
    }
}
