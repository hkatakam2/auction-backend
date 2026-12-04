package com.flashdrop.api.controller.dto;

import com.flashdrop.api.repository.Lot;

import java.time.Instant;
import java.util.UUID;

public record LotResponse(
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
    public static LotResponse from(Lot lot) {
        return new LotResponse(
                lot.id(),
                lot.skuId(),
                lot.sellerDealerId(),
                lot.title(),
                lot.description(),
                lot.startingAmountCents(),
                lot.currencyCode(),
                lot.minIncrementCents(),
                lot.currentHighBidCents(),
                lot.highestBidderId(),
                lot.status(),
                lot.closeTime(),
                lot.version(),
                lot.createdAt(),
                lot.updatedAt()
        );
    }
}
