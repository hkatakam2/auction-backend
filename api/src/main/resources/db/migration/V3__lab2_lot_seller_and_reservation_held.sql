-- Lab 2: Lot seller ownership and HELD reservation status
-- Conventions:
--   * All timestamp columns use TIMESTAMPTZ with no database defaults; supplied explicitly by the application Clock.

ALTER TABLE lots
    ADD COLUMN seller_dealer_id UUID REFERENCES dealers (id);

CREATE INDEX idx_lots_seller_dealer_id
    ON lots (seller_dealer_id)
    WHERE seller_dealer_id IS NOT NULL;

ALTER TABLE reservations
    DROP CONSTRAINT chk_reservations_status,
    ADD CONSTRAINT chk_reservations_status
        CHECK (status IN ('HELD', 'ACTIVE', 'CONFIRMED', 'EXPIRED', 'CANCELLED'));

CREATE INDEX idx_reservations_held_expires_at
    ON reservations (expires_at)
    WHERE status = 'HELD';
