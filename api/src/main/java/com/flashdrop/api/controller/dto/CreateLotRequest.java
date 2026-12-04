package com.flashdrop.api.controller.dto;

import com.flashdrop.api.config.FutureClock;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.UUID;

public record CreateLotRequest(
        UUID skuId,

        UUID sellerDealerId,

        @NotBlank(message = "must not be blank")
        @Size(max = 255, message = "must not exceed 255 characters")
        String title,

        String description,

        @Positive(message = "must be greater than 0")
        Long startingPriceCents,

        @Positive(message = "must be greater than 0")
        Long startingAmountCents,

        @Pattern(
                regexp = "USD|CAD|EUR",
                message = "must be one of: USD, CAD, EUR"
        )
        String currencyCode,

        @Positive(message = "must be greater than 0")
        Long minIncrementCents,

        @Pattern(
                regexp = "SCHEDULED|OPEN|CLOSED|SETTLED|CANCELLED",
                message = "must be one of: SCHEDULED, OPEN, CLOSED, SETTLED, CANCELLED"
        )
        String status,

        @NotNull(message = "must not be null")
        @FutureClock
        Instant closeTime
) {
}
