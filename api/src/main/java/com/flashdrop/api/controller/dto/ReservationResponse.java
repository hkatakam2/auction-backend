package com.flashdrop.api.controller.dto;

import com.flashdrop.api.repository.Reservation;
import com.flashdrop.api.repository.ReservationItem;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ReservationResponse(
        UUID id,
        UUID dealerId,
        String idempotencyKey,
        String status,
        Instant expiresAt,
        Instant createdAt,
        Instant updatedAt,
        List<ReservationItemResponse> items
) {
    public static ReservationResponse from(Reservation reservation, List<ReservationItem> items) {
        List<ReservationItemResponse> itemResponses = items == null
                ? List.of()
                : items.stream().map(ReservationItemResponse::from).toList();
        return new ReservationResponse(
                reservation.id(),
                reservation.dealerId(),
                reservation.idempotencyKey(),
                reservation.status(),
                reservation.expiresAt(),
                reservation.createdAt(),
                reservation.updatedAt(),
                itemResponses
        );
    }
}
