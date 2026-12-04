package com.flashdrop.api.controller;

import com.flashdrop.api.controller.dto.CreateLotRequest;
import com.flashdrop.api.controller.dto.LotResponse;
import com.flashdrop.api.error.ForbiddenException;
import com.flashdrop.api.repository.Lot;
import com.flashdrop.api.security.AuthContext;
import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.Role;
import com.flashdrop.api.service.LotService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/lots")
public class LotController {

    private final LotService lotService;

    public LotController(LotService lotService) {
        this.lotService = lotService;
    }

    @PostMapping
    public ResponseEntity<LotResponse> createLot(
            @Valid @RequestBody CreateLotRequest request,
            HttpServletRequest httpRequest
    ) {
        AuthenticatedPrincipal principal = AuthContext.requirePrincipal(httpRequest);
        if (principal.role() == Role.DEALER) {
            if (request.sellerDealerId() == null || !request.sellerDealerId().equals(principal.dealerId())) {
                throw new ForbiddenException(
                        "DEALER may only create lots with seller_dealer_id matching authenticated dealer"
                );
            }
        } else if (principal.role() != Role.ADMIN) {
            throw new ForbiddenException("Insufficient permissions to create lots");
        }

        Lot created = lotService.createLot(
                request.skuId(),
                request.sellerDealerId(),
                request.title(),
                request.description(),
                request.startingPriceCents(),
                request.startingAmountCents(),
                request.currencyCode(),
                request.minIncrementCents(),
                request.status(),
                request.closeTime()
        );
        return ResponseEntity
                .created(URI.create("/lots/" + created.id()))
                .body(LotResponse.from(created));
    }

    @GetMapping
    public ResponseEntity<List<LotResponse>> listLots() {
        List<LotResponse> lots = lotService.listLots().stream()
                .map(LotResponse::from)
                .toList();
        return ResponseEntity.ok(lots);
    }

    @GetMapping("/{id}")
    public ResponseEntity<LotResponse> getLot(@PathVariable UUID id) {
        return ResponseEntity.ok(LotResponse.from(lotService.getLot(id)));
    }
}
