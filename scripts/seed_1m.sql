-- Lab 3 Stage 1: Deterministic, idempotent 1M+ row baseline seeding script
-- Designed to run via psql as the `app` role:
--   psql -U app -d flashdrop -v ON_ERROR_STOP=1 -f scripts/seed_1m.sql
--
-- Deterministic seed credentials (password: FlashDropLab3!):
--   * dealer@lab3.flashdrop.local (role: DEALER, id: 11111111-1111-4111-8111-000000000001)
--   * admin@lab3.flashdrop.local  (role: ADMIN,  id: 11111111-1111-4111-8111-000000000002)
--
-- All timestamps are pinned to fixed UTC TIMESTAMPTZ values.

BEGIN;

SELECT set_config('app.current_role', 'ADMIN', true);

INSERT INTO dealers (id, name, email, status, password_hash, role, created_at, updated_at)
VALUES
    (
        '11111111-1111-4111-8111-000000000001'::uuid,
        'Lab 3 Seed Dealer',
        'dealer@lab3.flashdrop.local',
        'ACTIVE',
        '$2a$10$QM0SO5AReqk9rMXojh3fkuZcEDwNb5ECdWwN22zAYlKnnmH8j/li2',
        'DEALER',
        TIMESTAMPTZ '2026-01-01T00:00:00Z',
        TIMESTAMPTZ '2026-01-01T00:00:00Z'
    ),
    (
        '11111111-1111-4111-8111-000000000002'::uuid,
        'Lab 3 Seed Admin',
        'admin@lab3.flashdrop.local',
        'ACTIVE',
        '$2a$10$QM0SO5AReqk9rMXojh3fkuZcEDwNb5ECdWwN22zAYlKnnmH8j/li2',
        'ADMIN',
        TIMESTAMPTZ '2026-01-01T00:00:00Z',
        TIMESTAMPTZ '2026-01-01T00:00:00Z'
    )
ON CONFLICT DO NOTHING;

INSERT INTO inventory_items (
    sku_id,
    sku_code,
    warehouse_id,
    name,
    unit_price_cents,
    total_qty,
    available_qty,
    status,
    version,
    created_at,
    updated_at
)
SELECT
    ('00000000-0000-4000-8000-' || lpad(to_hex(g), 12, '0'))::uuid,
    'SKU-' || lpad(g::text, 7, '0'),
    'WH-' || lpad((((g - 1) % 20) + 1)::text, 2, '0'),
    'Item ' || lpad(g::text, 7, '0'),
    1000::bigint + ((g % 500) * 100::bigint),
    50,
    (g % 50),
    'ACTIVE',
    0,
    TIMESTAMPTZ '2026-01-01T00:00:00Z',
    TIMESTAMPTZ '2026-01-01T00:00:00Z'
FROM generate_series(1, 1000000) AS g
ON CONFLICT DO NOTHING;

INSERT INTO lots (
    id,
    sku_id,
    seller_dealer_id,
    title,
    description,
    starting_amount_cents,
    currency_code,
    min_increment_cents,
    current_high_bid_cents,
    highest_bidder_id,
    status,
    close_time,
    version,
    created_at,
    updated_at
)
SELECT
    ('22222222-2222-4222-8222-' || lpad(to_hex(g), 12, '0'))::uuid,
    ('00000000-0000-4000-8000-' || lpad(to_hex(g), 12, '0'))::uuid,
    '11111111-1111-4111-8111-000000000001'::uuid,
    'Lab 3 Lot ' || lpad(g::text, 4, '0'),
    'Baseline profiling lot ' || g,
    10000::bigint,
    'USD',
    100::bigint,
    NULL,
    NULL,
    'OPEN',
    TIMESTAMPTZ '2027-01-01T00:00:00Z' + (g * INTERVAL '1 minute'),
    0,
    TIMESTAMPTZ '2026-01-01T00:00:00Z' + (g * INTERVAL '1 second'),
    TIMESTAMPTZ '2026-01-01T00:00:00Z' + (g * INTERVAL '1 second')
FROM generate_series(1, 1000) AS g
ON CONFLICT DO NOTHING;

INSERT INTO bids (
    id,
    lot_id,
    dealer_id,
    amount_cents,
    idempotency_key,
    status,
    created_at,
    updated_at
)
SELECT
    ('33333333-3333-4333-8333-' || lpad(to_hex(g), 12, '0'))::uuid,
    ('22222222-2222-4222-8222-' || lpad(to_hex(((g - 1) % 1000) + 1), 12, '0'))::uuid,
    CASE
        WHEN (g % 2) = 0 THEN '11111111-1111-4111-8111-000000000001'::uuid
        ELSE '11111111-1111-4111-8111-000000000002'::uuid
    END,
    10000::bigint + (((g::bigint * 7919) % 500) * 100::bigint),
    NULL,
    'ACCEPTED',
    TIMESTAMPTZ '2026-01-01T00:00:00Z' + (g * INTERVAL '100 milliseconds'),
    TIMESTAMPTZ '2026-01-01T00:00:00Z' + (g * INTERVAL '100 milliseconds')
FROM generate_series(1, 1000000) AS g
ON CONFLICT DO NOTHING;

COMMIT;

VACUUM ANALYZE inventory_items, lots, bids;
