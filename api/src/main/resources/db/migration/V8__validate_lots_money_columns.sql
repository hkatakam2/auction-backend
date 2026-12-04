-- Phase 3 (Validate): Validate check constraints online without holding SHARE ROW EXCLUSIVE across table scans.
-- Runs non-transactionally (see V8__validate_lots_money_columns.sql.conf) with SET lock_timeout = '2s'; per statement.

SET lock_timeout = '2s';
ALTER TABLE lots
    VALIDATE CONSTRAINT chk_lots_starting_amount_pos;

SET lock_timeout = '2s';
ALTER TABLE lots
    VALIDATE CONSTRAINT chk_lots_currency_code;

SET lock_timeout = '2s';
ALTER TABLE lots
    ADD CONSTRAINT chk_lots_starting_amount_not_null
        CHECK (starting_amount_cents IS NOT NULL) NOT VALID;

SET lock_timeout = '2s';
ALTER TABLE lots
    ADD CONSTRAINT chk_lots_currency_not_null
        CHECK (currency_code IS NOT NULL) NOT VALID;

SET lock_timeout = '2s';
ALTER TABLE lots
    VALIDATE CONSTRAINT chk_lots_starting_amount_not_null;

SET lock_timeout = '2s';
ALTER TABLE lots
    VALIDATE CONSTRAINT chk_lots_currency_not_null;

SET lock_timeout = '2s';
ALTER TABLE lots
    ALTER COLUMN starting_amount_cents SET NOT NULL,
    ALTER COLUMN currency_code SET NOT NULL,
    ALTER COLUMN starting_price_cents DROP NOT NULL;

RESET lock_timeout;
