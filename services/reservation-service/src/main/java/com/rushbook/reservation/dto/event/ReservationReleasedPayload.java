package com.rushbook.reservation.dto.event;

import java.util.List;
import java.util.UUID;

/** {@code ReservationReleased} v1 payload (design doc §12.2): one event type, the reason says why. */
public record ReservationReleasedPayload(
        UUID userId,
        String type,
        UUID scopeId,
        int quantity,
        String reason,
        List<UUID> seatIds) {
}
