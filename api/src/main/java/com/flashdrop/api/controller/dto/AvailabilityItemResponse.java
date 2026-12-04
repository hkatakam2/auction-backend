package com.flashdrop.api.controller.dto;

public record AvailabilityItemResponse(
        String skuId,
        int requestedQty,
        int availableQty,
        boolean inStock
) {
}
