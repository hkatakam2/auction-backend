package com.flashdrop.api.service;

import com.flashdrop.api.error.DomainValidationException;
import com.flashdrop.api.repository.Bid;
import com.flashdrop.api.repository.BidRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class BidService {

    private static final int MIN_LIMIT = 1;
    private static final int MAX_LIMIT = 100;

    private final BidRepository bidRepository;

    public BidService(BidRepository bidRepository) {
        this.bidRepository = bidRepository;
    }

    @Transactional(readOnly = true)
    public List<Bid> listLotBids(UUID lotId, int limit) {
        if (limit < MIN_LIMIT || limit > MAX_LIMIT) {
            throw new DomainValidationException(
                    "VALIDATION_ERROR",
                    "limit must be between 1 and 100",
                    Map.of("field", "limit")
            );
        }
        return bidRepository.findTopBidsByLotId(lotId, limit);
    }
}
