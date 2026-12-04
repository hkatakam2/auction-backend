# Lab 3 Benchmark Report: Query Optimization & Zero-Downtime Migrations

## Environment & Methodology

| Field | Value |
| --- | --- |
| **Date** | `<YYYY-MM-DD>` |
| **Host / Docker Specs** | `<CPU cores / RAM / Docker Desktop allocation>` |
| **Database Image** | `postgres:18-alpine` |
| **Dataset Scale (`scripts/seed_1m.sql`)** | `1,000,000` `inventory_items`, `1,000` `lots`, `1,000,000` `bids` |
| **Load Scripts** | `scripts/load_lab3_baseline.js`, `scripts/load_zero_downtime.js` |
| **Raw Captures** | [lab-3-after.txt](lab-3-after.txt), `<link-to-before-capture>` |

<!-- TODO: Briefly describe how you ran the Before baseline (pre-V6 / pre-batching) and After verification (post-V6 / batched ANY + covering index). -->

---

## 1. Before vs. After `EXPLAIN (ANALYZE, BUFFERS)` Comparison

### Query Plan & Buffer Metrics

| Endpoint / Query | Metric | Before (Baseline) | After (`V6` + Batching) | Delta |
| --- | --- | --- | --- | --- |
| **`POST /availability` (25-SKU cart)** | SQL round-trips per HTTP request | `<25>` | `<1>` | `<-24>` |
| **`POST /availability` (25-SKU cart)** | Plan node type | `<Seq Scan / Index Scan>` | `<Index Only Scan (idx_inventory_wh_sku_avail)>` | `<plan change>` |
| **`POST /availability` (25-SKU cart)** | Heap fetches | `<value>` | `<0>` | `<delta>` |
| **`POST /availability` (25-SKU cart)** | Shared buffers (`hit` / `read`) | `<hit=..., read=...>` | `<hit=..., read=...>` | `<delta>` |
| **`POST /availability` (25-SKU cart)** | Planning time (ms) | `<ms>` | `<ms>` | `<delta>` |
| **`POST /availability` (25-SKU cart)** | Execution time (ms) | `<ms>` | `<ms>` | `<delta>` |
| **`GET /lots/{id}/bids?limit=20`** | Plan node type | `<Seq Scan + Sort / ...>` | `<Index Scan (idx_bids_lot_amount_created)>` | `<plan change>` |
| **`GET /lots/{id}/bids?limit=20`** | Sort method / memory | `<top-N heapsort / external>` | `<none (index-ordered)>` | `<eliminated>` |
| **`GET /lots/{id}/bids?limit=20`** | Shared buffers (`hit` / `read`) | `<hit=..., read=...>` | `<hit=..., read=...>` | `<delta>` |
| **`GET /lots/{id}/bids?limit=20`** | Planning time (ms) | `<ms>` | `<ms>` | `<delta>` |
| **`GET /lots/{id}/bids?limit=20`** | Execution time (ms) | `<ms>` | `<ms>` | `<delta>` |

### Raw `EXPLAIN (ANALYZE, BUFFERS)` Captures

#### Before (Baseline)

```text
<!-- TODO: Paste your pre-optimization EXPLAIN (ANALYZE, BUFFERS) output for both queries -->
```

#### After (`V6__add_composite_indexes.sql` + `VACUUM ANALYZE`)

```text
<!-- TODO: Paste your post-optimization EXPLAIN (ANALYZE, BUFFERS) output and pg_index.indisvalid check (see docs/benchmarks/lab-3-after.txt or make lab-3 output) -->
```

### Analysis

<!-- TODO: Explain what drove the buffer and execution-time reductions (e.g., N+1 to single ANY(:skuIds) array query, covering INCLUDE (available_qty) enabling Heap Fetches: 0 after VACUUM ANALYZE, and key-ordered B-tree avoiding top-N sort on bids). -->

---

## 2. k6 P50 / P95 / P99 Latency & Throughput Deltas

Workload: [`scripts/load_lab3_baseline.js`](../../scripts/load_lab3_baseline.js) (`20` VUs, `30s`, alternating `POST /availability` 25-SKU cart and `GET /lots/{id}/bids?limit=20`).

| Metric / Endpoint | Before | After | Delta |
| --- | --- | --- | --- |
| **Total HTTP requests** | `<count>` | `<count>` | `<delta>` |
| **Request rate (`req/s`)** | `<req/s>` | `<req/s>` | `<+X% / +Y req/s>` |
| **HTTP error rate (`%`)** | `<0.00%>` | `<0.00%>` | `<delta>` |
| **`http_req_duration` (all) — P50** | `<ms>` | `<ms>` | `<delta>` |
| **`http_req_duration` (all) — P95** | `<ms>` | `<ms>` | `<delta>` |
| **`http_req_duration` (all) — P99** | `<ms>` | `<ms>` | `<delta>` |
| **`http_req_duration` (all) — Avg** | `<ms>` | `<ms>` | `<delta>` |
| **`POST /availability` — P50** | `<ms>` | `<ms>` | `<delta>` |
| **`POST /availability` — P95** | `<ms>` | `<ms>` | `<delta>` |
| **`POST /availability` — P99** | `<ms>` | `<ms>` | `<delta>` |
| **`POST /availability` — Avg** | `<ms>` | `<ms>` | `<delta>` |
| **`GET /lots/{id}/bids` — P50** | `<ms>` | `<ms>` | `<delta>` |
| **`GET /lots/{id}/bids` — P95** | `<ms>` | `<ms>` | `<delta>` |
| **`GET /lots/{id}/bids` — P99** | `<ms>` | `<ms>` | `<delta>` |
| **`GET /lots/{id}/bids` — Avg** | `<ms>` | `<ms>` | `<delta>` |

### Raw k6 Summaries

```text
<!-- TODO: Paste your Before and After k6 handleSummary stdout blocks -->
```

### Observations

<!-- TODO: Summarize tail-latency (P95/P99) improvements, saturation behavior under 20 VUs, and any remaining CPU/pool/serialization bottlenecks. -->

---

## 3. Live Zero-Downtime Expand-and-Contract k6 Error Summary

Verification script: [`scripts/verify_zero_downtime_migration.sh`](../../scripts/verify_zero_downtime_migration.sh) running [`scripts/load_zero_downtime.js`](../../scripts/load_zero_downtime.js) (`15` HTTP req/s: `POST /lots` + `GET /lots/{id}` across `50,000` seeded legacy lots) while transitioning live across all 4 Expand-and-Contract phases without restarting the API.

### Phase-by-Phase Execution Log

| Phase | Schema / Runtime Action | Lock / Timeout Guard | Duration | Failed Requests | Notes |
| --- | --- | --- | --- | --- | --- |
| **Phase 1: Expand** | Flyway `V7` (`ADD COLUMN`, `NOT VALID` checks) | `SET lock_timeout = '2s'` | `<s / ms>` | `<0>` | `<notes>` |
| **Phase 2: Dual-Write & Backfill** | `POST /admin/migration/lots-money-phase` -> `DUAL_WRITE`; `scripts/backfill_lots_money.sh` (`5,000` rows/tx) | `FOR UPDATE SKIP LOCKED`, `25ms` pause | `<s>` | `<0>` | `<total_updated=50000, remaining=0>` |
| **Phase 3: Validate** | Flyway `V8` (`VALIDATE CONSTRAINT`, `SET NOT NULL`, drop `NOT NULL` on legacy col) | `executeInTransaction=false`, `SET lock_timeout = '2s'` | `<s / ms>` | `<0>` | `<notes>` |
| **Phase 4: Cutover & Contract** | Phase -> `NEW_ONLY`; Flyway `V9` (`DROP CONSTRAINT` helpers, `DROP COLUMN starting_price_cents`) | `SET lock_timeout = '2s'` | `<s / ms>` | `<0>` | `<notes>` |

### Aggregate k6 Error & Latency Summary

| Metric | Value |
| --- | --- |
| **Total HTTP requests** | `<count>` |
| **Failed HTTP requests (`http_req_failed`)** | `<0>` |
| **HTTP error rate** | `<0.0000%>` |
| **Failed k6 checks (`checks_failed`)** | `<0>` |
| **Sustained request rate** | `<req/s>` |
| **Latency (all) — P50 / P95 / P99** | `<p50ms> / <p95ms> / <p99ms>` |

### Raw k6 Zero-Downtime Output

```text
<!-- TODO: Paste the stdout / JSON summary from scripts/verify_zero_downtime_migration.sh -->
```

### Reasoning

<!-- TODO: Document why zero requests failed during V7, DUAL_WRITE, chunked backfill, V8 constraint validation, NEW_ONLY cutover, and V9 contraction. -->

---

## 4. Key Takeaways & Follow-Ups

- `<!-- TODO: Key takeaway #1 (e.g., query batching + covering index impact) -->`
- `<!-- TODO: Key takeaway #2 (e.g., non-transactional Flyway + CONCURRENTLY / VALIDATE) -->`
- `<!-- TODO: Follow-up / next optimization candidate -->`
