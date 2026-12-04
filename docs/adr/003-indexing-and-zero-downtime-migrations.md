# ADR-003: Query Indexing, Batched Lookups, and Zero-Downtime Schema Migrations

- **Status:** Accepted
- **Date:** 2026-12-04
- **Author:** Nagami2 (hkatakam2)
- **Related:**
  - [ADR-001: Core Schema Design and Clock Discipline](001-core-schema-and-clock.md)
  - [ADR-002: Authentication, RBAC Authorization, and PostgreSQL Row-Level Security](002-authz-jwt-and-rls.md)
  - [V5__lab3_inventory_warehouse.sql](../../api/src/main/resources/db/migration/V5__lab3_inventory_warehouse.sql)
  - [V6__add_composite_indexes.sql](../../api/src/main/resources/db/migration/V6__add_composite_indexes.sql) & [V6.conf](../../api/src/main/resources/db/migration/V6__add_composite_indexes.sql.conf)
  - [V7__expand_lots_money_columns.sql](../../api/src/main/resources/db/migration/V7__expand_lots_money_columns.sql)
  - [V8__validate_lots_money_columns.sql](../../api/src/main/resources/db/migration/V8__validate_lots_money_columns.sql) & [V8.conf](../../api/src/main/resources/db/migration/V8__validate_lots_money_columns.sql.conf)
  - [V9__contract_drop_legacy_starting_price.sql](../../api/src/main/resources/db/migration/V9__contract_drop_legacy_starting_price.sql)
  - [AvailabilityService.java](../../api/src/main/java/com/flashdrop/api/service/AvailabilityService.java)
  - [AvailabilityRepository.java](../../api/src/main/java/com/flashdrop/api/repository/AvailabilityRepository.java)
  - [BidRepository.java](../../api/src/main/java/com/flashdrop/api/repository/BidRepository.java)
  - [LotRepository.java](../../api/src/main/java/com/flashdrop/api/repository/LotRepository.java)
  - [LotsMoneyPhase.java](../../api/src/main/java/com/flashdrop/api/config/LotsMoneyPhase.java)
  - [AdminMigrationController.java](../../api/src/main/java/com/flashdrop/api/controller/AdminMigrationController.java)
  - [FlashDropApiApplication.java](../../api/src/main/java/com/flashdrop/api/FlashDropApiApplication.java)
  - [backfill_lots_money.sh](../../scripts/backfill_lots_money.sh) & [verify_zero_downtime_migration.sh](../../scripts/verify_zero_downtime_migration.sh)
  - [Lab 3 Post-Optimization Capture](../benchmarks/lab-3-after.txt) & [Lab 3 Benchmark Report](../benchmarks/lab-3-report.md)

## Context

Lab 3 addresses two production-readiness pressures at `1M+` row scale (`1,000,000` `inventory_items`, `1,000` `lots`, `1,000,000` `bids` seeded via `scripts/seed_1m.sql`):
1. **Hot-path query latency under load:** Cart availability checks (`POST /availability`, up to 25 SKUs per warehouse) and auction bid leaderboards (`GET /lots/{id}/bids?limit=20`) must remain sub-millisecond in PostgreSQL without N+1 round-trips, sequential scans, heap fetches, or in-memory top-N sorts.
2. **Online schema evolution:** Splitting `lots.starting_price_cents` into `starting_amount_cents` + `currency_code` (supporting `USD`, `CAD`, `EUR`) must complete with zero failed HTTP requests while live read/write traffic runs continuously and without restarting the API process—eliminating the `SHARE` write locks of blocking `CREATE INDEX` builds and the `ACCESS EXCLUSIVE` lock-queue pileups of maintenance-window `ALTER TABLE` statements.

After applying `V6` and batched lookups on the `1M+`-row dataset ([lab-3-after.txt](../benchmarks/lab-3-after.txt)), `POST /availability` executes as an `Index Only Scan` with `Heap Fetches: 0` in `0.043 ms` (`Buffers: shared hit=4`), `GET /lots/{id}/bids` executes via `Index Scan` without sorting in `0.173 ms`, and `20`-VU k6 load sustains `9,581.19 req/s` with `p50=1.43ms`, `p95=4.15ms`, `p99=8.07ms`, and `0.00%` HTTP errors.

## Decisions

### 1. Batched `ANY(...)` + Covering Composite Index (vs. Per-SKU Caching / ORM Batching)

- **Batched SQL array lookup:** `AvailabilityService.checkAvailability` deduplicates up to 25 requested items (`@Size(min = 1, max = 25)`) into UUID and SKU-code sets, calls `AvailabilityRepository.findAvailableQuantitiesByWarehouseAndSkuIds` (`WHERE warehouse_id = :warehouseId AND sku_id = ANY(:skuIds)`) / `...AndSkuCodes` via JDBC `createArrayOf`, and reassembles responses in original request order (defaulting missing/wrong-warehouse SKUs to `available_qty = 0, in_stock = false`).
- **Covering composite index:** `V6__add_composite_indexes.sql` creates `idx_inventory_wh_sku_avail ON inventory_items (warehouse_id, sku_id) INCLUDE (available_qty)`, enabling PostgreSQL `Index Only Scan` without heap lookups when the visibility map is clean.
- **Bid leaderboard composite index:** `V6` creates `idx_bids_lot_amount_created ON bids (lot_id, amount_cents DESC, created_at ASC)` matching `BidRepository.findTopBidsByLotId` (`ORDER BY amount_cents DESC, created_at ASC LIMIT :limit`).

**Reasoning:**
- Consolidating up to 25 SKUs into a single `WHERE warehouse_id = :warehouseId AND sku_id = ANY(:skuIds)` query eliminates up to 24 extra database round-trips per `POST /availability` call and keeps a fixed, prepared-statement-friendly SQL shape regardless of cart size (`1`–`25` items).
- Adding `INCLUDE (available_qty)` on `(warehouse_id, sku_id)` satisfies the entire `SELECT sku_id, available_qty` projection directly from the B-tree leaf pages (`Index Only Scan`, `Heap Fetches: 0`, `Buffers: shared hit=4`, `0.043 ms` in `lab-3-after.txt` and `0.077 ms` in `make lab-3`), while `idx_bids_lot_amount_created` provides pre-sorted `(amount_cents DESC, created_at ASC)` order per `lot_id` so `LIMIT 20` stops after reading 20 index entries (`0.173 ms` in `lab-3-after.txt`, `0.142 ms` in `make lab-3`).
- Direct PostgreSQL reads preserve strict transactional consistency with reservation decrements (`available_qty`), avoiding Redis cache invalidation races, stale stock reads during flash drops, and cache-miss stampedes; explicit JDBC `createArrayOf` avoids pulling in JPA/Hibernate (rejected in ADR-001) or churning PostgreSQL's plan cache across variable-length `IN (?, ?, ...)` lists.

### 2. `CREATE INDEX CONCURRENTLY` + Non-Transactional Flyway (vs. Blocking Index Builds)

- **Concurrent index creation:** `V6__add_composite_indexes.sql` uses `CREATE INDEX CONCURRENTLY IF NOT EXISTS` for both `idx_inventory_wh_sku_avail` and `idx_bids_lot_amount_created`.
- **Non-transactional Flyway execution:** Paired with `V6__add_composite_indexes.sql.conf` (`executeInTransaction=false`) and `spring.flyway.postgresql.transactional-lock=false` (in `application.yml` and `FlashDropApiApplication --migrate-only`), because PostgreSQL rejects `CREATE INDEX CONCURRENTLY` inside a transaction block.
- **Validity verification:** Both `make lab-3` and `QueryPerformanceIntegrationTest` check `pg_index.indisvalid = true` and query plans.

**Reasoning:**
- A standard `CREATE INDEX` acquires a `SHARE` lock on the target table, blocking all concurrent `INSERT`, `UPDATE`, and `DELETE` operations on `inventory_items` and `bids` until the index build finishes. `CREATE INDEX CONCURRENTLY` acquires `SHARE UPDATE EXCLUSIVE` across two non-blocking table scans so live reservations, inventory updates, and bids continue without write stalls.
- PostgreSQL raises SQLState `25001` (`CREATE INDEX CONCURRENTLY cannot run inside a transaction block`) unless Flyway executes `V6` outside a transaction (`V6__add_composite_indexes.sql.conf` with `executeInTransaction=false`) and disables PostgreSQL's transactional advisory lock wrapper (`spring.flyway.postgresql.transactional-lock=false`). `IF NOT EXISTS` also keeps `V6` idempotent when `V1` has already created `idx_bids_lot_amount_created` on fresh installs.

### 3. 4-Phase Expand-and-Contract + `NOT VALID` + `lock_timeout` (vs. Maintenance-Window `ALTER TABLE`)

- **Phase 1 — Expand (`V7__expand_lots_money_columns.sql`):** Adds nullable `starting_amount_cents BIGINT` and `currency_code CHAR(3)` plus `CHECK (starting_amount_cents > 0) NOT VALID` and `CHECK (currency_code IN ('USD', 'CAD', 'EUR')) NOT VALID`, with `SET lock_timeout = '2s'` before every DDL statement.
- **Phase 2 — Dual-Write & Chunked Backfill:** `LotsMoneyPhaseState` transitions dynamically from `LEGACY` -> `DUAL_WRITE` via `POST /admin/migration/lots-money-phase` (ADMIN-only, zero restart). `scripts/backfill_lots_money.sh` backfills legacy rows in `5,000`-row transactions (`ORDER BY id LIMIT 5000 FOR UPDATE SKIP LOCKED`, `25ms` pause).
- **Phase 3 — Validate (`V8__validate_lots_money_columns.sql` + `V8.conf`):** Runs non-transactionally (`executeInTransaction=false`, `SET lock_timeout = '2s'`) to `VALIDATE CONSTRAINT` online (`SHARE UPDATE EXCLUSIVE`), adds and validates `NOT NULL` check constraints, promotes `starting_amount_cents` and `currency_code` to `SET NOT NULL`, and drops `NOT NULL` on `starting_price_cents`.
- **Phase 4 — Cutover & Contract (`V9__contract_drop_legacy_starting_price.sql`):** Runtime phase switches to `NEW_ONLY`, then `V9` drops the helper `NOT NULL` check constraints and drops `starting_price_cents` (`SET lock_timeout = '2s'`). Online Flyway steps run via `FlashDropApiApplication --migrate-only` (`docker compose run --rm --no-deps -e SPRING_FLYWAY_TARGET=... api --migrate-only`).

**Reasoning:**
- Even a brief DDL `ACCESS EXCLUSIVE` lock request in a maintenance-window `ALTER TABLE` queues behind any active reader/writer and then blocks every subsequent request in the lock queue, causing cascading HTTP timeouts. Guarding every DDL statement in `V7`–`V9` with `SET lock_timeout = '2s'` guarantees Flyway aborts cleanly rather than wedging live traffic if a lock cannot be acquired immediately.
- Adding `CHECK (...) NOT VALID` constraints in `V7` takes only a brief metadata lock while immediately enforcing invariants for all new inserts/updates; running `VALIDATE CONSTRAINT` in `V8` under `executeInTransaction=false` downgrades the table scan lock to `SHARE UPDATE EXCLUSIVE` so reads and writes stay online, and PostgreSQL 12+ promotes `SET NOT NULL` without a full table scan once the validated `IS NOT NULL` check constraints exist.
- Runtime `LotsMoneyPhase` switching (`LEGACY -> DUAL_WRITE -> NEW_ONLY`) paired with `COALESCE` reads in `LotRepository` and chunked `5,000`-row `FOR UPDATE SKIP LOCKED` backfill (`25ms` throttle) eliminates dropped writes and row-lock contention across `50,000+` rows without requiring an API restart or maintenance window.

## Alternatives Considered

- **Batched `ANY(...)` + covering index vs. per-SKU caching / ORM batching:**
  - *Per-SKU Redis caching* adds cache-invalidation complexity whenever reservations lock/release stock, risks oversell/undersell skew under concurrency, and incurs network overhead on cache misses. *ORM batching* (`@BatchSize` / JPA) violates ADR-001's zero-ORM boundary and hides SQL plans. Single-query `ANY(...)` + covering index gives deterministic sub-millisecond reads with zero staleness.
- **`CREATE INDEX CONCURRENTLY` + non-transactional Flyway vs. blocking index builds:**
  - *Blocking `CREATE INDEX`* is simpler (one pass, runs inside standard Flyway transactions) but halts all writes on `inventory_items` and `bids` for the duration of the build. `CONCURRENTLY` trades two table scans and an extra `indisvalid` check for zero write downtime.
- **4-phase Expand-and-Contract + `NOT VALID` + `lock_timeout` vs. maintenance-window `ALTER TABLE`:**
  - *Maintenance-window `ALTER TABLE`* avoids dual-write code paths and temporary `LotsMoneyPhase` state, but requires scheduled downtime and risks long lock waits if applied online. Expand-and-Contract trades temporary phase branching (`V7`–`V9`, `LotRepository`) for zero-downtime live schema evolution.

## Consequences

### Positive
- `POST /availability` executes in `1` SQL query per request using `Index Only Scan` on `idx_inventory_wh_sku_avail` with `Heap Fetches: 0` (`0.043 ms` execution in `lab-3-after.txt`, `0.077 ms` in `make lab-3`).
- `GET /lots/{id}/bids` eliminates top-N sorting via `Index Scan` on `idx_bids_lot_amount_created` (`0.173 ms` in `lab-3-after.txt`, `0.142 ms` in `make lab-3`).
- `20`-VU k6 load sustains `9,581.19 req/s` with `p50=1.43ms`, `p95=4.15ms`, `p99=8.07ms`, and `0.00%` error rate ([lab-3-after.txt](../benchmarks/lab-3-after.txt)).
- Live `V6 -> V7 -> DUAL_WRITE -> backfill -> V8 -> NEW_ONLY -> V9` migration completes with `0` failed requests and `0` failed checks under continuous k6 traffic.

### Negative / Trade-offs
- Maintaining `idx_inventory_wh_sku_avail` and `idx_bids_lot_amount_created` adds B-tree write amplification on `INSERT`/`UPDATE` to `inventory_items` and `bids`.
- Non-transactional migrations (`V6`, `V8`) do not auto-roll back as a single atomic unit if a middle statement fails, requiring idempotent SQL (`IF NOT EXISTS`) and explicit state inspection before re-running.
- Expand-and-Contract introduces temporary dual-schema code (`LotsMoneyPhase`, `LotRepository` switch branches, `AdminMigrationController`) that must be cleaned up after `V9` stabilizes in production.

### Risks & Mitigations
- **Risk:** `CREATE INDEX CONCURRENTLY` fails mid-build and leaves an `INVALID` index (`pg_index.indisvalid = false`).
  - **Mitigation:** `make lab-3` and `QueryPerformanceIntegrationTest` verify `indisvalid = true` and planner usage; recovery is `DROP INDEX CONCURRENTLY IF EXISTS <idx>` followed by re-running the concurrent build.
- **Risk:** `Index Only Scan` degrades to heap fetches if autovacuum lags behind heavy updates on `inventory_items`.
  - **Mitigation:** `scripts/seed_1m.sql` and `QueryPerformanceIntegrationTest` run `VACUUM ANALYZE` to refresh the visibility map, and `make lab-3` explicitly asserts `Heap Fetches: 0`.
- **Risk:** DDL `lock_timeout = '2s'` aborts if a long-running transaction holds a conflicting lock on `lots`, or runtime `LOTS_MONEY_PHASE` is out of sync with schema version.
  - **Mitigation:** Aborted DDL leaves the schema intact for safe retry; `scripts/verify_zero_downtime_migration.sh` and `ZeroDowntimeLotsMoneyMigrationTest` enforce the strict ordering (`V7` expand -> `DUAL_WRITE` -> chunked backfill -> `V8` validate -> `NEW_ONLY` -> `V9` contract).

## Verification

- **Unit & Batching Tests:** `AvailabilityServiceBatchingTest` verifies deduplication, single-query batching, missing/duplicate SKU handling, and request order preservation.
- **Baseline & Profiling Integration Tests:** `Lab3BaselineIntegrationTest` and `QueryPerformanceIntegrationTest` (Testcontainers `postgres:18-alpine` + `redis:7-alpine`) verify `EXPLAIN (FORMAT JSON)` plans as `app_runtime` (confirming `Index Only Scan using idx_inventory_wh_sku_avail` and `Index Scan using idx_bids_lot_amount_created` with zero `Seq Scan` or `Sort`), 25-SKU edge cases, 26-SKU `400` validation, and final V9 schema CRUD.
- **Zero-Downtime Migration Tests:** `ZeroDowntimeLotsMoneyMigrationTest` verifies `V7`/`V8`/`V9` SQL rules (`lock_timeout`, `NOT VALID`, `executeInTransaction=false`) and transitions through `V6 -> V7 -> DUAL_WRITE -> backfill -> V8 -> NEW_ONLY -> V9`.
- **End-to-End Automation:** `scripts/verify_zero_downtime_migration.sh`, `make lab-3`, and `.github/workflows/ci.yml` (`api-test` + `compose-validate`).
- **Benchmark Results:**
  - `docs/benchmarks/lab-3-after.txt` (1M+ seeded rows, `scripts/load_lab3_baseline.js`, 20 VUs, 30s): `289,043` requests at `9,581.19 req/s` with `0.00%` errors; `http_req_duration` `p50=1.43ms`, `p95=4.15ms`, `p99=8.07ms` (`POST /availability` `p50=1.47ms`, `p95=4.24ms`, `p99=8.46ms`; `GET /lots/{id}/bids` `p50=1.38ms`, `p95=4.06ms`, `p99=7.68ms`).
  - `make lab-3` end-to-end verification: `209` live k6 requests (`15.08 req/s`) across all 4 Expand-and-Contract phases with `0` failed requests and `0` failed checks; `Valid Lab 3 indexes: 2/2`; `EXPLAIN (ANALYZE, BUFFERS)` confirmed `Index Scan using idx_bids_lot_amount_created` (`0.142 ms`) and `Index Only Scan using idx_inventory_wh_sku_avail` (`Heap Fetches: 0`, `0.077 ms`); `176/176` Maven tests passed (`0` failures, `0` errors, `0` skipped).
