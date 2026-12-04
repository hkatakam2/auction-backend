package com.flashdrop.api.repository;

import java.time.Instant;
import java.util.UUID;

public record Dealer(
        UUID id,
        String name,
        String email,
        String status,
        String passwordHash,
        String role,
        Instant createdAt,
        Instant updatedAt
) {
}
