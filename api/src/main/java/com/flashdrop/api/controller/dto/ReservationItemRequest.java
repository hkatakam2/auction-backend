package com.flashdrop.api.controller.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.util.UUID;

public record ReservationItemRequest(
        @NotNull(message = "must not be null")
        UUID skuId,

        @NotNull(message = "must not be null")
        @Positive(message = "must be greater than 0")
        Integer quantity
) {
}
