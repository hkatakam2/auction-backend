package com.flashdrop.api.controller;

import com.flashdrop.api.config.LotsMoneyPhase;
import com.flashdrop.api.config.LotsMoneyPhaseState;
import com.flashdrop.api.controller.dto.LotsMoneyPhaseResponse;
import com.flashdrop.api.controller.dto.UpdateLotsMoneyPhaseRequest;
import com.flashdrop.api.error.ForbiddenException;
import com.flashdrop.api.security.AuthContext;
import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.Role;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ADMIN-only runtime toggle for zero-downtime Expand-and-Contract migration phases.
 */
@RestController
@RequestMapping("/admin/migration")
public class AdminMigrationController {

    private final LotsMoneyPhaseState phaseState;

    public AdminMigrationController(LotsMoneyPhaseState phaseState) {
        this.phaseState = phaseState;
    }

    @GetMapping("/lots-money-phase")
    public ResponseEntity<LotsMoneyPhaseResponse> getLotsMoneyPhase(HttpServletRequest httpRequest) {
        requireAdmin(httpRequest);
        LotsMoneyPhase current = phaseState.current();
        return ResponseEntity.ok(new LotsMoneyPhaseResponse(current.name(), current.name()));
    }

    @PostMapping("/lots-money-phase")
    public ResponseEntity<LotsMoneyPhaseResponse> updateLotsMoneyPhase(
            @Valid @RequestBody UpdateLotsMoneyPhaseRequest request,
            HttpServletRequest httpRequest
    ) {
        requireAdmin(httpRequest);
        LotsMoneyPhase next = LotsMoneyPhase.fromString(request.phase());
        LotsMoneyPhase previous = phaseState.setPhase(next);
        return ResponseEntity.ok(new LotsMoneyPhaseResponse(previous.name(), next.name()));
    }

    private static void requireAdmin(HttpServletRequest httpRequest) {
        AuthenticatedPrincipal principal = AuthContext.requirePrincipal(httpRequest);
        if (principal.role() != Role.ADMIN) {
            throw new ForbiddenException("Only ADMIN may inspect or modify migration phases");
        }
    }
}
