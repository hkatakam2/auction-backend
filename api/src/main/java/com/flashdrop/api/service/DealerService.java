package com.flashdrop.api.service;

import com.flashdrop.api.error.ResourceNotFoundException;
import com.flashdrop.api.repository.Dealer;
import com.flashdrop.api.repository.DealerRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

@Service
public class DealerService {

    private final DealerRepository dealerRepository;
    private final Clock clock;

    public DealerService(DealerRepository dealerRepository, Clock clock) {
        this.dealerRepository = dealerRepository;
        this.clock = clock;
    }

    @Transactional
    public Dealer createDealer(String name, String email, String status) {
        Instant now = clock.instant();
        String resolvedStatus = (status == null || status.isBlank()) ? "ACTIVE" : status;
        Dealer dealer = new Dealer(
                UUID.randomUUID(),
                name,
                email,
                resolvedStatus,
                now,
                now
        );
        dealerRepository.insert(dealer);
        return dealer;
    }

    @Transactional(readOnly = true)
    public Dealer getDealer(UUID id) {
        return dealerRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("dealer", id.toString()));
    }
}
