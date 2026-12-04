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
import java.util.UUID;

@Service
public class LotService {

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
            long startingPriceCents,
            Long minIncrementCents,
            String status,
            Instant closeTime
    ) {
        Instant now = clock.instant();

        if (startingPriceCents <= 0) {
            throw new DomainValidationException(
                    "VALIDATION_ERROR",
                    "starting_price_cents must be greater than 0",
                    Map.of("field", "starting_price_cents")
            );
        }
        if (minIncrementCents != null && minIncrementCents <= 0) {
            throw new DomainValidationException(
                    "VALIDATION_ERROR",
                    "min_increment_cents must be greater than 0",
                    Map.of("field", "min_increment_cents")
            );
        }
        if (closeTime == null || !closeTime.isAfter(now)) {
            throw new DomainValidationException(
                    "INVALID_CLOSE_TIME",
                    "close_time must be in the future",
                    Map.of("field", "close_time")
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
                startingPriceCents,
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
