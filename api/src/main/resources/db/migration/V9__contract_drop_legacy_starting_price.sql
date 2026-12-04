-- Phase 4 (Contract): Drop helper NOT NULL check constraints and legacy starting_price_cents column.
-- Every DDL statement is guarded by SET lock_timeout = '2s';.

SET lock_timeout = '2s';
ALTER TABLE lots
    DROP CONSTRAINT chk_lots_starting_amount_not_null,
    DROP CONSTRAINT chk_lots_currency_not_null;

SET lock_timeout = '2s';
ALTER TABLE lots
    DROP COLUMN starting_price_cents;

RESET lock_timeout;
