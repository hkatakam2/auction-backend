-- Lab 3 Stage 1: Add warehouse_id to inventory_items for baseline profiling
-- Deliberately omits composite indexes in Stage 1 to establish an unoptimized baseline.

ALTER TABLE inventory_items
    ADD COLUMN warehouse_id VARCHAR(32) NOT NULL DEFAULT 'WH-01';
