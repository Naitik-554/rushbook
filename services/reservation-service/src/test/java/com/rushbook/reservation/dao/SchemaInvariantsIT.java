package com.rushbook.reservation.dao;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.rushbook.data.JdbcTypes;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import com.rushbook.data.IdGenerator;
import com.rushbook.reservation.support.MySqlTestcontainer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Proves the database itself refuses invalid states, independent of any service code
 * (the last lines of defence in design doc §10.2).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(MySqlTestcontainer.class)
class SchemaInvariantsIT {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    IdGenerator ids;

    @Test
    void migrate_onStartup_createsSliceTables() {
        List<String> tables = jdbc.sql("""
                        SELECT table_name FROM information_schema.tables
                         WHERE table_schema = DATABASE() AND table_name <> 'flyway_schema_history'
                         ORDER BY table_name""")
                .query(String.class).list();

        assertThat(tables).containsExactly(
                "event_seats", "idempotency_keys", "outbox_events", "reservation_seats", "reservations");
    }

    @Test
    void transactionIsolation_onPooledConnection_isReadCommitted() {
        String isolation = jdbc.sql("SELECT @@transaction_isolation").query(String.class).single();

        assertThat(isolation).isEqualTo("READ-COMMITTED");
    }

    @Test
    void sessionTimeZone_onPooledConnection_isUtc() {
        String zone = jdbc.sql("SELECT @@session.time_zone").query(String.class).single();

        assertThat(zone).isIn("UTC", "+00:00");
    }

    @Test
    void eventSeat_heldWithoutReservationId_rejectedByCheckConstraint() {
        assertThatThrownBy(() -> insertSeat(ids.newId(), ids.newId(), "HELD", null))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("ck_seat_owner");
    }

    @Test
    void eventSeat_availableWithReservationId_rejectedByCheckConstraint() {
        assertThatThrownBy(() -> insertSeat(ids.newId(), ids.newId(), "AVAILABLE", ids.newId()))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("ck_seat_owner");
    }

    @Test
    void reservation_secondActiveHoldSameUserAndEvent_rejectedByUniqueKey() {
        UUID user = ids.newId();
        UUID event = ids.newId();
        insertReservation(user, event, "HELD", null);

        assertThatThrownBy(() -> insertReservation(user, event, "HELD", null))
                .isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("uq_active_scope");
    }

    @Test
    void reservation_newHoldAfterPreviousReleased_accepted() {
        UUID user = ids.newId();
        UUID event = ids.newId();
        insertReservation(user, event, "RELEASED", "USER_RELEASED");

        insertReservation(user, event, "HELD", null);

        Integer active = jdbc.sql("""
                        SELECT COUNT(*) FROM reservations
                         WHERE user_id = :user AND scope_id = :event AND active_scope_key IS NOT NULL""")
                .param("user", JdbcTypes.toBytes(user))
                .param("event", JdbcTypes.toBytes(event))
                .query(Integer.class).single();
        assertThat(active).isEqualTo(1);
    }

    @Test
    void reservation_releasedWithoutReason_rejectedByCheckConstraint() {
        assertThatThrownBy(() -> insertReservation(ids.newId(), ids.newId(), "RELEASED", null))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("ck_res_release_reason");
    }

    @Test
    void reservationSeat_sameSeatActiveInTwoReservations_rejectedByUniqueKey() {
        UUID event = ids.newId();
        UUID seat = ids.newId();
        insertReservationSeat(ids.newId(), event, seat, true);

        assertThatThrownBy(() -> insertReservationSeat(ids.newId(), event, seat, true))
                .isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("uq_active_seat");
    }

    @Test
    void reservationSeat_sameSeatInactiveHistoryRows_accepted() {
        UUID event = ids.newId();
        UUID seat = ids.newId();

        insertReservationSeat(ids.newId(), event, seat, false);
        insertReservationSeat(ids.newId(), event, seat, false);
        insertReservationSeat(ids.newId(), event, seat, true);
    }

    private void insertSeat(UUID event, UUID seat, String status, UUID reservation) {
        jdbc.sql("""
                        INSERT INTO event_seats (event_id, seat_id, section_id, row_label, seat_label,
                                                 price_minor, currency, status, reservation_id)
                        VALUES (:event, :seat, 'A', 'A', '1', 100000, 'INR', :status, :reservation)""")
                .param("event", JdbcTypes.toBytes(event))
                .param("seat", JdbcTypes.toBytes(seat))
                .param("status", status)
                .param("reservation", reservation == null ? null : JdbcTypes.toBytes(reservation))
                .update();
    }

    private void insertReservation(UUID user, UUID event, String status, String releaseReason) {
        LocalDateTime now = LocalDateTime.of(2026, 12, 19, 10, 0);
        jdbc.sql("""
                        INSERT INTO reservations (id, user_id, type, scope_id, quantity, amount_minor, currency,
                                                  status, release_reason, expires_at, idempotency_key,
                                                  created_at, updated_at)
                        VALUES (:id, :user, 'SEAT', :event, 1, 100000, 'INR',
                                :status, :reason, :expires, :key, :now, :now)""")
                .param("id", JdbcTypes.toBytes(ids.newId()))
                .param("user", JdbcTypes.toBytes(user))
                .param("event", JdbcTypes.toBytes(event))
                .param("status", status)
                .param("reason", releaseReason)
                .param("expires", now.plusMinutes(5))
                .param("key", UUID.randomUUID().toString())
                .param("now", now)
                .update();
    }

    private void insertReservationSeat(UUID reservation, UUID event, UUID seat, boolean active) {
        jdbc.sql("""
                        INSERT INTO reservation_seats (reservation_id, event_id, seat_id, price_minor, active)
                        VALUES (:reservation, :event, :seat, 100000, :active)""")
                .param("reservation", JdbcTypes.toBytes(reservation))
                .param("event", JdbcTypes.toBytes(event))
                .param("seat", JdbcTypes.toBytes(seat))
                .param("active", active)
                .update();
    }
}
