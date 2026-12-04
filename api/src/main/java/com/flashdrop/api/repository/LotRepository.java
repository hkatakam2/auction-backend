package com.flashdrop.api.repository;

import com.flashdrop.api.config.LotsMoneyPhase;
import com.flashdrop.api.config.LotsMoneyPhaseState;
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

    private static final String SELECT_LEGACY_COLUMNS = """
            id, sku_id, seller_dealer_id, title, description,
            starting_price_cents AS starting_amount_cents,
            'USD'::char(3) AS currency_code,
            min_increment_cents, current_high_bid_cents, highest_bidder_id,
            status, close_time, version, created_at, updated_at""";

    private static final String SELECT_DUAL_WRITE_COLUMNS = """
            id, sku_id, seller_dealer_id, title, description,
            COALESCE(starting_amount_cents, starting_price_cents) AS starting_amount_cents,
            COALESCE(currency_code, 'USD') AS currency_code,
            min_increment_cents, current_high_bid_cents, highest_bidder_id,
            status, close_time, version, created_at, updated_at""";

    private static final String SELECT_NEW_ONLY_COLUMNS = """
            id, sku_id, seller_dealer_id, title, description,
            starting_amount_cents, currency_code,
            min_increment_cents, current_high_bid_cents, highest_bidder_id,
            status, close_time, version, created_at, updated_at""";

    private static final RowMapper<Lot> ROW_MAPPER = (rs, rowNum) -> {
        String rawCurrency = rs.getString("currency_code");
        String currency = (rawCurrency == null || rawCurrency.isBlank()) ? "USD" : rawCurrency.trim();
        return new Lot(
                rs.getObject("id", UUID.class),
                rs.getObject("sku_id", UUID.class),
                rs.getObject("seller_dealer_id", UUID.class),
                rs.getString("title"),
                rs.getString("description"),
                rs.getLong("starting_amount_cents"),
                currency,
                rs.getLong("min_increment_cents"),
                rs.getObject("current_high_bid_cents", Long.class),
                rs.getObject("highest_bidder_id", UUID.class),
                rs.getString("status"),
                rs.getObject("close_time", OffsetDateTime.class).toInstant(),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant()
        );
    };

    private final JdbcClient jdbcClient;
    private final LotsMoneyPhaseState phaseState;

    public LotRepository(JdbcClient jdbcClient, LotsMoneyPhaseState phaseState) {
        this.jdbcClient = jdbcClient;
        this.phaseState = phaseState;
    }

    public void insert(Lot lot) {
        LotsMoneyPhase phase = phaseState.current();
        switch (phase) {
            case LEGACY -> bindCommonInsertParams(
                    jdbcClient.sql("""
                                    INSERT INTO lots (
                                        id, sku_id, seller_dealer_id, title, description, starting_price_cents,
                                        min_increment_cents, current_high_bid_cents, highest_bidder_id,
                                        status, close_time, version, created_at, updated_at
                                    )
                                    VALUES (
                                        :id, :skuId, :sellerDealerId, :title, :description, :startingAmountCents,
                                        :minIncrementCents, :currentHighBidCents, :highestBidderId,
                                        :status, :closeTime, :version, :createdAt, :updatedAt
                                    )
                                    """),
                    lot
            ).update();
            case DUAL_WRITE -> bindCommonInsertParams(
                    jdbcClient.sql("""
                                    INSERT INTO lots (
                                        id, sku_id, seller_dealer_id, title, description,
                                        starting_price_cents, starting_amount_cents, currency_code,
                                        min_increment_cents, current_high_bid_cents, highest_bidder_id,
                                        status, close_time, version, created_at, updated_at
                                    )
                                    VALUES (
                                        :id, :skuId, :sellerDealerId, :title, :description,
                                        :startingAmountCents, :startingAmountCents, :currencyCode,
                                        :minIncrementCents, :currentHighBidCents, :highestBidderId,
                                        :status, :closeTime, :version, :createdAt, :updatedAt
                                    )
                                    """),
                    lot
            )
                    .param("currencyCode", lot.currencyCode())
                    .update();
            case NEW_ONLY -> bindCommonInsertParams(
                    jdbcClient.sql("""
                                    INSERT INTO lots (
                                        id, sku_id, seller_dealer_id, title, description,
                                        starting_amount_cents, currency_code,
                                        min_increment_cents, current_high_bid_cents, highest_bidder_id,
                                        status, close_time, version, created_at, updated_at
                                    )
                                    VALUES (
                                        :id, :skuId, :sellerDealerId, :title, :description,
                                        :startingAmountCents, :currencyCode,
                                        :minIncrementCents, :currentHighBidCents, :highestBidderId,
                                        :status, :closeTime, :version, :createdAt, :updatedAt
                                    )
                                    """),
                    lot
            )
                    .param("currencyCode", lot.currencyCode())
                    .update();
        }
    }

    public Optional<Lot> findById(UUID id) {
        String columns = selectColumnsForPhase(phaseState.current());
        return jdbcClient.sql("SELECT " + columns + " FROM lots WHERE id = :id")
                .param("id", id)
                .query(ROW_MAPPER)
                .optional();
    }

    public List<Lot> findAll() {
        String columns = selectColumnsForPhase(phaseState.current());
        return jdbcClient.sql("SELECT " + columns + " FROM lots ORDER BY created_at DESC, id ASC")
                .query(ROW_MAPPER)
                .list();
    }

    private static String selectColumnsForPhase(LotsMoneyPhase phase) {
        return switch (phase) {
            case LEGACY -> SELECT_LEGACY_COLUMNS;
            case DUAL_WRITE -> SELECT_DUAL_WRITE_COLUMNS;
            case NEW_ONLY -> SELECT_NEW_ONLY_COLUMNS;
        };
    }

    private static JdbcClient.StatementSpec bindCommonInsertParams(JdbcClient.StatementSpec spec, Lot lot) {
        return spec
                .param("id", lot.id())
                .param("skuId", lot.skuId(), Types.OTHER)
                .param("sellerDealerId", lot.sellerDealerId(), Types.OTHER)
                .param("title", lot.title())
                .param("description", lot.description(), Types.VARCHAR)
                .param("startingAmountCents", lot.startingAmountCents())
                .param("minIncrementCents", lot.minIncrementCents())
                .param("currentHighBidCents", lot.currentHighBidCents(), Types.BIGINT)
                .param("highestBidderId", lot.highestBidderId(), Types.OTHER)
                .param("status", lot.status())
                .param("closeTime", OffsetDateTime.ofInstant(lot.closeTime(), ZoneOffset.UTC))
                .param("version", lot.version())
                .param("createdAt", OffsetDateTime.ofInstant(lot.createdAt(), ZoneOffset.UTC))
                .param("updatedAt", OffsetDateTime.ofInstant(lot.updatedAt(), ZoneOffset.UTC));
    }
}
