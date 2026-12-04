package com.flashdrop.api.controller;

import com.flashdrop.api.controller.dto.CreateDealerRequest;
import com.flashdrop.api.controller.dto.DealerResponse;
import com.flashdrop.api.error.ForbiddenException;
import com.flashdrop.api.repository.Dealer;
import com.flashdrop.api.security.AuthContext;
import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.Role;
import com.flashdrop.api.service.DealerService;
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
@RequestMapping("/dealers")
public class DealerController {

    private final DealerService dealerService;

    public DealerController(DealerService dealerService) {
        this.dealerService = dealerService;
    }

    @PostMapping
    public ResponseEntity<DealerResponse> createDealer(@Valid @RequestBody CreateDealerRequest request) {
        Dealer created = dealerService.createDealer(
                request.name(),
                request.email(),
                request.status(),
                request.password(),
                request.role()
        );
        return ResponseEntity
                .created(URI.create("/dealers/" + created.id()))
                .body(DealerResponse.from(created));
    }

    @GetMapping
    public ResponseEntity<List<DealerResponse>> listDealers(HttpServletRequest httpRequest) {
        AuthenticatedPrincipal principal = AuthContext.requirePrincipal(httpRequest);
        if (principal.role() == Role.DEALER) {
            throw new ForbiddenException("DEALER role cannot list all dealers");
        }
        List<DealerResponse> dealers = dealerService.listDealers().stream()
                .map(DealerResponse::from)
                .toList();
        return ResponseEntity.ok(dealers);
    }

    @GetMapping("/{id}")
    public ResponseEntity<DealerResponse> getDealer(
            @PathVariable UUID id,
            HttpServletRequest httpRequest
    ) {
        AuthenticatedPrincipal principal = AuthContext.requirePrincipal(httpRequest);
        if (principal.role() == Role.DEALER && !id.equals(principal.dealerId())) {
            throw new ForbiddenException("DEALER may only access their own dealer record");
        }
        return ResponseEntity.ok(DealerResponse.from(dealerService.getDealer(id)));
    }
}
