CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_inventory_wh_sku_avail
    ON inventory_items (warehouse_id, sku_id)
    INCLUDE (available_qty);

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_bids_lot_amount_created
    ON bids (lot_id, amount_cents DESC, created_at ASC);
