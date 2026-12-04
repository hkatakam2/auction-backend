#!/usr/bin/env bash
set -euo pipefail

BATCH_SIZE="${BATCH_SIZE:-5000}"
SLEEP_SECONDS="${SLEEP_SECONDS:-0.025}"
PGUSER="${PGUSER:-app}"
PGDATABASE="${PGDATABASE:-flashdrop}"

run_psql() {
    if [[ -n "${USE_DOCKER_PSQL:-}" ]]; then
        docker compose exec -T postgres psql -U "$PGUSER" -d "$PGDATABASE" -v ON_ERROR_STOP=1 -q -tA
    elif command -v psql >/dev/null 2>&1 && [[ -n "${PGHOST:-}" || -n "${PGPORT:-}" ]]; then
        psql -U "$PGUSER" -d "$PGDATABASE" -v ON_ERROR_STOP=1 -q -tA
    elif command -v psql >/dev/null 2>&1 && pg_isready -U "$PGUSER" -d "$PGDATABASE" >/dev/null 2>&1; then
        psql -U "$PGUSER" -d "$PGDATABASE" -v ON_ERROR_STOP=1 -q -tA
    else
        docker compose exec -T postgres psql -U "$PGUSER" -d "$PGDATABASE" -v ON_ERROR_STOP=1 -q -tA
    fi
}

echo "[backfill] Starting chunked backfill on lots (batch_size=${BATCH_SIZE}, pause=${SLEEP_SECONDS}s)..."

total_updated=0
batch_num=0
zero_update_retries=0
max_zero_retries=20

while true; do
    updated="$(run_psql <<SQL | tr -d '[:space:]'
BEGIN;
WITH batch AS (
    SELECT id
    FROM lots
    WHERE starting_amount_cents IS NULL OR currency_code IS NULL
    ORDER BY id
    LIMIT ${BATCH_SIZE}
    FOR UPDATE SKIP LOCKED
),
updated AS (
    UPDATE lots l
    SET starting_amount_cents = COALESCE(l.starting_amount_cents, l.starting_price_cents),
        currency_code         = COALESCE(l.currency_code, 'USD')
    FROM batch b
    WHERE l.id = b.id
    RETURNING 1
)
SELECT count(*) FROM updated;
COMMIT;
SQL
)"

    updated="${updated:-0}"
    if ! [[ "$updated" =~ ^[0-9]+$ ]]; then
        echo "[backfill] ERROR: Unexpected psql output for updated count: '${updated}'" >&2
        exit 1
    fi

    if (( updated > 0 )); then
        batch_num=$((batch_num + 1))
        total_updated=$((total_updated + updated))
        zero_update_retries=0
        echo "[backfill] batch=${batch_num} updated=${updated} total_updated=${total_updated}"
        sleep "$SLEEP_SECONDS"
        continue
    fi

    remaining="$(run_psql <<'SQL' | tr -d '[:space:]'
SELECT count(*) FROM lots WHERE starting_amount_cents IS NULL OR currency_code IS NULL;
SQL
)"
    remaining="${remaining:-0}"

    if (( remaining == 0 )); then
        echo "[backfill] Completed! total_updated=${total_updated}, remaining=0"
        exit 0
    fi

    zero_update_retries=$((zero_update_retries + 1))
    if (( zero_update_retries > max_zero_retries )); then
        echo "[backfill] ERROR: ${remaining} rows still need backfill after ${max_zero_retries} SKIP LOCKED retries." >&2
        exit 1
    fi

    echo "[backfill] 0 rows locked this pass (${remaining} remaining); retrying (${zero_update_retries}/${max_zero_retries})..."
    sleep "$SLEEP_SECONDS"
done
