package com.flashdrop.api.service;

import com.flashdrop.api.controller.dto.AvailabilityItemRequest;
import com.flashdrop.api.controller.dto.AvailabilityItemResponse;
import com.flashdrop.api.controller.dto.AvailabilityRequest;
import com.flashdrop.api.controller.dto.AvailabilityResponse;
import com.flashdrop.api.repository.AvailabilityRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class AvailabilityService {

    private final AvailabilityRepository availabilityRepository;

    public AvailabilityService(AvailabilityRepository availabilityRepository) {
        this.availabilityRepository = availabilityRepository;
    }

    /**
     * Checks stock availability for all requested items in a warehouse using batched SQL array lookups
     * and preserves the original request item order.
     */
    @Transactional(readOnly = true)
    public AvailabilityResponse checkAvailability(AvailabilityRequest request) {
        String warehouseId = request.warehouseId();
        List<AvailabilityItemRequest> items = request.items();

        List<UUID> parsedUuids = new ArrayList<>(items.size());
        Set<UUID> distinctSkuUuids = new LinkedHashSet<>();
        Set<String> distinctSkuCodes = new LinkedHashSet<>();

        for (AvailabilityItemRequest item : items) {
            UUID parsedUuid = tryParseUuid(item.skuId());
            parsedUuids.add(parsedUuid);
            if (parsedUuid != null) {
                distinctSkuUuids.add(parsedUuid);
            } else {
                distinctSkuCodes.add(item.skuId());
            }
        }

        Map<String, Integer> availableByKey = new HashMap<>(distinctSkuUuids.size() + distinctSkuCodes.size());
        if (!distinctSkuUuids.isEmpty()) {
            availableByKey.putAll(
                    availabilityRepository.findAvailableQuantitiesByWarehouseAndSkuIds(warehouseId, distinctSkuUuids)
            );
        }
        if (!distinctSkuCodes.isEmpty()) {
            availableByKey.putAll(
                    availabilityRepository.findAvailableQuantitiesByWarehouseAndSkuCodes(warehouseId, distinctSkuCodes)
            );
        }

        List<AvailabilityItemResponse> responses = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            AvailabilityItemRequest item = items.get(i);
            UUID parsedUuid = parsedUuids.get(i);
            String lookupKey = (parsedUuid != null) ? parsedUuid.toString() : item.skuId();

            int availableQty = availableByKey.getOrDefault(lookupKey, 0);
            boolean inStock = availableQty >= item.requestedQty();
            responses.add(new AvailabilityItemResponse(
                    item.skuId(),
                    item.requestedQty(),
                    availableQty,
                    inStock
            ));
        }

        return new AvailabilityResponse(warehouseId, responses);
    }

    private static UUID tryParseUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
