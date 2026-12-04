# ADR-001: Core Schema Design and Clock Discipline

- **Status:** Accepted
- **Date:** 2026-12-03
- **Author:** Nagami2 (hkatakam2)
- **Related:**
  - [ADR-0001: Monorepo Layout and Core Stack Foundation](0001-monorepo-and-stack-foundation.md)
  - [V1__init_core_schema.sql](../../api/src/main/resources/db/migration/V1__init_core_schema.sql)
  - [ClockConfig.java](../../api/src/main/java/com/flashdrop/api/config/ClockConfig.java)

## Context

The Flash-Drop & Live-Auction platform coordinates high-contention inventory drops, time-bounded auction lots, and idempotent dealer operations in PostgreSQL without ORM indirection. Under concurrent traffic and client retries, subtle bugs typically arise in three places:

1. **Invariant drift** between application validation and persisted rows (e.g., negative available stock, `available_qty > total_qty`, or partially updated high-bid state).
2. **Monetary precision loss** when currencies are stored in floating-point types or inconsistent decimal scales.
3. **Time ambiguity** when `NOW()` inside PostgreSQL diverges from JVM wall clocks, or when tests rely on `System.currentTimeMillis()` / `Instant.now()` and `Thread.sleep(...)` to verify expiration and close-time cutoffs.

To establish a predictable foundation before implementing high-contention reservation and bidding workflows, Lab 1 locks down the core relational schema, database-enforced invariants, and an application-owned UTC `Clock` contract.

## Decisions

### 1. Core Six-Table Relational Schema & Operational Indexes

The initial Flyway migration (`V1__init_core_schema.sql`) defines six core tables:
- `dealers` (`id` UUID PK, unique `email`, `status`)
- `inventory_items` (`sku_id` UUID PK, unique `sku_code`, `unit_price_cents`, `total_qty`, `available_qty`, `status`, `version`)
- `lots` (`id` UUID PK, nullable `sku_id` FK, `starting_price_cents`, `min_increment_cents`, `current_high_bid_cents`, `highest_bidder_id`, `status`, `close_time`, `version`)
- `reservations` (`id` UUID PK, `dealer_id` FK, `idempotency_key`, `status`, `expires_at`)
- `reservation_items` (composite PK `(reservation_id, sku_id)`, `quantity`)
- `bids` (`id` UUID PK, `lot_id` FK, `dealer_id` FK, `amount_cents`, `idempotency_key`, `status`)

**Reasoning:**
- **Normalized separation of SKU inventory vs. auction lots:** `lots.sku_id` is nullable so standalone lots and SKU-backed flash-drop lots share the same core schema without forcing dummy inventory rows.
- **Composite primary key on `reservation_items` (`(reservation_id, sku_id)`):** Prevents duplicate SKU line items within a single reservation at the storage level while avoiding surrogate key bloat, with `ON DELETE CASCADE` from `reservations`.
- **Optimistic concurrency `version` columns (`inventory_items`, `lots`):** Reserved upfront so subsequent concurrency-control labs can perform atomic `WHERE version = :expected` updates without an intrusive schema rewrite.
- **Targeted partial & composite indexes:**
  - `idx_lots_open_close_time` on `lots (close_time) WHERE status = 'OPEN'` keeps auction-closing sweeper scans bounded to active lots rather than historical settled/cancelled rows.
  - `idx_reservations_active_expires_at` on `reservations (expires_at) WHERE status = 'ACTIVE'` similarly scopes expiration sweeps to active holds.
  - `idx_bids_lot_amount_created` on `bids (lot_id, amount_cents DESC, created_at ASC)` supports deterministic high-bid and tie-break ordering.
  - Partial unique indexes `uq_reservations_dealer_idempotency_key` and `uq_bids_dealer_idempotency_key` (`WHERE idempotency_key IS NOT NULL`) enforce per-dealer idempotency when a key is supplied without blocking requests that omit `idempotency_key`.

### 2. Monetary Values Stored as `BIGINT` Minor Units (`*_cents`)

All monetary columns (`unit_price_cents`, `starting_price_cents`, `min_increment_cents`, `current_high_bid_cents`, `amount_cents`) use `BIGINT` minor units (cents). Floating-point (`FLOAT`, `DOUBLE`, `REAL`) and arbitrary-precision (`NUMERIC`, `DECIMAL`) column types are disallowed.

**Reasoning:**
- Minor-unit `BIGINT` values guarantee exact integer arithmetic for price comparisons, minimum bid increment checks, and total calculations with zero IEEE-754 rounding issues.
- 64-bit integers are compact to store and index in PostgreSQL and map cleanly to Java `long` / `Long` and JSON integer fields without string-vs-number serialization ambiguity.
- Lab 1 assumes a single currency (USD cents); supporting multiple currencies later would pair each `*_cents` column with an explicit ISO-4217 currency code column rather than switching to floating point.

### 3. Database-Level `CHECK` and `UNIQUE` Constraints

Domain invariants and state enums are enforced directly in PostgreSQL via `CHECK` constraints (`chk_dealers_status`, `chk_inventory_items_status`, `chk_lots_status`, `chk_reservations_status`, `chk_bids_status`, non-negative `total_qty`/`available_qty`/`version`, `available_qty <= total_qty`, positive prices/bids/quantities, `current_high_bid_cents >= starting_price_cents`, and `chk_lots_high_bid_bidder_consistency`) alongside `UNIQUE` constraints and partial unique indexes.

**Reasoning:**
- API-layer Bean Validation (`@Positive`, `@Min`, `@AssertTrue`, `@Pattern`) catches malformed requests early, while SQL `CHECK` and `UNIQUE` constraints act as the final defense-in-depth boundary against service bugs, concurrent race conditions, or out-of-band SQL writes.
- Explicit constraint names allow `GlobalExceptionHandler` and operational logs to surface predictable SQLStates (`23505` -> `409 Conflict`, `23514` -> `400 Bad Request CHECK_VIOLATION`, `23503` -> `400 Bad Request FOREIGN_KEY_VIOLATION`) without leaking raw SQL errors or stack traces.

### 4. Application-Owned UTC `Clock` Discipline

All timestamp columns (`created_at`, `updated_at`, `close_time`, `expires_at`) are declared `TIMESTAMPTZ NOT NULL` with **no** database `DEFAULT` expressions (`NOW()`, `CURRENT_TIMESTAMP`, `clock_timestamp()`).

Time is owned by a single Spring-managed UTC `java.time.Clock` bean (`ClockConfig.clock()` returning `Clock.systemUTC()`), injected into services (`DealerService`, `InventoryService`, `LotService`) and Bean Validation (`@FutureClock` / `FutureClockValidator`). Direct wall-clock calls (`Instant.now()`, `LocalDateTime.now()`, `OffsetDateTime.now()`, `ZonedDateTime.now()`, `LocalDate.now()`, `System.currentTimeMillis()`) in `api/src/main/java` are forbidden and checked by `ClockDisciplineTest`. Integration tests override the bean with `MutableClock` via `TestClockConfig`.

**Reasoning:**
- Removing DB timestamp defaults prevents clock skew between the JVM and PostgreSQL and guarantees that `created_at`, `updated_at`, and `close_time` comparisons evaluate against the exact same `Instant`.
- Standard Jakarta `@Future` reads the JVM system clock rather than an injected `Clock`, which would make boundary tests nondeterministic; `@FutureClock` keeps validation synchronized with `Clock`.
- Using `MutableClock` in `FlashDropIntegrationContractTest` lets tests verify time-boundary transitions (such as a lot `close_time` moving from valid to expired) instantaneously without `Thread.sleep`.

## Alternatives Considered

- **Explicit JDBC (`JdbcClient`) + Flyway vs. JPA / Hibernate:** Rejected JPA/Hibernate (`FlashDropFoundationTest` enforces absence from the classpath) to avoid implicit query generation, dirty-checking surprises, and hidden lock escalation under flash-drop contention. Trade-off: repository SQL and null type bindings are written explicitly.
- **`BIGINT` minor units vs. `NUMERIC(19,4)` / `BigDecimal`:** Chose `BIGINT` cents for exactness, smaller row/index footprint, and simpler Java/JSON representation. `NUMERIC` is straightforward to adopt only if fractional sub-cent pricing is ever required.
- **Injected `java.time.Clock` vs. DB `DEFAULT NOW()` or static `.now()` calls:** Rejected DB defaults and static calls because they couple business rules to host wall clocks and force slow or flaky time-based tests. Trade-off: every `INSERT`/`UPDATE` must bind timestamps explicitly from `clock.instant()`.
- **`VARCHAR(32)` + `CHECK` constraints vs. PostgreSQL `ENUM` types:** Chose `VARCHAR` + named `CHECK` constraints so adding or retiring lifecycle statuses in future Flyway migrations avoids `ALTER TYPE ... ADD VALUE` transaction restrictions.

## Consequences

### Positive
- Invalid states (negative stock, duplicate dealer emails/SKU codes, mismatched high-bid/bidder fields) are blocked at both the HTTP boundary and PostgreSQL constraint layer.
- Every timestamp written to PostgreSQL is UTC and reproducible in tests via `MutableClock`.
- `CoreSchemaMigrationTest` and `ClockDisciplineTest` catch accidental regressions (`DEFAULT NOW()`, `FLOAT`/`NUMERIC`, or static `.now()` calls) in seconds during unit tests.

### Negative / Trade-offs
- Every repository `INSERT` and `UPDATE` must explicitly supply `created_at`/`updated_at` values and explicit SQL types for nullable parameters (e.g., `Types.OTHER` for nullable UUIDs in PostgreSQL).
- Evolving status enums requires dropping and recreating the corresponding `CHECK` constraint in a new Flyway migration.

### Risks & Mitigations
- **Risk:** A new service or validator introduces `Instant.now()` or Jakarta `@Future`, silently bypassing `Clock`.
  - **Mitigation:** `ClockDisciplineTest` scans all files under `api/src/main/java` on every build/CI run, and `FlashDropIntegrationContractTest` asserts time progression using `MutableClock`.
- **Risk:** Schema migration drifts from domain assumptions under future labs.
  - **Mitigation:** `CoreSchemaMigrationTest` asserts core table/column/constraint invariants and `FlashDropIntegrationContractTest` runs Flyway against a real `postgres:18-alpine` Testcontainer.

## Verification

- `CoreSchemaMigrationTest` verifies table definitions, `BIGINT` money columns, `TIMESTAMPTZ NOT NULL` columns without defaults, composite PK `(reservation_id, sku_id)`, and `CHECK` constraints in `V1__init_core_schema.sql`.
- `ClockDisciplineTest` fails if any file in `api/src/main/java` uses direct wall-clock calls or if `ClockConfig` is not UTC.
- `Lab1PostgresIntegrationTest` and `FlashDropIntegrationContractTest` verify HTTP -> Service -> `JdbcClient` -> PostgreSQL + Redis + Flyway + `MutableClock` end-to-end.
- `make lab-1` runs `docker compose down -v`, boots the stack cleanly with `docker compose up -d --build --wait`, validates `/health/live` and `/health/ready`, and runs all 27 tests cleanly.
