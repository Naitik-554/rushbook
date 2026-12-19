package com.rushbook.reservation.fixtures;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.rushbook.reservation.dao.JdbcTypes;
import com.rushbook.reservation.util.IdGenerator;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Creates seats for a fresh event per test, so tests sharing one database never see each other's rows. */
public class SeatFixtures {

    private final JdbcClient jdbc;
    private final IdGenerator ids = new IdGenerator();

    public SeatFixtures(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** {@code count} AVAILABLE seats in row A of {@code section}, each priced {@code priceMinor} INR. */
    public List<UUID> createSeats(UUID eventId, String section, int count, long priceMinor) {
        List<UUID> seatIds = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            UUID seatId = ids.newId();
            jdbc.sql("""
                            INSERT INTO event_seats (event_id, seat_id, section_id, row_label, seat_label,
                                                     price_minor, currency)
                            VALUES (:event, :seat, :section, 'A', :label, :price, 'INR')""")
                    .param("event", JdbcTypes.toBytes(eventId))
                    .param("seat", JdbcTypes.toBytes(seatId))
                    .param("section", section)
                    .param("label", String.valueOf(i))
                    .param("price", priceMinor)
                    .update();
            seatIds.add(seatId);
        }
        return seatIds;
    }

    public String seatStatus(UUID eventId, UUID seatId) {
        return jdbc.sql("SELECT status FROM event_seats WHERE event_id = :e AND seat_id = :s")
                .param("e", JdbcTypes.toBytes(eventId))
                .param("s", JdbcTypes.toBytes(seatId))
                .query(String.class).single();
    }

    public int countReservations(UUID userId) {
        return jdbc.sql("SELECT COUNT(*) FROM reservations WHERE user_id = :u")
                .param("u", JdbcTypes.toBytes(userId))
                .query(Integer.class).single();
    }

    public int countIdempotencyKeys(UUID userId) {
        return jdbc.sql("SELECT COUNT(*) FROM idempotency_keys WHERE user_id = :u")
                .param("u", JdbcTypes.toBytes(userId))
                .query(Integer.class).single();
    }
}
