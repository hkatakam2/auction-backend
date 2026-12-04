package com.flashdrop.api.controller.dto;

import com.flashdrop.api.repository.ReservationItem;

import java.time.Instant;
import java.util.UUID;

public record ReservationItemResponse(
        UUID skuId,
        int quantity,
        Instant createdAt
) {
    public static ReservationItemResponse from(ReservationItem item) {
        return new ReservationItemResponse(
                item.skuId(),
                item.quantity(),
                item.createdAt()
        );
    }
}
