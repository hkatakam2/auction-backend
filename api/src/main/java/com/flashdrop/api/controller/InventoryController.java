package com.flashdrop.api.controller;

import com.flashdrop.api.controller.dto.CreateInventoryRequest;
import com.flashdrop.api.controller.dto.InventoryResponse;
import com.flashdrop.api.error.ForbiddenException;
import com.flashdrop.api.repository.InventoryItem;
import com.flashdrop.api.security.AuthContext;
import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.Role;
import com.flashdrop.api.service.InventoryService;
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
@RequestMapping("/inventory")
public class InventoryController {

    private final InventoryService inventoryService;

    public InventoryController(InventoryService inventoryService) {
        this.inventoryService = inventoryService;
    }

    @PostMapping
    public ResponseEntity<InventoryResponse> createInventory(@Valid @RequestBody CreateInventoryRequest request) {
        InventoryItem created = inventoryService.createInventory(
                request.skuCode(),
                request.name(),
                request.unitPriceCents(),
                request.totalQty(),
                request.availableQty(),
                request.status()
        );
        return ResponseEntity
                .created(URI.create("/inventory/" + created.skuId()))
                .body(InventoryResponse.from(created));
    }

    @GetMapping
    public ResponseEntity<List<InventoryResponse>> listInventory(HttpServletRequest httpRequest) {
        AuthenticatedPrincipal principal = AuthContext.requirePrincipal(httpRequest);
        if (principal.role() == Role.DEALER) {
            throw new ForbiddenException("DEALER role cannot list all inventory items");
        }
        List<InventoryResponse> items = inventoryService.listInventory().stream()
                .map(InventoryResponse::from)
                .toList();
        return ResponseEntity.ok(items);
    }

    @GetMapping("/{skuId}")
    public ResponseEntity<InventoryResponse> getInventory(@PathVariable UUID skuId) {
        return ResponseEntity.ok(InventoryResponse.from(inventoryService.getInventory(skuId)));
    }
}
