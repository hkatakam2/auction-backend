package com.flashdrop.api.security;

import java.util.UUID;

public record AuthenticatedPrincipal(
        UUID dealerId,
        Role role
) {
}
