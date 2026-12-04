package com.flashdrop.api.repository;

import java.time.Instant;
import java.util.UUID;

public record Reservation(
        UUID id,
        UUID dealerId,
        String idempotencyKey,
        String status,
        Instant expiresAt,
        Instant createdAt,
        Instant updatedAt
) {
}
