package com.rushbook.reservation.dao;

import static com.rushbook.data.JdbcTypes.toBytes;
import static com.rushbook.data.JdbcTypes.toUuid;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import com.rushbook.data.JdbcTypes;
import com.rushbook.reservation.model.Seat;
import com.rushbook.reservation.model.SeatStatus;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for {@code event_seats}. Runs statements and reports affected rows; it never decides outcomes. */
@Repository
public class SeatDao {

    private final JdbcClient jdbc;

    public SeatDao(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Plain read (no lock) of the requested seats that exist for the event. Used for validation and prices. */
    public List<Seat> findSeats(UUID eventId, List<UUID> seatIds) {
        return jdbc.sql("""
                        SELECT event_id, seat_id, section_id, row_label, seat_label, price_minor, currency,
                               status, reservation_id
                          FROM event_seats
                         WHERE event_id = :eventId AND seat_id IN (:seatIds)
                         ORDER BY seat_id""")
                .param("eventId", toBytes(eventId))
                .param("seatIds", seatIds.stream().map(JdbcTypes::toBytes).toList())
                .query(SeatDao::mapSeat)
                .list();
    }

    /**
     * The decider (DD-03): moves every requested seat that is still AVAILABLE to HELD, owned by
     * {@code reservationId}, in one statement, and returns how many rows changed.
     *
     * <p>{@code status = 'AVAILABLE'} in the WHERE clause is what makes it safe: InnoDB evaluates it
     * against the latest committed row under its row lock, so once one buyer commits, every other
     * buyer's UPDATE matches 0 rows. One statement with {@code IN (...)} locks the rows in primary-key
     * order (no deadlock between overlapping requests) in one round trip. The caller compares the
     * count with the number of seats and rolls back if it is smaller; the DAO reports, it does not decide.
     */
    public int holdSeats(UUID eventId, List<UUID> seatIds, UUID reservationId) {
        return jdbc.sql("""
            UPDATE event_seats
                SET status = 'HELD', reservation_id = :reservationId, version = version + 1
            WHERE event_id = :eventId
            AND seat_id IN (:seatIds)
            AND status = 'AVAILABLE'
            """)
            .param("eventId", toBytes(eventId))
            .param("reservationId", toBytes(reservationId))
            .param("seatIds", seatIds.stream().map(JdbcTypes::toBytes).toList()).update();
    }

    /**
     * Which of the requested seats are held or sold by SOMEONE ELSE (for the 409 body). Best effort.
     *
     * <p>Called inside the failing transaction, after {@link #holdSeats} took some of the seats.
     * A transaction sees its own uncommitted changes, so without the {@code ownReservationId}
     * filter the seats we just took would be reported as unavailable too.
     */
    public List<UUID> findUnavailable(UUID eventId, List<UUID> seatIds, UUID ownReservationId) {
        return jdbc.sql("""
                        SELECT seat_id FROM event_seats
                         WHERE event_id = :eventId AND seat_id IN (:seatIds)
                           AND status <> 'AVAILABLE' AND reservation_id <> :own
                         ORDER BY seat_id""")
                .param("eventId", toBytes(eventId))
                .param("own", toBytes(ownReservationId))
                .param("seatIds", seatIds.stream().map(JdbcTypes::toBytes).toList())
                .query((rs, rowNum) -> toUuid(rs.getBytes("seat_id")))
                .list();
    }

    /**
     * The inverse of {@link #holdSeats}: seats held by THIS reservation go back to AVAILABLE.
     * {@code reservation_id = :reservationId} guarantees we never free a seat someone else holds
     * (the DB version of Redis compare-and-delete, design doc §5.2).
     */
    public int releaseSeats(UUID eventId, List<UUID> seatIds, UUID reservationId) {
        return jdbc.sql("""
                        UPDATE event_seats
                           SET status = 'AVAILABLE', reservation_id = NULL, version = version + 1
                         WHERE event_id = :eventId AND seat_id IN (:seatIds)
                           AND reservation_id = :reservationId AND status = 'HELD'""")
                .param("eventId", toBytes(eventId))
                .param("seatIds", seatIds.stream().map(JdbcTypes::toBytes).toList())
                .param("reservationId", toBytes(reservationId))
                .update();
    }

    /**
     * Seat map read model, straight from MySQL for now (S2 moves it to a Redis hash, §5.4).
     * {@code section} null = all sections. Seat labels are text, so "10" would sort before "2":
     * ordering by length first gives natural order for numeric labels.
     */
    public List<Seat> findSeatMap(UUID eventId, String section) {
        return jdbc.sql("""
                        SELECT event_id, seat_id, section_id, row_label, seat_label, price_minor, currency,
                               status, reservation_id
                          FROM event_seats
                         WHERE event_id = :eventId AND (:section IS NULL OR section_id = :section)
                         ORDER BY section_id, row_label, LENGTH(seat_label), seat_label""")
                .param("eventId", toBytes(eventId))
                .param("section", section)
                .query(SeatDao::mapSeat)
                .list();
    }

    static Seat mapSeat(ResultSet rs, int rowNum) throws SQLException {
        return new Seat(
                toUuid(rs.getBytes("event_id")),
                toUuid(rs.getBytes("seat_id")),
                rs.getString("section_id"),
                rs.getString("row_label"),
                rs.getString("seat_label"),
                rs.getLong("price_minor"),
                rs.getString("currency"),
                SeatStatus.valueOf(rs.getString("status")),
                toUuid(rs.getBytes("reservation_id")));
    }
}
