package com.flashdrop.api.repository;

import java.time.Instant;
import java.util.UUID;

public record RefreshToken(
        UUID id,
        UUID dealerId,
        UUID tokenFamilyId,
        String tokenHash,
        Instant expiresAt,
        Instant revokedAt,
        UUID replacedById,
        Instant createdAt
) {
}
