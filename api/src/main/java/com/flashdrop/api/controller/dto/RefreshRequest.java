package com.flashdrop.api.controller.dto;

import jakarta.validation.constraints.NotBlank;

public record RefreshRequest(
        @NotBlank(message = "must not be blank")
        String refreshToken
) {
}
