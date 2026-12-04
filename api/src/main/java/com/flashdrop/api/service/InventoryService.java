package com.flashdrop.api.service;

import com.flashdrop.api.error.DomainValidationException;
import com.flashdrop.api.error.ResourceNotFoundException;
import com.flashdrop.api.repository.InventoryItem;
import com.flashdrop.api.repository.InventoryRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class InventoryService {

    private final InventoryRepository inventoryRepository;
    private final Clock clock;

    public InventoryService(InventoryRepository inventoryRepository, Clock clock) {
        this.inventoryRepository = inventoryRepository;
        this.clock = clock;
    }

    @Transactional
    public InventoryItem createInventory(
            String skuCode,
            String name,
            long unitPriceCents,
            Integer totalQty,
            int availableQty,
            String status
    ) {
        Instant now = clock.instant();
        int resolvedTotalQty = (totalQty != null) ? totalQty : availableQty;

        if (unitPriceCents <= 0) {
            throw new DomainValidationException(
                    "VALIDATION_ERROR",
                    "unit_price_cents must be greater than 0",
                    Map.of("field", "unit_price_cents")
            );
        }
        if (availableQty < 0) {
            throw new DomainValidationException(
                    "VALIDATION_ERROR",
                    "available_qty must be non-negative",
                    Map.of("field", "available_qty")
            );
        }
        if (resolvedTotalQty < 0) {
            throw new DomainValidationException(
                    "VALIDATION_ERROR",
                    "total_qty must be non-negative",
                    Map.of("field", "total_qty")
            );
        }
        if (availableQty > resolvedTotalQty) {
            throw new DomainValidationException(
                    "VALIDATION_ERROR",
                    "available_qty must not exceed total_qty",
                    Map.of("field", "available_qty")
            );
        }

        String resolvedStatus = (status == null || status.isBlank()) ? "ACTIVE" : status;
        InventoryItem item = new InventoryItem(
                UUID.randomUUID(),
                skuCode,
                name,
                unitPriceCents,
                resolvedTotalQty,
                availableQty,
                resolvedStatus,
                0L,
                now,
                now
        );
        inventoryRepository.insert(item);
        return item;
    }

    @Transactional(readOnly = true)
    public InventoryItem getInventory(UUID skuId) {
        return inventoryRepository.findBySkuId(skuId)
                .orElseThrow(() -> new ResourceNotFoundException("inventory_item", skuId.toString()));
    }

    @Transactional(readOnly = true)
    public List<InventoryItem> listInventory() {
        return inventoryRepository.findAll();
    }
}
