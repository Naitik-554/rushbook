package com.rushbook.reservation.dao;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.UUID;

import com.rushbook.reservation.util.IdGenerator;
import org.junit.jupiter.api.Test;

class JdbcTypesTest {

    @Test
    void uuidBytes_roundTrip_returnsSameUuid() {
        UUID id = UUID.fromString("01940000-0000-7000-8000-0000000000e1");

        assertThat(JdbcTypes.toUuid(JdbcTypes.toBytes(id))).isEqualTo(id);
    }

    @Test
    void uuidBytes_uuidV7GeneratedLater_sortsAfterAsUnsignedBytes() throws InterruptedException {
        IdGenerator ids = new IdGenerator();
        UUID first = ids.newId();
        Thread.sleep(2);
        UUID second = ids.newId();

        // MySQL compares BINARY(16) as unsigned bytes: this is the clustered-index order (DD-20)
        assertThat(first.version()).isEqualTo(7);
        assertThat(Arrays.compareUnsigned(JdbcTypes.toBytes(first), JdbcTypes.toBytes(second))).isNegative();
    }

    @Test
    void toUuid_wrongLength_throws() {
        assertThatThrownBy(() -> JdbcTypes.toUuid(new byte[8])).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void utcDateTime_roundTrip_ignoresJvmDefaultZone() {
        Instant instant = Instant.parse("2026-12-19T10:15:30.123456Z");

        LocalDateTime stored = JdbcTypes.toUtcDateTime(instant);

        assertThat(stored).isEqualTo(LocalDateTime.of(2026, 12, 19, 10, 15, 30, 123_456_000));
        assertThat(JdbcTypes.toInstant(stored)).isEqualTo(instant);
    }
}
