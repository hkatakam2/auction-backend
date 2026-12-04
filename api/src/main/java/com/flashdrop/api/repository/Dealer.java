package com.flashdrop.api.repository;

import java.time.Instant;
import java.util.UUID;

public record Dealer(
        UUID id,
        String name,
        String email,
        String status,
        Instant createdAt,
        Instant updatedAt
) {
}
