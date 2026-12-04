package com.flashdrop.api.controller.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record CreateInventoryRequest(
        @NotBlank(message = "must not be blank")
        @Size(max = 64, message = "must not exceed 64 characters")
        String skuCode,

        @NotBlank(message = "must not be blank")
        @Size(max = 255, message = "must not exceed 255 characters")
        String name,

        @NotNull(message = "must not be null")
        @Positive(message = "must be greater than 0")
        Long unitPriceCents,

        @Min(value = 0, message = "must be greater than or equal to 0")
        Integer totalQty,

        @NotNull(message = "must not be null")
        @Min(value = 0, message = "must be greater than or equal to 0")
        Integer availableQty,

        @Pattern(
                regexp = "ACTIVE|INACTIVE|DISCONTINUED",
                message = "must be one of: ACTIVE, INACTIVE, DISCONTINUED"
        )
        String status
) {
    @JsonIgnore
    @AssertTrue(message = "available_qty must not exceed total_qty")
    public boolean isAvailableQtyWithinTotal() {
        return totalQty == null || availableQty == null || availableQty <= totalQty;
    }
}
