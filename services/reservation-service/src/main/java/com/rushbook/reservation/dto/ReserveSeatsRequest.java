package com.rushbook.reservation.dto;

import java.util.List;
import java.util.UUID;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/reservations/seats}. Only ids: prices and amounts never come from
 * the client (CLAUDE.md security). Shape rules beyond these annotations live in {@code SeatSelection}.
 */
public record ReserveSeatsRequest(
        @NotNull UUID eventId,
        @NotEmpty @Size(max = 6) List<@NotNull UUID> seatIds) {
}
