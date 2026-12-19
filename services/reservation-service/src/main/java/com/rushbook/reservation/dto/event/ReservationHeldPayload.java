package com.rushbook.reservation.dto.event;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** {@code ReservationHeld} v1 payload (design doc §12.3). Backward-compatible changes only. */
public record ReservationHeldPayload(
        UUID userId,
        String type,
        UUID scopeId,
        int quantity,
        long amountMinor,
        String currency,
        Instant expiresAt,
        List<UUID> seatIds) {
}
