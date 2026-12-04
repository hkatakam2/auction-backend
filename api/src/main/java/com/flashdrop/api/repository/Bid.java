package com.flashdrop.api.repository;

import java.time.Instant;
import java.util.UUID;

public record Bid(
        UUID id,
        UUID lotId,
        UUID dealerId,
        long amountCents,
        Instant createdAt
) {
}
