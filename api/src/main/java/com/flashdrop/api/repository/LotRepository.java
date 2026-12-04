package com.flashdrop.api.repository;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class LotRepository {

    private static final RowMapper<Lot> ROW_MAPPER = (rs, rowNum) -> new Lot(
            rs.getObject("id", UUID.class),
            rs.getObject("sku_id", UUID.class),
            rs.getObject("seller_dealer_id", UUID.class),
            rs.getString("title"),
            rs.getString("description"),
            rs.getLong("starting_price_cents"),
            rs.getLong("min_increment_cents"),
            rs.getObject("current_high_bid_cents", Long.class),
            rs.getObject("highest_bidder_id", UUID.class),
            rs.getString("status"),
            rs.getObject("close_time", OffsetDateTime.class).toInstant(),
            rs.getLong("version"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
            rs.getObject("updated_at", OffsetDateTime.class).toInstant()
    );

    private final JdbcClient jdbcClient;

    public LotRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public void insert(Lot lot) {
        jdbcClient.sql("""
                        INSERT INTO lots (
                            id, sku_id, seller_dealer_id, title, description, starting_price_cents,
                            min_increment_cents, current_high_bid_cents, highest_bidder_id,
                            status, close_time, version, created_at, updated_at
                        )
                        VALUES (
                            :id, :skuId, :sellerDealerId, :title, :description, :startingPriceCents,
                            :minIncrementCents, :currentHighBidCents, :highestBidderId,
                            :status, :closeTime, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", lot.id())
                .param("skuId", lot.skuId(), Types.OTHER)
                .param("sellerDealerId", lot.sellerDealerId(), Types.OTHER)
                .param("title", lot.title())
                .param("description", lot.description(), Types.VARCHAR)
                .param("startingPriceCents", lot.startingPriceCents())
                .param("minIncrementCents", lot.minIncrementCents())
                .param("currentHighBidCents", lot.currentHighBidCents(), Types.BIGINT)
                .param("highestBidderId", lot.highestBidderId(), Types.OTHER)
                .param("status", lot.status())
                .param("closeTime", OffsetDateTime.ofInstant(lot.closeTime(), ZoneOffset.UTC))
                .param("version", lot.version())
                .param("createdAt", OffsetDateTime.ofInstant(lot.createdAt(), ZoneOffset.UTC))
                .param("updatedAt", OffsetDateTime.ofInstant(lot.updatedAt(), ZoneOffset.UTC))
                .update();
    }

    public Optional<Lot> findById(UUID id) {
        return jdbcClient.sql("""
                        SELECT id, sku_id, seller_dealer_id, title, description, starting_price_cents,
                               min_increment_cents, current_high_bid_cents, highest_bidder_id,
                               status, close_time, version, created_at, updated_at
                        FROM lots
                        WHERE id = :id
                        """)
                .param("id", id)
                .query(ROW_MAPPER)
                .optional();
    }

    public List<Lot> findAll() {
        return jdbcClient.sql("""
                        SELECT id, sku_id, seller_dealer_id, title, description, starting_price_cents,
                               min_increment_cents, current_high_bid_cents, highest_bidder_id,
                               status, close_time, version, created_at, updated_at
                        FROM lots
                        ORDER BY created_at DESC, id ASC
                        """)
                .query(ROW_MAPPER)
                .list();
    }
}
