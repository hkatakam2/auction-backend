package com.flashdrop.api.controller.dto;

import com.flashdrop.api.repository.InventoryItem;

import java.time.Instant;
import java.util.UUID;

public record InventoryResponse(
        UUID skuId,
        String skuCode,
        String name,
        long unitPriceCents,
        int totalQty,
        int availableQty,
        String status,
        long version,
        Instant createdAt,
        Instant updatedAt
) {
    public static InventoryResponse from(InventoryItem item) {
        return new InventoryResponse(
                item.skuId(),
                item.skuCode(),
                item.name(),
                item.unitPriceCents(),
                item.totalQty(),
                item.availableQty(),
                item.status(),
                item.version(),
                item.createdAt(),
                item.updatedAt()
        );
    }
}
