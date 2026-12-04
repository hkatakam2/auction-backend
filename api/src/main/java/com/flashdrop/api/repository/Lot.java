package com.flashdrop.api.repository;

import java.time.Instant;
import java.util.UUID;

public record Lot(
        UUID id,
        UUID skuId,
        UUID sellerDealerId,
        String title,
        String description,
        long startingAmountCents,
        String currencyCode,
        long minIncrementCents,
        Long currentHighBidCents,
        UUID highestBidderId,
        String status,
        Instant closeTime,
        long version,
        Instant createdAt,
        Instant updatedAt
) {
}
