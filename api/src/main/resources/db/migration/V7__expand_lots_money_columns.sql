-- Phase 1 (Expand): Add nullable starting_amount_cents and currency_code columns with NOT VALID check constraints.
-- Every DDL statement is guarded by SET lock_timeout = '2s'; to avoid blocking live traffic on lock queues.

SET lock_timeout = '2s';
ALTER TABLE lots
    ADD COLUMN starting_amount_cents BIGINT,
    ADD COLUMN currency_code CHAR(3);

SET lock_timeout = '2s';
ALTER TABLE lots
    ADD CONSTRAINT chk_lots_starting_amount_pos
        CHECK (starting_amount_cents > 0) NOT VALID;

SET lock_timeout = '2s';
ALTER TABLE lots
    ADD CONSTRAINT chk_lots_currency_code
        CHECK (currency_code IN ('USD', 'CAD', 'EUR')) NOT VALID;

RESET lock_timeout;
