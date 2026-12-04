-- Core schema for Flash-Drop & Live-Auction platform
-- Conventions:
--   * All monetary values are stored in BIGINT minor units (cents).
--   * All timestamps are TIMESTAMPTZ NOT NULL with no database defaults; supplied explicitly by the application Clock.
--   * Domain invariants and status enums are enforced via DB-level CHECK constraints.

CREATE TABLE dealers (
    id         UUID         PRIMARY KEY,
    name       VARCHAR(255) NOT NULL,
    email      VARCHAR(255) NOT NULL UNIQUE,
    status     VARCHAR(32)  NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL,
    updated_at TIMESTAMPTZ  NOT NULL,

    CONSTRAINT chk_dealers_status
        CHECK (status IN ('ACTIVE', 'SUSPENDED', 'INACTIVE'))
);

CREATE TABLE inventory_items (
    sku_id           UUID         PRIMARY KEY,
    sku_code         VARCHAR(64)  NOT NULL UNIQUE,
    name             VARCHAR(255) NOT NULL,
    unit_price_cents BIGINT       NOT NULL,
    total_qty        INTEGER      NOT NULL,
    available_qty    INTEGER      NOT NULL,
    status           VARCHAR(32)  NOT NULL,
    version          BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL,
    updated_at       TIMESTAMPTZ  NOT NULL,

    CONSTRAINT chk_inventory_items_unit_price_positive
        CHECK (unit_price_cents > 0),
    CONSTRAINT chk_inventory_items_total_qty_non_negative
        CHECK (total_qty >= 0),
    CONSTRAINT chk_inventory_items_available_qty_non_negative
        CHECK (available_qty >= 0),
    CONSTRAINT chk_inventory_items_available_lte_total
        CHECK (available_qty <= total_qty),
    CONSTRAINT chk_inventory_items_status
        CHECK (status IN ('ACTIVE', 'INACTIVE', 'DISCONTINUED')),
    CONSTRAINT chk_inventory_items_version_non_negative
        CHECK (version >= 0)
);

CREATE TABLE lots (
    id                     UUID         PRIMARY KEY,
    sku_id                 UUID         REFERENCES inventory_items (sku_id),
    title                  VARCHAR(255) NOT NULL,
    description            TEXT,
    starting_price_cents   BIGINT       NOT NULL,
    min_increment_cents    BIGINT       NOT NULL DEFAULT 100,
    current_high_bid_cents BIGINT,
    highest_bidder_id      UUID         REFERENCES dealers (id),
    status                 VARCHAR(32)  NOT NULL,
    close_time             TIMESTAMPTZ  NOT NULL,
    version                BIGINT       NOT NULL DEFAULT 0,
    created_at             TIMESTAMPTZ  NOT NULL,
    updated_at             TIMESTAMPTZ  NOT NULL,

    CONSTRAINT chk_lots_starting_price_positive
        CHECK (starting_price_cents > 0),
    CONSTRAINT chk_lots_min_increment_positive
        CHECK (min_increment_cents > 0),
    CONSTRAINT chk_lots_current_high_bid_valid
        CHECK (current_high_bid_cents IS NULL OR current_high_bid_cents >= starting_price_cents),
    CONSTRAINT chk_lots_high_bid_bidder_consistency
        CHECK (
            (current_high_bid_cents IS NULL AND highest_bidder_id IS NULL)
            OR (current_high_bid_cents IS NOT NULL AND highest_bidder_id IS NOT NULL)
        ),
    CONSTRAINT chk_lots_status
        CHECK (status IN ('SCHEDULED', 'OPEN', 'CLOSED', 'SETTLED', 'CANCELLED')),
    CONSTRAINT chk_lots_version_non_negative
        CHECK (version >= 0)
);

CREATE TABLE reservations (
    id              UUID         PRIMARY KEY,
    dealer_id       UUID         NOT NULL REFERENCES dealers (id),
    idempotency_key VARCHAR(128),
    status          VARCHAR(32)  NOT NULL,
    expires_at      TIMESTAMPTZ  NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL,
    updated_at      TIMESTAMPTZ  NOT NULL,

    CONSTRAINT chk_reservations_status
        CHECK (status IN ('ACTIVE', 'CONFIRMED', 'EXPIRED', 'CANCELLED'))
);

CREATE TABLE reservation_items (
    reservation_id UUID        NOT NULL REFERENCES reservations (id) ON DELETE CASCADE,
    sku_id         UUID        NOT NULL REFERENCES inventory_items (sku_id),
    quantity       INTEGER     NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL,

    PRIMARY KEY (reservation_id, sku_id),

    CONSTRAINT chk_reservation_items_quantity_positive
        CHECK (quantity > 0)
);

CREATE TABLE bids (
    id              UUID         PRIMARY KEY,
    lot_id          UUID         NOT NULL REFERENCES lots (id),
    dealer_id       UUID         NOT NULL REFERENCES dealers (id),
    amount_cents    BIGINT       NOT NULL,
    idempotency_key VARCHAR(128),
    status          VARCHAR(32)  NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL,
    updated_at      TIMESTAMPTZ  NOT NULL,

    CONSTRAINT chk_bids_amount_positive
        CHECK (amount_cents > 0),
    CONSTRAINT chk_bids_status
        CHECK (status IN ('ACCEPTED', 'OUTBID', 'WINNING', 'WON', 'REJECTED', 'CANCELLED'))
);

-- Indexes for operational queries, sweepers, and idempotency
CREATE INDEX idx_lots_open_close_time
    ON lots (close_time)
    WHERE status = 'OPEN';

CREATE INDEX idx_lots_sku_id
    ON lots (sku_id)
    WHERE sku_id IS NOT NULL;

CREATE INDEX idx_reservations_dealer_id
    ON reservations (dealer_id);

CREATE INDEX idx_reservations_active_expires_at
    ON reservations (expires_at)
    WHERE status = 'ACTIVE';

CREATE UNIQUE INDEX uq_reservations_dealer_idempotency_key
    ON reservations (dealer_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE INDEX idx_reservation_items_sku_id
    ON reservation_items (sku_id);

CREATE INDEX idx_bids_lot_amount_created
    ON bids (lot_id, amount_cents DESC, created_at ASC);

CREATE INDEX idx_bids_dealer_id
    ON bids (dealer_id);

CREATE UNIQUE INDEX uq_bids_dealer_idempotency_key
    ON bids (dealer_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
