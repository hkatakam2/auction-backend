package com.flashdrop.api.repository;

import java.time.Instant;
import java.util.UUID;

public record ReservationItem(
        UUID reservationId,
        UUID skuId,
        int quantity,
        Instant createdAt
) {
}
