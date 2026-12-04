package com.flashdrop.api.controller.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

public record CreateReservationRequest(
        UUID dealerId,

        @Size(max = 128, message = "must not exceed 128 characters")
        String idempotencyKey,

        @Valid
        List<ReservationItemRequest> items
) {
}
