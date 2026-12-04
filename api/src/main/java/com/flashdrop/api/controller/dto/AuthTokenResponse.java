package com.flashdrop.api.controller.dto;

public record AuthTokenResponse(
        String accessToken,
        String refreshToken,
        long expiresInSeconds
) {
}
