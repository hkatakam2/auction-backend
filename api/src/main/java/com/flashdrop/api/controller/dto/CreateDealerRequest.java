package com.flashdrop.api.controller.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CreateDealerRequest(
        @NotBlank(message = "must not be blank")
        @Size(max = 255, message = "must not exceed 255 characters")
        String name,

        @NotBlank(message = "must not be blank")
        @Email(message = "must be a valid email address")
        @Size(max = 255, message = "must not exceed 255 characters")
        String email,

        @Pattern(
                regexp = "ACTIVE|SUSPENDED|INACTIVE",
                message = "must be one of: ACTIVE, SUSPENDED, INACTIVE"
        )
        String status
) {
}
