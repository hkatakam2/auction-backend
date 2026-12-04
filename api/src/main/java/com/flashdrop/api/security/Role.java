package com.flashdrop.api.security;

import com.flashdrop.api.error.UnauthorizedException;

public enum Role {
    DEALER,
    SUPPORT_READONLY,
    ADMIN;

    public static Role fromClaim(String value) {
        if (value == null || value.isBlank()) {
            throw new UnauthorizedException("INVALID_TOKEN", "Missing role claim");
        }
        try {
            return Role.valueOf(value);
        } catch (IllegalArgumentException ex) {
            throw new UnauthorizedException("INVALID_TOKEN", "Invalid role claim");
        }
    }
}
