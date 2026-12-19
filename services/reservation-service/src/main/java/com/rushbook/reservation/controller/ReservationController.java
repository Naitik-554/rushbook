package com.rushbook.reservation.controller;

import java.net.URI;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import com.rushbook.reservation.dto.ReservationResponse;
import com.rushbook.reservation.dto.ReservationView;
import com.rushbook.reservation.dto.ReserveSeatsRequest;
import com.rushbook.reservation.service.ReservationResult;
import com.rushbook.reservation.service.ReservationService;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** HTTP only: read headers and body, validate shape, call the service, pick the status code. */
@RestController
@RequestMapping("/api/v1/reservations")
public class ReservationController {

    /** TEMPORARY (slice limitation): the caller's id until the gateway/JWT provides it (S2). */
    static final String USER_HEADER = "X-User-Id";
    static final String IDEMPOTENCY_HEADER = "Idempotency-Key";
    static final String REPLAYED_HEADER = "Idempotent-Replayed";

    private final ReservationService reservationService;

    public ReservationController(ReservationService reservationService) {
        this.reservationService = reservationService;
    }

    @PostMapping("/seats")
    public ResponseEntity<ReservationResponse> reserveSeats(
            @RequestHeader(USER_HEADER) UUID userId,
            @RequestHeader(IDEMPOTENCY_HEADER) @NotBlank @Size(max = 64) String idempotencyKey,
            @Valid @RequestBody ReserveSeatsRequest request) {

        ReservationResult result = reservationService.reserveSeats(userId, idempotencyKey, request);
        if (result.replayed()) {
            return ResponseEntity.ok().header(REPLAYED_HEADER, "true").body(result.response());
        }
        URI location = URI.create("/api/v1/reservations/" + result.response().reservationId());
        return ResponseEntity.created(location).body(result.response());
    }

    @GetMapping("/{reservationId}")
    public ReservationView get(@RequestHeader(USER_HEADER) UUID userId, @PathVariable UUID reservationId) {
        return reservationService.get(userId, reservationId);
    }

    /** Naturally idempotent: a repeated release returns the current (released) state with 200, no key needed. */
    @PostMapping("/{reservationId}/release")
    public ReservationView release(@RequestHeader(USER_HEADER) UUID userId, @PathVariable UUID reservationId) {
        return reservationService.release(userId, reservationId);
    }
}
