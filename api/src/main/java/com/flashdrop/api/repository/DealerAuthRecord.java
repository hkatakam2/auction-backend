package com.flashdrop.api.repository;

import java.util.UUID;

public record DealerAuthRecord(
        UUID id,
        String email,
        String passwordHash,
        String role
) {
}
