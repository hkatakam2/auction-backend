package com.flashdrop.api.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record UpdateLotsMoneyPhaseRequest(
        @NotBlank(message = "must not be blank")
        @Pattern(
                regexp = "LEGACY|DUAL_WRITE|NEW_ONLY",
                message = "must be one of: LEGACY, DUAL_WRITE, NEW_ONLY"
        )
        String phase
) {
}
