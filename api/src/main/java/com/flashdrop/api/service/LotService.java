package com.flashdrop.api.service;

import com.flashdrop.api.error.DomainValidationException;
import com.flashdrop.api.error.ResourceNotFoundException;
import com.flashdrop.api.repository.Lot;
import com.flashdrop.api.repository.LotRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class LotService {

    private static final Set<String> SUPPORTED_CURRENCIES = Set.of("USD", "CAD", "EUR");

    private final LotRepository lotRepository;
    private final Clock clock;

    public LotService(LotRepository lotRepository, Clock clock) {
        this.lotRepository = lotRepository;
        this.clock = clock;
    }

    @Transactional
    public Lot createLot(
            UUID skuId,
            UUID sellerDealerId,
            String title,
            String description,
            Long startingPriceCents,
            Long startingAmountCents,
            String currencyCode,
            Long minIncrementCents,
            String status,
            Instant closeTime
    ) {
        Instant now = clock.instant();

        if (startingAmountCents == null && startingPriceCents == null) {
            throw new DomainValidationException(
                    "VALIDATION_ERROR",
                    "starting_amount_cents is required",
                    List.of(Map.of("field", "starting_amount_cents", "message", "must not be null"))
            );
        }
        if (startingAmountCents != null && startingPriceCents != null
                && !startingAmountCents.equals(startingPriceCents)) {
            throw new DomainValidationException(
                    "VALIDATION_ERROR",
                    "starting_amount_cents and starting_price_cents must match when both are provided",
                    List.of(Map.of("field", "starting_amount_cents", "message", "must match starting_price_cents"))
            );
        }

        long resolvedAmount = startingAmountCents != null ? startingAmountCents : startingPriceCents;
        String amountField = startingAmountCents != null ? "starting_amount_cents" : "starting_price_cents";
        if (resolvedAmount <= 0) {
            throw new DomainValidationException(
                    "VALIDATION_ERROR",
                    amountField + " must be greater than 0",
                    List.of(Map.of("field", amountField, "message", "must be greater than 0"))
            );
        }

        String resolvedCurrency = (currencyCode == null || currencyCode.isBlank()) ? "USD" : currencyCode;
        if (!SUPPORTED_CURRENCIES.contains(resolvedCurrency)) {
            throw new DomainValidationException(
                    "VALIDATION_ERROR",
                    "currency_code must be one of: USD, CAD, EUR",
                    List.of(Map.of("field", "currency_code", "message", "must be one of: USD, CAD, EUR"))
            );
        }

        if (minIncrementCents != null && minIncrementCents <= 0) {
            throw new DomainValidationException(
                    "VALIDATION_ERROR",
                    "min_increment_cents must be greater than 0",
                    List.of(Map.of("field", "min_increment_cents", "message", "must be greater than 0"))
            );
        }
        if (closeTime == null || !closeTime.isAfter(now)) {
            throw new DomainValidationException(
                    "INVALID_CLOSE_TIME",
                    "close_time must be in the future",
                    List.of(Map.of("field", "close_time", "message", "must be in the future"))
            );
        }

        long resolvedMinIncrement = (minIncrementCents != null) ? minIncrementCents : 100L;
        String resolvedStatus = (status == null || status.isBlank()) ? "OPEN" : status;

        Lot lot = new Lot(
                UUID.randomUUID(),
                skuId,
                sellerDealerId,
                title,
                description,
                resolvedAmount,
                resolvedCurrency,
                resolvedMinIncrement,
                null,
                null,
                resolvedStatus,
                closeTime,
                0L,
                now,
                now
        );
        lotRepository.insert(lot);
        return lot;
    }

    @Transactional(readOnly = true)
    public Lot getLot(UUID id) {
        return lotRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("lot", id.toString()));
    }

    @Transactional(readOnly = true)
    public List<Lot> listLots() {
        return lotRepository.findAll();
    }
}
