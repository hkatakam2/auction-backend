package com.flashdrop.api.controller;

import com.flashdrop.api.controller.dto.BidResponse;
import com.flashdrop.api.service.BidService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
public class BidController {

    private final BidService bidService;

    public BidController(BidService bidService) {
        this.bidService = bidService;
    }

    @GetMapping("/lots/{id}/bids")
    public ResponseEntity<List<BidResponse>> listLotBids(
            @PathVariable UUID id,
            @RequestParam(name = "limit", defaultValue = "20") int limit
    ) {
        List<BidResponse> bids = bidService.listLotBids(id, limit).stream()
                .map(BidResponse::from)
                .toList();
        return ResponseEntity.ok(bids);
    }
}
