package com.flashdrop.api.controller.dto;

import java.util.List;

public record AvailabilityResponse(
        String warehouseId,
        List<AvailabilityItemResponse> items
) {
}
