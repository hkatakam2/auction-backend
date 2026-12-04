package com.flashdrop.api.controller;

import com.flashdrop.api.controller.dto.CreateDealerRequest;
import com.flashdrop.api.controller.dto.DealerResponse;
import com.flashdrop.api.repository.Dealer;
import com.flashdrop.api.service.DealerService;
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
@RequestMapping("/dealers")
public class DealerController {

    private final DealerService dealerService;

    public DealerController(DealerService dealerService) {
        this.dealerService = dealerService;
    }

    @PostMapping
    public ResponseEntity<DealerResponse> createDealer(@Valid @RequestBody CreateDealerRequest request) {
        Dealer created = dealerService.createDealer(request.name(), request.email(), request.status());
        return ResponseEntity
                .created(URI.create("/dealers/" + created.id()))
                .body(DealerResponse.from(created));
    }

    @GetMapping("/{id}")
    public ResponseEntity<DealerResponse> getDealer(@PathVariable UUID id) {
        return ResponseEntity.ok(DealerResponse.from(dealerService.getDealer(id)));
    }
}
