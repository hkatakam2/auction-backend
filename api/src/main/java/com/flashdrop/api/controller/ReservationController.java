package com.flashdrop.api.controller;

import com.flashdrop.api.controller.dto.CreateReservationRequest;
import com.flashdrop.api.controller.dto.ReservationResponse;
import com.flashdrop.api.security.AuthContext;
import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.service.ReservationService;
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
@RequestMapping("/reservations")
public class ReservationController {

    private final ReservationService reservationService;

    public ReservationController(ReservationService reservationService) {
        this.reservationService = reservationService;
    }

    @PostMapping
    public ResponseEntity<ReservationResponse> createReservation(
            @Valid @RequestBody CreateReservationRequest request,
            HttpServletRequest httpRequest
    ) {
        AuthenticatedPrincipal principal = AuthContext.requirePrincipal(httpRequest);
        ReservationResponse created = reservationService.createReservation(principal, request);
        return ResponseEntity
                .created(URI.create("/reservations/" + created.id()))
                .body(created);
    }

    @GetMapping
    public ResponseEntity<List<ReservationResponse>> listReservations(HttpServletRequest httpRequest) {
        AuthenticatedPrincipal principal = AuthContext.requirePrincipal(httpRequest);
        return ResponseEntity.ok(reservationService.listReservations(principal));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ReservationResponse> getReservation(
            @PathVariable UUID id,
            HttpServletRequest httpRequest
    ) {
        AuthenticatedPrincipal principal = AuthContext.requirePrincipal(httpRequest);
        return ResponseEntity.ok(reservationService.getReservation(principal, id));
    }
}
