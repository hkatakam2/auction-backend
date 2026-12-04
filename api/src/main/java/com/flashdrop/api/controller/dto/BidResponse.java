package com.flashdrop.api.controller.dto;

import com.flashdrop.api.repository.Bid;

import java.time.Instant;
import java.util.UUID;

public record BidResponse(
        UUID id,
        UUID lotId,
        UUID dealerId,
        long amountCents,
        Instant createdAt
) {
    public static BidResponse from(Bid bid) {
        return new BidResponse(
                bid.id(),
                bid.lotId(),
                bid.dealerId(),
                bid.amountCents(),
                bid.createdAt()
        );
    }
}
