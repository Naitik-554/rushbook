package com.rushbook.reservation.redis;

import java.util.List;
import java.util.UUID;

/**
 * Answer of {@code reserve_seats.lua}. Only a hint for the caller: MySQL still decides (design doc §3).
 *
 * @param outcome     OK (seat keys now carry our reservation id), REPLAY (idempotency key seen before) or CONFLICT
 * @param replayOf    reservation id stored under the idempotency key, for REPLAY only
 * @param takenSeats  seats Redis believes are held by someone, for CONFLICT only
 */
public record GateDecision(Outcome outcome, UUID replayOf, List<UUID> takenSeats) {

    public enum Outcome { OK, REPLAY, CONFLICT }

    public GateDecision {
        takenSeats = List.copyOf(takenSeats);
    }

    public static GateDecision ok() {
        return new GateDecision(Outcome.OK, null, List.of());
    }

    public static GateDecision replay(UUID reservationId) {
        return new GateDecision(Outcome.REPLAY, reservationId, List.of());
    }

    public static GateDecision conflict(List<UUID> takenSeats) {
        return new GateDecision(Outcome.CONFLICT, null, takenSeats);
    }
}
