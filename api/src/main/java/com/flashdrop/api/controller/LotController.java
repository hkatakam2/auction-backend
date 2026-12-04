package com.flashdrop.api.controller;

import com.flashdrop.api.controller.dto.CreateLotRequest;
import com.flashdrop.api.controller.dto.LotResponse;
import com.flashdrop.api.repository.Lot;
import com.flashdrop.api.service.LotService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.UUID;

@RestController
@RequestMapping("/lots")
public class LotController {

    private final LotService lotService;

    public LotController(LotService lotService) {
        this.lotService = lotService;
    }

    @PostMapping
    public ResponseEntity<LotResponse> createLot(@Valid @RequestBody CreateLotRequest request) {
        Lot created = lotService.createLot(
                request.skuId(),
                request.title(),
                request.description(),
                request.startingPriceCents(),
                request.minIncrementCents(),
                request.status(),
                request.closeTime()
        );
        return ResponseEntity
                .created(URI.create("/lots/" + created.id()))
                .body(LotResponse.from(created));
    }

    @GetMapping("/{id}")
    public ResponseEntity<LotResponse> getLot(@PathVariable UUID id) {
        return ResponseEntity.ok(LotResponse.from(lotService.getLot(id)));
    }
}
