package com.flashdrop.api.service;

import com.flashdrop.api.error.DomainValidationException;
import com.flashdrop.api.error.ResourceNotFoundException;
import com.flashdrop.api.repository.Dealer;
import com.flashdrop.api.repository.DealerRepository;
import com.flashdrop.api.security.PasswordHasher;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class DealerService {

    private final DealerRepository dealerRepository;
    private final PasswordHasher passwordHasher;
    private final Clock clock;

    public DealerService(DealerRepository dealerRepository, PasswordHasher passwordHasher, Clock clock) {
        this.dealerRepository = dealerRepository;
        this.passwordHasher = passwordHasher;
        this.clock = clock;
    }

    public Dealer createDealer(String name, String email, String status, String rawPassword, String role) {
        if (rawPassword != null && rawPassword.isBlank()) {
            throw new DomainValidationException(
                    "VALIDATION_ERROR",
                    "password must not be blank",
                    Map.of("field", "password")
            );
        }
        Instant now = clock.instant();
        String resolvedStatus = (status == null || status.isBlank()) ? "ACTIVE" : status;
        String resolvedRole = (role == null || role.isBlank()) ? "DEALER" : role;
        String passwordHash = (rawPassword != null) ? passwordHasher.hash(rawPassword) : "";

        Dealer dealer = new Dealer(
                UUID.randomUUID(),
                name,
                email,
                resolvedStatus,
                passwordHash,
                resolvedRole,
                now,
                now
        );
        dealerRepository.insert(dealer);
        return dealer;
    }

    public Dealer getDealer(UUID id) {
        return dealerRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("dealer", id.toString()));
    }

    public List<Dealer> listDealers() {
        return dealerRepository.findAll();
    }
}
