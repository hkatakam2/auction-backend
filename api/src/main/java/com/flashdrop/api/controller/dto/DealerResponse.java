package com.flashdrop.api.controller.dto;

import com.flashdrop.api.repository.Dealer;

import java.time.Instant;
import java.util.UUID;

public record DealerResponse(
        UUID id,
        String name,
        String email,
        String status,
        String role,
        Instant createdAt,
        Instant updatedAt
) {
    public static DealerResponse from(Dealer dealer) {
        return new DealerResponse(
                dealer.id(),
                dealer.name(),
                dealer.email(),
                dealer.status(),
                dealer.role(),
                dealer.createdAt(),
                dealer.updatedAt()
        );
    }
}
