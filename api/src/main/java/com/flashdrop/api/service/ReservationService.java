package com.flashdrop.api.service;

import com.flashdrop.api.controller.dto.CreateReservationRequest;
import com.flashdrop.api.controller.dto.ReservationItemRequest;
import com.flashdrop.api.controller.dto.ReservationResponse;
import com.flashdrop.api.error.ForbiddenException;
import com.flashdrop.api.error.ResourceNotFoundException;
import com.flashdrop.api.repository.Reservation;
import com.flashdrop.api.repository.ReservationItem;
import com.flashdrop.api.repository.ReservationRepository;
import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.Role;
import com.flashdrop.api.security.TenantTransactionTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class ReservationService {

    public static final Duration RESERVATION_HOLD_TTL = Duration.ofMinutes(10);

    private final ReservationRepository reservationRepository;
    private final TenantTransactionTemplate tenantTransactionTemplate;
    private final Clock clock;

    public ReservationService(
            ReservationRepository reservationRepository,
            TenantTransactionTemplate tenantTransactionTemplate,
            Clock clock
    ) {
        this.reservationRepository = reservationRepository;
        this.tenantTransactionTemplate = tenantTransactionTemplate;
        this.clock = clock;
    }

    public ReservationResponse createReservation(
            AuthenticatedPrincipal principal,
            CreateReservationRequest request
    ) {
        UUID targetDealerId;
        if (principal.role() == Role.DEALER) {
            if (request.dealerId() != null && !request.dealerId().equals(principal.dealerId())) {
                throw new ForbiddenException("DEALER may only create reservations for themselves");
            }
            targetDealerId = principal.dealerId();
        } else if (principal.role() == Role.ADMIN) {
            targetDealerId = request.dealerId() != null ? request.dealerId() : principal.dealerId();
        } else {
            throw new ForbiddenException("Insufficient permissions to create reservations");
        }

        return tenantTransactionTemplate.execute(() -> {
            Instant now = clock.instant();
            UUID reservationId = UUID.randomUUID();
            Reservation reservation = new Reservation(
                    reservationId,
                    targetDealerId,
                    request.idempotencyKey(),
                    "HELD",
                    now.plus(RESERVATION_HOLD_TTL),
                    now,
                    now
            );
            reservationRepository.insertReservation(reservation);

            List<ReservationItem> savedItems = new ArrayList<>();
            if (request.items() != null) {
                for (ReservationItemRequest itemReq : request.items()) {
                    ReservationItem item = new ReservationItem(
                            reservationId,
                            itemReq.skuId(),
                            itemReq.quantity(),
                            now
                    );
                    reservationRepository.insertItem(item);
                    savedItems.add(item);
                }
            }
            return ReservationResponse.from(reservation, savedItems);
        });
    }

    public ReservationResponse getReservation(AuthenticatedPrincipal principal, UUID id) {
        return tenantTransactionTemplate.executeReadOnly(() -> {
            Reservation reservation = reservationRepository.findById(id)
                    .orElseThrow(() -> new ResourceNotFoundException("reservation", id.toString()));
            if (principal.role() == Role.DEALER && !reservation.dealerId().equals(principal.dealerId())) {
                throw new ForbiddenException("DEALER may only access their own reservations");
            }
            List<ReservationItem> items = reservationRepository.findItemsByReservationId(id);
            return ReservationResponse.from(reservation, items);
        });
    }

    public List<ReservationResponse> listReservations(AuthenticatedPrincipal principal) {
        if (principal.role() != Role.ADMIN && principal.role() != Role.SUPPORT_READONLY) {
            throw new ForbiddenException("DEALER role cannot list all reservations");
        }
        return tenantTransactionTemplate.executeReadOnly(() -> reservationRepository.findAll().stream()
                .map(res -> ReservationResponse.from(res, reservationRepository.findItemsByReservationId(res.id())))
                .toList());
    }
}
