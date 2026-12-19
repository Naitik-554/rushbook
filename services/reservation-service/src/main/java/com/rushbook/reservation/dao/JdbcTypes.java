package com.rushbook.reservation.dao;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Conversions between Java types and the column types of our schema conventions.
 *
 * <ul>
 *   <li>UUID &lt;-&gt; {@code BINARY(16)}: 16 raw bytes, big-endian, so byte order = UUIDv7 time order.</li>
 *   <li>Instant &lt;-&gt; {@code DATETIME(6)}: the column has no zone; by convention it holds UTC.
 *       We bind {@link LocalDateTime} in UTC because Connector/J passes it through unconverted,
 *       whatever the JVM's default zone is.</li>
 * </ul>
 */
public final class JdbcTypes {

    private JdbcTypes() {
    }

    public static byte[] toBytes(UUID id) {
        return ByteBuffer.allocate(16)
                .putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits())
                .array();
    }

    public static UUID toUuid(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        if (bytes.length != 16) {
            throw new IllegalArgumentException("Expected 16 bytes for a UUID, got " + bytes.length);
        }
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    public static LocalDateTime toUtcDateTime(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    public static Instant toInstant(LocalDateTime utcDateTime) {
        return utcDateTime == null ? null : utcDateTime.toInstant(ZoneOffset.UTC);
    }
}
