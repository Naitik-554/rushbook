package com.rushbook.reservation.dao;

import static com.rushbook.reservation.dao.JdbcTypes.toBytes;
import static com.rushbook.reservation.dao.JdbcTypes.toUtcDateTime;

import java.util.List;

import com.rushbook.reservation.exception.ActiveHoldExistsException;
import com.rushbook.reservation.model.Reservation;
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
}
