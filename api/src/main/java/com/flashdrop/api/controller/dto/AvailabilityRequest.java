package com.flashdrop.api.controller.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

public record AvailabilityRequest(
        @NotBlank(message = "must not be blank")
        @Size(max = 32, message = "must not exceed 32 characters")
        String warehouseId,

        @NotNull(message = "must not be null")
        @NotEmpty(message = "must not be empty")
        @Size(max = 25, message = "must not exceed 25 items")
        List<@NotNull(message = "must not be null") @Valid AvailabilityItemRequest> items
) {
}
