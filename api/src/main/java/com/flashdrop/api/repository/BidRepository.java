package com.flashdrop.api.repository;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Repository
public class BidRepository {

    private static final RowMapper<Bid> ROW_MAPPER = (rs, rowNum) -> new Bid(
            rs.getObject("id", UUID.class),
            rs.getObject("lot_id", UUID.class),
            rs.getObject("dealer_id", UUID.class),
            rs.getLong("amount_cents"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant()
    );

    private final JdbcClient jdbcClient;

    public BidRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public List<Bid> findTopBidsByLotId(UUID lotId, int limit) {
        return jdbcClient.sql("""
                        SELECT id, lot_id, dealer_id, amount_cents, created_at
                        FROM bids
                        WHERE lot_id = :lotId
                        ORDER BY amount_cents DESC, created_at ASC
                        LIMIT :limit
                        """)
                .param("lotId", lotId)
                .param("limit", limit)
                .query(ROW_MAPPER)
                .list();
    }
}
