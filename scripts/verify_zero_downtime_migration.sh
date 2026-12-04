#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

API_URL="${API_URL:-http://localhost:8080}"
DEALER_EMAIL="dealer@zerodowntime.flashdrop.local"
ADMIN_EMAIL="admin@zerodowntime.flashdrop.local"
PASSWORD="FlashDropLab3!"
DEALER_ID="55555555-5555-4555-8555-000000000001"
ADMIN_ID="55555555-5555-4555-8555-000000000002"
SEEDED_LOTS_COUNT=50000

WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/flashdrop-zdm.XXXXXX")"
SUMMARY_FILE="${WORK_DIR}/k6-summary.json"
K6_LOG="${WORK_DIR}/k6.log"
K6_CONTAINER_NAME="flashdrop-k6-zdm-$$"
K6_PID=""
K6_USING_DOCKER=0

cleanup() {
    if (( K6_USING_DOCKER == 1 )); then
        docker rm -f "$K6_CONTAINER_NAME" >/dev/null 2>&1 || true
    elif [[ -n "$K6_PID" ]] && kill -0 "$K6_PID" >/dev/null 2>&1; then
        kill -TERM "$K6_PID" >/dev/null 2>&1 || true
    fi
    rm -rf "$WORK_DIR"
}
trap cleanup EXIT

psql_app() {
    docker compose exec -T postgres psql -U app -d flashdrop -v ON_ERROR_STOP=1 -q -tA
}

login_token() {
    local email="$1"
    local resp
    resp="$(curl -fsS -X POST "${API_URL}/auth/login" \
        -H "Content-Type: application/json" \
        -d "{\"email\":\"${email}\",\"password\":\"${PASSWORD}\"}")"
    python3 -c 'import json,sys; print(json.loads(sys.argv[1])["access_token"])' "$resp"
}

switch_phase() {
    local token="$1"
    local target_phase="$2"
    local resp
    resp="$(curl -fsS -X POST "${API_URL}/admin/migration/lots-money-phase" \
        -H "Authorization: Bearer ${token}" \
        -H "Content-Type: application/json" \
        -d "{\"phase\":\"${target_phase}\"}")"
    echo "[verify] Switched API phase -> ${resp}"
}

assert_k6_alive() {
    if (( K6_USING_DOCKER == 1 )); then
        local running
        running="$(docker inspect -f '{{.State.Running}}' "$K6_CONTAINER_NAME" 2>/dev/null || echo "false")"
        if [[ "$running" != "true" ]]; then
            echo "[verify] ERROR: k6 container exited prematurely!" >&2
            docker logs "$K6_CONTAINER_NAME" >&2 || true
            exit 1
        fi
    else
        if ! kill -0 "$K6_PID" >/dev/null 2>&1; then
            echo "[verify] ERROR: k6 process exited prematurely!" >&2
            cat "$K6_LOG" >&2 || true
            exit 1
        fi
    fi
}

echo "=== Step 1: Boot stack at pre-refactor schema (SPRING_FLYWAY_TARGET=6, LOTS_MONEY_PHASE=LEGACY) ==="
docker compose down -v
SPRING_FLYWAY_TARGET=6 LOTS_MONEY_PHASE=LEGACY docker compose up -d --build --wait

ready_body="$(curl -fsS "${API_URL}/health/ready")"
echo "[verify] Readiness: ${ready_body}"
echo "$ready_body" | grep -q '"status":"UP"'

flyway_ver="$(psql_app <<'SQL' | tr -d '[:space:]'
SELECT max(version::int) FROM flyway_schema_history WHERE success = true;
SQL
)"
echo "[verify] Flyway schema version: ${flyway_ver}"
[[ "$flyway_ver" == "6" ]] || { echo "Expected Flyway version 6, got ${flyway_ver}" >&2; exit 1; }

echo "=== Step 2: Seed DEALER, ADMIN, and ${SEEDED_LOTS_COUNT} legacy lots ==="
psql_app <<'SQL'
BEGIN;
SELECT set_config('app.current_role', 'ADMIN', true);

INSERT INTO dealers (id, name, email, status, password_hash, role, created_at, updated_at)
VALUES
    (
        '55555555-5555-4555-8555-000000000001'::uuid,
        'Zero Downtime Dealer',
        'dealer@zerodowntime.flashdrop.local',
        'ACTIVE',
        '$2a$10$QM0SO5AReqk9rMXojh3fkuZcEDwNb5ECdWwN22zAYlKnnmH8j/li2',
        'DEALER',
        TIMESTAMPTZ '2026-01-01T00:00:00Z',
        TIMESTAMPTZ '2026-01-01T00:00:00Z'
    ),
    (
        '55555555-5555-4555-8555-000000000002'::uuid,
        'Zero Downtime Admin',
        'admin@zerodowntime.flashdrop.local',
        'ACTIVE',
        '$2a$10$QM0SO5AReqk9rMXojh3fkuZcEDwNb5ECdWwN22zAYlKnnmH8j/li2',
        'ADMIN',
        TIMESTAMPTZ '2026-01-01T00:00:00Z',
        TIMESTAMPTZ '2026-01-01T00:00:00Z'
    )
ON CONFLICT DO NOTHING;

INSERT INTO lots (
    id,
    sku_id,
    seller_dealer_id,
    title,
    description,
    starting_price_cents,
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
    ('44444444-4444-4444-8444-' || lpad(to_hex(g), 12, '0'))::uuid,
    NULL,
    '55555555-5555-4555-8555-000000000001'::uuid,
    'Seeded Lot ' || lpad(g::text, 5, '0'),
    'Zero downtime migration seed lot ' || g,
    10000::bigint + ((g % 250) * 100::bigint),
    100::bigint,
    NULL,
    NULL,
    'OPEN',
    TIMESTAMPTZ '2027-06-01T00:00:00Z' + (g * INTERVAL '1 second'),
    0,
    TIMESTAMPTZ '2026-01-01T00:00:00Z' + (g * INTERVAL '1 millisecond'),
    TIMESTAMPTZ '2026-01-01T00:00:00Z' + (g * INTERVAL '1 millisecond')
FROM generate_series(1, 50000) AS g
ON CONFLICT DO NOTHING;

COMMIT;
ANALYZE lots;
SQL

seeded_count="$(psql_app <<'SQL' | tr -d '[:space:]'
SELECT count(*) FROM lots;
SQL
)"
echo "[verify] Seeded lots count: ${seeded_count}"
(( seeded_count >= 50000 )) || { echo "Expected >= 50000 seeded lots, got ${seeded_count}" >&2; exit 1; }

ADMIN_TOKEN="$(login_token "$ADMIN_EMAIL")"
DEALER_TOKEN="$(login_token "$DEALER_EMAIL")"

echo "=== Step 3: Start continuous k6 load (15 req/sec POST /lots + GET /lots/{id}) ==="
if command -v k6 >/dev/null 2>&1; then
    BASE_URL="${API_URL}" \
    LOGIN_EMAIL="${DEALER_EMAIL}" \
    LOGIN_PASSWORD="${PASSWORD}" \
    DEALER_ID="${DEALER_ID}" \
    SEEDED_LOTS_COUNT="${SEEDED_LOTS_COUNT}" \
    SUMMARY_OUT="${SUMMARY_FILE}" \
    k6 run "${ROOT_DIR}/scripts/load_zero_downtime.js" >"$K6_LOG" 2>&1 &
    K6_PID=$!
else
    K6_USING_DOCKER=1
    API_CONTAINER_ID="$(docker compose ps -q api)"
    COMPOSE_NET="$(docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}' "$API_CONTAINER_ID")"
    chmod 777 "$WORK_DIR"
    docker run -d \
        --name "$K6_CONTAINER_NAME" \
        --network "$COMPOSE_NET" \
        -v "${ROOT_DIR}/scripts:/scripts:ro" \
        -v "${WORK_DIR}:/out" \
        -e BASE_URL="http://api:8080" \
        -e LOGIN_EMAIL="${DEALER_EMAIL}" \
        -e LOGIN_PASSWORD="${PASSWORD}" \
        -e DEALER_ID="${DEALER_ID}" \
        -e SEEDED_LOTS_COUNT="${SEEDED_LOTS_COUNT}" \
        -e SUMMARY_OUT="/out/k6-summary.json" \
        grafana/k6:latest run /scripts/load_zero_downtime.js >/dev/null
fi

sleep 4
assert_k6_alive
echo "[verify] k6 live load confirmed running."

echo "=== Step 4: Phase 1 (Expand) - Apply V7 online without restarting API ==="
docker compose run --rm --no-deps -e SPRING_FLYWAY_TARGET=7 api --migrate-only
assert_k6_alive

v7_unvalidated="$(psql_app <<'SQL' | tr -d '[:space:]'
SELECT count(*) FROM pg_constraint
WHERE conrelid = 'lots'::regclass
  AND conname IN ('chk_lots_starting_amount_pos', 'chk_lots_currency_code')
  AND convalidated = false;
SQL
)"
echo "[verify] V7 NOT VALID constraint count: ${v7_unvalidated}"
[[ "$v7_unvalidated" == "2" ]] || { echo "Expected 2 unvalidated constraints after V7" >&2; exit 1; }

echo "=== Step 5: Phase 2 (Dual Write) - Switch API runtime phase to DUAL_WRITE ==="
switch_phase "$ADMIN_TOKEN" "DUAL_WRITE"
assert_k6_alive

# Smoke-test new currency payload (EUR) in DUAL_WRITE
eur_resp="$(curl -fsS -X POST "${API_URL}/lots" \
    -H "Authorization: Bearer ${DEALER_TOKEN}" \
    -H "Content-Type: application/json" \
    -d "{\"seller_dealer_id\":\"${DEALER_ID}\",\"title\":\"DualWrite EUR Smoke\",\"starting_amount_cents\":25000,\"currency_code\":\"EUR\",\"close_time\":\"2027-06-01T00:00:00Z\"}")"
echo "$eur_resp" | grep -q '"currency_code":"EUR"'
echo "[verify] DUAL_WRITE EUR smoke test passed."

echo "=== Step 6: Phase 2b - Chunked backfill (5,000 rows/tx, FOR UPDATE SKIP LOCKED, 25ms pause) ==="
USE_DOCKER_PSQL=1 "${ROOT_DIR}/scripts/backfill_lots_money.sh"
assert_k6_alive

null_remaining="$(psql_app <<'SQL' | tr -d '[:space:]'
SELECT count(*) FROM lots WHERE starting_amount_cents IS NULL OR currency_code IS NULL;
SQL
)"
echo "[verify] Remaining NULL rows after backfill: ${null_remaining}"
[[ "$null_remaining" == "0" ]] || { echo "Expected 0 NULL rows after backfill, got ${null_remaining}" >&2; exit 1; }

echo "=== Step 7: Phase 3 (Validate) - Apply V8 online without restarting API ==="
docker compose run --rm --no-deps -e SPRING_FLYWAY_TARGET=8 api --migrate-only
assert_k6_alive

v8_validated="$(psql_app <<'SQL' | tr -d '[:space:]'
SELECT count(*) FROM pg_constraint
WHERE conrelid = 'lots'::regclass
  AND conname IN ('chk_lots_starting_amount_pos', 'chk_lots_currency_code', 'chk_lots_starting_amount_not_null', 'chk_lots_currency_not_null')
  AND convalidated = true;
SQL
)"
echo "[verify] V8 validated constraint count: ${v8_validated}"
[[ "$v8_validated" == "4" ]] || { echo "Expected 4 validated constraints after V8, got ${v8_validated}" >&2; exit 1; }

echo "=== Step 8: Phase 4a (Cutover) - Switch API runtime phase to NEW_ONLY ==="
switch_phase "$ADMIN_TOKEN" "NEW_ONLY"
assert_k6_alive

cad_resp="$(curl -fsS -X POST "${API_URL}/lots" \
    -H "Authorization: Bearer ${DEALER_TOKEN}" \
    -H "Content-Type: application/json" \
    -d "{\"seller_dealer_id\":\"${DEALER_ID}\",\"title\":\"NewOnly CAD Smoke\",\"starting_amount_cents\":35000,\"currency_code\":\"CAD\",\"close_time\":\"2027-06-01T00:00:00Z\"}")"
echo "$cad_resp" | grep -q '"currency_code":"CAD"'
echo "[verify] NEW_ONLY CAD smoke test passed."

echo "=== Step 9: Phase 4b (Contract) - Apply V9 online (drop helper constraints & starting_price_cents) ==="
docker compose run --rm --no-deps -e SPRING_FLYWAY_TARGET=9 api --migrate-only
assert_k6_alive

legacy_col_exists="$(psql_app <<'SQL' | tr -d '[:space:]'
SELECT count(*) FROM information_schema.columns
WHERE table_schema = 'public' AND table_name = 'lots' AND column_name = 'starting_price_cents';
SQL
)"
[[ "$legacy_col_exists" == "0" ]] || { echo "starting_price_cents still exists after V9!" >&2; exit 1; }

echo "[verify] Letting k6 sustain traffic post-V9 for 3s..."
sleep 3
assert_k6_alive

echo "=== Step 10: Gracefully stop k6 and verify http_req_failed == 0 ==="
k6_exit=0
if (( K6_USING_DOCKER == 1 )); then
    docker kill --signal=SIGINT "$K6_CONTAINER_NAME" >/dev/null
    k6_exit="$(docker wait "$K6_CONTAINER_NAME")"
    docker logs "$K6_CONTAINER_NAME"
else
    kill -INT "$K6_PID"
    wait "$K6_PID" || k6_exit=$?
    cat "$K6_LOG"
fi

if [[ ! -f "$SUMMARY_FILE" ]]; then
    echo "[verify] ERROR: k6 summary JSON was not produced at ${SUMMARY_FILE}" >&2
    exit 1
fi

python3 - "$SUMMARY_FILE" <<'PY'
import json, sys

with open(sys.argv[1]) as f:
    summary = json.load(f)

print("[verify] k6 JSON summary:", json.dumps(summary))
total = summary.get("total_requests", 0)
failed = summary.get("failed_requests", -1)
checks_failed = summary.get("checks_failed", -1)

if total <= 0:
    sys.stderr.write("ERROR: expected total_requests > 0\n")
    sys.exit(1)
if failed > 0:
    sys.stderr.write(f"ERROR: http_req_failed > 0 ({failed} failed out of {total})\n")
    sys.exit(1)
if checks_failed > 0:
    sys.stderr.write(f"ERROR: k6 checks failed ({checks_failed})\n")
    sys.exit(1)
print(f"[verify] SUCCESS: {total} HTTP requests across all 4 migration phases with 0 failures.")
PY

if [[ "${k6_exit:-0}" != "0" && "${k6_exit:-0}" != "105" ]]; then
    # k6 exits 0 on natural completion or 105 when stopped via SIGINT (ExternalAbort); 99 indicates threshold failure
    echo "[verify] ERROR: k6 exited with status ${k6_exit}" >&2
    exit 1
fi

echo "=== Zero-downtime Expand-and-Contract migration verification PASSED ==="
