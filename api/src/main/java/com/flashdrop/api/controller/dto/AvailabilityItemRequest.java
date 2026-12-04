package com.flashdrop.api.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record AvailabilityItemRequest(
        @NotBlank(message = "must not be blank")
        @Size(max = 64, message = "must not exceed 64 characters")
        String skuId,

        @NotNull(message = "must not be null")
        @Positive(message = "must be greater than 0")
        Integer requestedQty
) {
}
