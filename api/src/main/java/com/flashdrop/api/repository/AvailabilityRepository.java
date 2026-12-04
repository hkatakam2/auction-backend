package com.flashdrop.api.repository;

import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.SqlTypeValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Repository
public class AvailabilityRepository {

    private final JdbcClient jdbcClient;

    public AvailabilityRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    /**
     * Fetches available quantities for a batch of SKU UUIDs within a warehouse in a single query.
     */
    public Map<String, Integer> findAvailableQuantitiesByWarehouseAndSkuIds(
            String warehouseId,
            Collection<UUID> skuIds
    ) {
        if (skuIds == null || skuIds.isEmpty()) {
            return Map.of();
        }
        UUID[] idArray = skuIds.toArray(UUID[]::new);
        SqlTypeValue skuIdsParam = arrayParam("uuid", idArray);
        ResultSetExtractor<Map<String, Integer>> extractor = rs -> {
            Map<String, Integer> results = new HashMap<>();
            while (rs.next()) {
                results.put(rs.getObject("sku_id", UUID.class).toString(), rs.getInt("available_qty"));
            }
            return results;
        };

        return jdbcClient.sql("""
                        SELECT sku_id, available_qty
                        FROM inventory_items
                        WHERE warehouse_id = :warehouseId
                          AND sku_id = ANY(:skuIds)
                        """)
                .param("warehouseId", warehouseId)
                .param("skuIds", skuIdsParam)
                .query(extractor);
    }

    /**
     * Fetches available quantities for a batch of string SKU codes within a warehouse in a single query.
     */
    public Map<String, Integer> findAvailableQuantitiesByWarehouseAndSkuCodes(
            String warehouseId,
            Collection<String> skuCodes
    ) {
        if (skuCodes == null || skuCodes.isEmpty()) {
            return Map.of();
        }
        String[] codeArray = skuCodes.toArray(String[]::new);
        SqlTypeValue skuCodesParam = arrayParam("text", codeArray);
        ResultSetExtractor<Map<String, Integer>> extractor = rs -> {
            Map<String, Integer> results = new HashMap<>();
            while (rs.next()) {
                results.put(rs.getString("sku_code"), rs.getInt("available_qty"));
            }
            return results;
        };

        return jdbcClient.sql("""
                        SELECT sku_code, available_qty
                        FROM inventory_items
                        WHERE warehouse_id = :warehouseId
                          AND sku_code = ANY(:skuCodes)
                        """)
                .param("warehouseId", warehouseId)
                .param("skuCodes", skuCodesParam)
                .query(extractor);
    }

    private static SqlTypeValue arrayParam(String pgTypeName, Object[] elements) {
        return (ps, paramIndex, sqlType, typeName) -> {
            Array sqlArray = ps.getConnection().createArrayOf(pgTypeName, elements);
            ps.setArray(paramIndex, sqlArray);
        };
    }
}
