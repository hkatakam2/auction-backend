package com.flashdrop.api.repository;

import java.time.Instant;
import java.util.UUID;

public record InventoryItem(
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
}
