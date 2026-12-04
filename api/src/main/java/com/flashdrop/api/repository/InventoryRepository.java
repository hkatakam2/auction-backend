package com.flashdrop.api.repository;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class InventoryRepository {

    private static final RowMapper<InventoryItem> ROW_MAPPER = (rs, rowNum) -> new InventoryItem(
            rs.getObject("sku_id", UUID.class),
            rs.getString("sku_code"),
            rs.getString("name"),
            rs.getLong("unit_price_cents"),
            rs.getInt("total_qty"),
            rs.getInt("available_qty"),
            rs.getString("status"),
            rs.getLong("version"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
            rs.getObject("updated_at", OffsetDateTime.class).toInstant()
    );

    private final JdbcClient jdbcClient;

    public InventoryRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public void insert(InventoryItem item) {
        jdbcClient.sql("""
                        INSERT INTO inventory_items (
                            sku_id, sku_code, name, unit_price_cents, total_qty,
                            available_qty, status, version, created_at, updated_at
                        )
                        VALUES (
                            :skuId, :skuCode, :name, :unitPriceCents, :totalQty,
                            :availableQty, :status, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("skuId", item.skuId())
                .param("skuCode", item.skuCode())
                .param("name", item.name())
                .param("unitPriceCents", item.unitPriceCents())
                .param("totalQty", item.totalQty())
                .param("availableQty", item.availableQty())
                .param("status", item.status())
                .param("version", item.version())
                .param("createdAt", OffsetDateTime.ofInstant(item.createdAt(), ZoneOffset.UTC))
                .param("updatedAt", OffsetDateTime.ofInstant(item.updatedAt(), ZoneOffset.UTC))
                .update();
    }

    public Optional<InventoryItem> findBySkuId(UUID skuId) {
        return jdbcClient.sql("""
                        SELECT sku_id, sku_code, name, unit_price_cents, total_qty,
                               available_qty, status, version, created_at, updated_at
                        FROM inventory_items
                        WHERE sku_id = :skuId
                        """)
                .param("skuId", skuId)
                .query(ROW_MAPPER)
                .optional();
    }

    public List<InventoryItem> findAll() {
        return jdbcClient.sql("""
                        SELECT sku_id, sku_code, name, unit_price_cents, total_qty,
                               available_qty, status, version, created_at, updated_at
                        FROM inventory_items
                        ORDER BY created_at DESC, sku_id ASC
                        """)
                .query(ROW_MAPPER)
                .list();
    }
}
