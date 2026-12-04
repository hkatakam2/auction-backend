# AI Judgment & Engineering Review Log

This log records where AI-generated code, schema definitions, validation rules, or infrastructure configuration were reviewed, challenged, corrected, or rejected—along with the concrete bugs or failure modes observed and the guardrails added to prevent regressions.

## Observed AI Bugs & Corrections

| Date / Lab | Component / Area | AI Output | Observed Bug / Failure Mode | Fix & Reasoning | Preventive Guardrail |
| --- | --- | --- | --- | --- | --- |
| 2026-12-03 / Lab 1 | Docker Compose (`postgres:18-alpine`) | Mounted Postgres volume at `/var/lib/postgresql/data` | Postgres 18 official image changed its volume/data layout convention to `/var/lib/postgresql`; mounting `/var/lib/postgresql/data` causes data/init mismatches across restarts | Updated `docker-compose.yml` volume mount to `postgres_data:/var/lib/postgresql` and documented it in `ADR-0001` | `make lab-1` (`docker compose down -v` + `up -d --build --wait`) + `compose-validate` CI job |
| 2026-12-03 / Lab 1 | Validation / Clock (`CreateLotRequest`) | Used standard Jakarta `@Future` on `closeTime` | `@Future` queries the JVM system wall clock instead of the Spring-injected `Clock` bean, breaking deterministic `MutableClock` time-boundary tests | Replaced `@Future` with custom `@FutureClock` + `FutureClockValidator` wired to `Clock`, plus explicit `INVALID_CLOSE_TIME` mapping | `ClockDisciplineTest` + `FlashDropIntegrationContractTest` (`clockDeterminismLotCloseTimeTransitionsFromValidToInvalidWithoutSleep`) |
| 2026-12-03 / Lab 1 | Spring Boot 4 / Jackson 3 + Validation (`CreateInventoryRequest`, `GlobalExceptionHandler`) | Mixed Jackson 2 imports (`com.fasterxml.jackson.databind`) and exposed `isAvailableQtyWithinTotal()` without `@JsonIgnore` / field normalization | Spring Boot 4.2.0 uses Jackson 3 (`tools.jackson.databind.*`) while `@JsonIgnore` stays in `com.fasterxml.jackson.annotation`; without `@JsonIgnore` and field normalization, `@AssertTrue` leaks internal method name `availableQtyWithinTotal` in error envelopes | Used `tools.jackson.databind.*` in `JacksonConfig`/`GlobalExceptionHandler`, kept `@JsonIgnore` on `isAvailableQtyWithinTotal()`, and normalized `availableQtyWithinTotal` -> `available_qty` | `Lab1HttpContractTest` (`rejectsNegativeAvailableQtyAndExceedingTotalQty`, `rejectsUnknownJsonFieldWith400ProblemDetail`) |
| 2026-12-03 / Lab 1 | JDBC Persistence (`LotRepository`) | Bound nullable `UUID`, `Long`, and `String` params via untyped `.param("skuId", lot.skuId())` | PostgreSQL JDBC driver cannot infer SQL type for untyped `null` values in `JdbcClient` named parameters, failing when inserting unlinked lots (`sku_id = null`, `current_high_bid_cents = null`) | Passed explicit SQL types (`Types.OTHER` for `UUID`, `Types.BIGINT` for `Long`, `Types.VARCHAR` for `String`) on nullable parameters | `Lab1PostgresIntegrationTest` unlinked lot creation test + `FlashDropIntegrationContractTest` |

## Detailed Bug / Review Entries

### Entry 1: Jakarta `@Future` Silently Bypassing Injected `Clock`

- **Date / Context:** 2026-12-03 / Lab 1 (`CreateLotRequest`, `LotService`, `ClockConfig`)
- **What AI Generated:**
  Initial DTO validation used `@NotNull @Future Instant closeTime` on `CreateLotRequest`, while `LotService` also received an injected `java.time.Clock`.
- **Observed Bug or Subtle Risk:**
  Hibernate Validator's built-in `@Future` resolves `ClockProvider` from the JVM default clock unless explicitly customized. Even with a `MutableClock` bean registered as `@Primary` in `TestClockConfig`, requests with `close_time` pinned relative to `MutableClock` (e.g., `2026-12-01T12:05:00Z` when `MutableClock` is `2026-12-01T12:00:00Z` vs. real wall time `2026-12-03`) would fail validation inconsistently or pass when they should be rejected.
- **My Reasoning & Fix:**
  1. Created a dedicated `@FutureClock` constraint annotation and `FutureClockValidator` constructor-injected with Spring's `Clock` bean.
  2. Normalized `MethodArgumentNotValidException` handling in `GlobalExceptionHandler` so `@FutureClock` failures return HTTP `400` with `code: "INVALID_CLOSE_TIME"` and `details[0].field: "close_time"`, matching the service-level `DomainValidationException`.
- **Verification Added:**
  - `Lab1HttpContractTest.rejectsCloseTimeAtOrBeforeInjectedClockNow` verifies boundary equality (`close_time == clock.instant()`) and past timestamps against a fixed clock.
  - `FlashDropIntegrationContractTest.clockDeterminismLotCloseTimeTransitionsFromValidToInvalidWithoutSleep` creates a lot at `T0`, advances `MutableClock` by 6 minutes with zero `Thread.sleep`, and confirms the identical payload immediately flips from `201 Created` to `400 INVALID_CLOSE_TIME`.

### Entry 2: PostgreSQL 18 Volume Path & CI/Test Runner Gaps

- **Date / Context:** 2026-12-03 / Lab 1 (`docker-compose.yml`, `.github/workflows/ci.yml`, `Makefile`)
- **What AI Generated:**
  Early infrastructure drafts used standard Postgres `<18` volume conventions (`/var/lib/postgresql/data`), restricted CI triggers to `main` only on Java 21, and had `make lab-1` only check health probes without wiping volumes (`docker compose down -v`) or running the Maven test suite.
- **Observed Bug or Subtle Risk:**
  - `postgres:18-alpine` expects mounts at `/var/lib/postgresql`; mounting `/var/lib/postgresql/data` breaks container volume behavior on Postgres 18.
  - `make lab-1` against dirty volumes can pass falsely due to leftover schema/data from an earlier run and skip Testcontainers verification if `mvn test` is not invoked.
  - Restricting CI to `branches: [main]` skips validation on feature branches and non-`main` pushes.
- **My Reasoning & Fix:**
  1. Updated `docker-compose.yml` to mount `postgres_data:/var/lib/postgresql`.
  2. Updated `Makefile` `lab-1` to run `docker compose down -v`, `docker compose up -d --build --wait`, probe `/health/live` and `/health/ready` (`db`, `redis`, `status: UP`), and execute `$(MAKE) test`.
  3. Updated `.github/workflows/ci.yml` to run on all `push` and `pull_request` events with Java 25 (`temurin`), Maven dependency caching (`cache-dependency-path: api/pom.xml`), and the full `api` Testcontainers suite.
- **Verification Added:**
  - `make lab-1` clean end-to-end run passes all health checks and all 27 Maven tests.
  - `compose-validate` and `api-test` jobs in `.github/workflows/ci.yml` verify Compose config and the full Testcontainers suite automatically in GitHub Actions.

### Entry 3: Jackson 3 Package Split & Validation Error Envelope Leaks

- **Date / Context:** 2026-12-03 / Lab 1 (`JacksonConfig`, `CreateInventoryRequest`, `GlobalExceptionHandler`, `application.yml`)
- **What AI Generated:**
  In Spring Boot 4.2.0, Jackson databind moved to `tools.jackson.databind.*`, while core annotations (`@JsonIgnore`) remained under `com.fasterxml.jackson.annotation.*`. In addition, Spring's default error handling and `@AssertTrue` cross-field validation (`isAvailableQtyWithinTotal`) can leak Java method names (`availableQtyWithinTotal`), class names, or stack traces if unguarded.
- **Observed Bug or Subtle Risk:**
  - Mixing `com.fasterxml.jackson.databind` fails compilation or bypasses Spring Boot 4's `JsonMapperBuilderCustomizer`.
  - Returning raw `availableQtyWithinTotal` in `details[].field` exposes internal Java method naming instead of the snake_case JSON contract (`available_qty`), and missing `@JsonIgnore` risks treating the helper as a serialized property.
- **My Reasoning & Fix:**
  1. Configured `JsonMapperBuilderCustomizer` using `tools.jackson.databind.*` (`FAIL_ON_UNKNOWN_PROPERTIES` + `SNAKE_CASE`) and disabled stacktrace/exception/message fields in `application.yml`.
  2. Annotated `isAvailableQtyWithinTotal()` with `@JsonIgnore` and mapped `availableQtyWithinTotal` -> `available_qty` in `GlobalExceptionHandler.normalizeFieldName`.
  3. Standardized all error responses to RFC 9457 `ProblemDetail` (`application/problem+json`) with `code`, `message`, `details`, and `request_id` matching `X-Request-Id`.
- **Verification Added:**
  - `Lab1HttpContractTest` and `FlashDropIntegrationContractTest.assertErrorResponse` explicitly assert absence of `stackTrace`, `stack_trace`, `trace`, `exception`, `java.lang`, `org.springframework`, and `com.flashdrop.api.` across 400, 404, 409, and 500 responses.

## Design Decisions: Accepted vs. Modified vs. Rejected

- **Accepted as proposed:**
  - **Spring Boot 4.2.0 + `JdbcClient` + Flyway + Redis 7 + Actuator probes (`/health/live`, `/health/ready`):** Clean, explicit persistence with zero ORM magic and immediate container-readiness observability.
  - **Testcontainers (`postgres:18-alpine` + `redis:7-alpine`) in `FlashDropIntegrationContractTest`:** Tests real Flyway migrations, PostgreSQL SQLStates (`23505`, `23514`), Redis health, and HTTP serialization without requiring pre-started local services.
- **Modified before accepting:**
  - **Validation & Error Contract:** Tightened `GlobalExceptionHandler` to produce consistent `ProblemDetail` payloads with snake_case field normalization and `X-Request-Id` correlation instead of Spring's default error structure.
  - **CI Workflow & Makefile:** Expanded `ci.yml` from `main`-only Java 21 unit tests to all `push`/`pull_request` events on Java 25 with `api/pom.xml` cache key, and changed `make lab-1` to wipe volumes (`down -v`) and run `$(MAKE) test`.
- **Rejected:**
  - **JPA / Hibernate (`spring-boot-starter-data-jpa`):** Rejected to prevent implicit queries, N+1 loading, and opaque locking behavior; guarded by `FlashDropFoundationTest.jpaAndHibernateAreNotOnClasspath`.
  - **PostgreSQL `DEFAULT NOW()` / JVM `.now()` calls:** Rejected in favor of an injected UTC `Clock`; guarded by `CoreSchemaMigrationTest` and `ClockDisciplineTest`.

## Verification & Prompting Takeaways

- **Fastest bug-catching guardrails:**
  - Regex/AST-style architecture tests (`CoreSchemaMigrationTest`, `ClockDisciplineTest`, `FlashDropFoundationTest`) catch prohibited dependencies, wall-clock calls, and SQL default regressions in milliseconds without booting Docker.
  - Negative assertions in `FlashDropIntegrationContractTest.assertErrorResponse` immediately catch accidental exception/class-name leaks in error responses.
- **Effective prompting & review practices:**
  - Explicitly specifying failure-mode tests (duplicate key -> `409`, check violation -> `400`, unknown JSON property -> `400 UNKNOWN_FIELD`, clock boundary -> `400 INVALID_CLOSE_TIME`, unhandled exception -> `500` without stacktrace) prevented superficial happy-path-only implementations.
  - Requiring a single-command clean verification target (`make lab-1` starting from `docker compose down -v`) surfaced Compose volume and readiness assumptions immediately rather than masking them behind stale local state.

---

## Lab 2: Auth, RBAC & PostgreSQL RLS Review Log

### Observed AI Bugs & Corrections (Lab 2)

| Date / Lab | Component / Area | AI Output | Observed Bug / Failure Mode | Fix & Reasoning | Preventive Guardrail |
| --- | --- | --- | --- | --- | --- |
| 2026-12-03 / Lab 2 | Refresh Token Reuse (`AuthService.refresh`) | Used plain `@Transactional` while calling `revokeFamily(...)` before throwing `UnauthorizedException` | Spring's default `@Transactional` rolls back on `RuntimeException`, silently reverting `revokeFamily` whenever `401 REFRESH_TOKEN_REUSED` is thrown so compromised tokens stay active | Added `@Transactional(noRollbackFor = UnauthorizedException.class)` and `SELECT ... FOR UPDATE` (`findByTokenHashForUpdate`) so family revocation commits on reuse detection | `Lab2AuthAndRbacIntegrationTest.refreshTokenRotationReuseDetectionRevokesEntireFamilyWithoutRollback`, `AuthTokenLifecycleIntegrationTest` |
| 2026-12-03 / Lab 2 | JWT Clock & Filter Error Serialization (`JwtService`, `JacksonConfig`, `AuthRbacFilter`) | Default `JWT.require(...)` verification without `Clock` + filter-written `ProblemDetail` without Jackson mixin | `java-jwt` falls back to system wall clock instead of `MutableClock` during verification, and filter-level `JsonMapper` drops `ProblemDetail` properties without `ProblemDetailJacksonMixin` | Built `JWTVerifier` with `.acceptLeeway(0)` and `.build(clock)`, registered `ProblemDetailJacksonMixin` in `JacksonConfig`, and reused `ProblemDetailFactory` in `AuthRbacFilter` | `ClockDisciplineTest`, `AuthCryptoAndJwtTest`, `AuthTokenLifecycleIntegrationTest`, `AuthorizationMatrixIntegrationTest` |
| 2026-12-03 / Lab 2 | RBAC Path Matching & Ownership (`AuthRbacFilter`, `LotController`, `ReservationService`) | Coarse path prefix checks and trusting client-supplied `seller_dealer_id` / `dealer_id` | Unnormalized paths (`..`, `//`, trailing slash) or omitted/spoofed `seller_dealer_id` / `dealer_id` allow `DEALER` callers to bypass segment rules or attribute lots/reservations to another dealer | Added `normalizePath`, `hasUnsafePathSyntax`, `isSingleSegmentChild`, and explicit `DEALER` ownership checks in `LotController` and `ReservationService` | `AuthorizationMatrixIntegrationTest` (97 parameterized cases), `Lab2AuthAndRbacIntegrationTest` |
| 2026-12-03 / Lab 2 | PostgreSQL RLS & Pool Context (`V2`, `V4`, `TenantTransactionTemplate`, `DealerRepository`) | Enabled `FORCE ROW LEVEL SECURITY` on `dealers` alongside table-owner/unscoped login queries | Unauthenticated `/auth/login` cannot read `dealers` under fail-closed RLS, while table-owner connections bypass RLS and session-level `SET` leaks tenant GUCs across pooled Hikari connections | Separated `app` (Flyway) from `app_runtime` (`NOBYPASSRLS`, DML-only), added `SECURITY DEFINER` `auth_lookup_dealer_by_email(TEXT)`, and bound GUCs via `set_config(..., ?, true)` | `Lab2RoleSeparationAndAuthSchemaTest`, `RowLevelSecurityIntegrationTest`, `Lab2RlsTenantIsolationTest`, `ConnectionPoolIsolationIntegrationTest` |

### Detailed Bug / Review Entries (Lab 2)

#### Entry 1: Refresh Token Reuse Detection Rolling Back Family Revocation

- **Date / Context:** 2026-12-03 / Lab 2 (`AuthService.refresh`, `RefreshTokenRepository`)
- **What AI Generated:**
  Initial `AuthService.refresh(...)` used standard `@Transactional`, detected `existing.revokedAt() != null`, called `refreshTokenRepository.revokeFamily(existing.tokenFamilyId(), now)`, and immediately threw `UnauthorizedException("REFRESH_TOKEN_REUSED", ...)`.
- **Observed Bug or Subtle Risk:**
  Because `UnauthorizedException` is an unchecked `RuntimeException`, Spring's transaction interceptor marked the transaction for rollback as soon as the exception escaped `refresh(...)`. The `UPDATE refresh_tokens SET revoked_at = ...` statement executed inside the transaction was rolled back right before returning HTTP `401`, leaving the still-valid child refresh token (`rt3`) unrevoked for an attacker or compromised client to keep using.
- **My Reasoning & Fix:**
  1. Annotated `AuthService.refresh(...)` with `@Transactional(noRollbackFor = UnauthorizedException.class)` so security state changes (`revokeFamily`) commit even when the HTTP response is `401`.
  2. Paired this with `SELECT ... FOR UPDATE` in `RefreshTokenRepository.findByTokenHashForUpdate` so concurrent refresh requests serialize on the same token row and cannot race past rotation.
- **Verification Added:**
  - `Lab2AuthAndRbacIntegrationTest.refreshTokenRotationReuseDetectionRevokesEntireFamilyWithoutRollback` rotates `rt1 -> rt2 -> rt3`, replays `rt1`, asserts `401 REFRESH_TOKEN_REUSED`, queries PostgreSQL directly to confirm all 3 rows in `token_family_id` have `revoked_at IS NOT NULL`, and verifies `rt3` is rejected with `401`.
  - `AuthTokenLifecycleIntegrationTest.refreshRotationAndReplayRevokesEntireTokenFamily` independently verifies token family revocation and rotation linkage.

#### Entry 2: JWT `Clock` Binding & Filter-Level RFC 9457 `ProblemDetail` Serialization

- **Date / Context:** 2026-12-03 / Lab 2 (`JwtService`, `JacksonConfig`, `AuthRbacFilter`, `ProblemDetailFactory`)
- **What AI Generated:**
  Standard `java-jwt` verifier configuration uses `JWT.require(algorithm)...build()` (system wall clock) and `AuthRbacFilter` runs before `@RestControllerAdvice`, serializing `ProblemDetail` directly to the `HttpServletResponse` stream rather than going through Spring MVC's `HttpMessageConverter`.
- **Observed Bug or Subtle Risk:**
  - Without `.build(clock)` and `.acceptLeeway(0)`, `JWTVerifier` ignores Spring's injected `Clock` / `MutableClock`, making deterministic expiration tests either rely on `Thread.sleep` or pass falsely past `exp`.
  - Under Jackson 3 / Spring Boot 4, serializing `ProblemDetail` directly via `JsonMapper` without `ProblemDetailJacksonMixin` drops or misformats RFC 9457 fields (`properties` / `code` / `request_id`), breaking the Lab 1 error contract on `401`/`403` responses.
- **My Reasoning & Fix:**
  1. Built the verifier via `((JWTVerifier.BaseVerification) JWT.require(algorithm).acceptLeeway(0)...).build(clock)` and checked `exp.isAfter(now)` / `!iat.isAfter(now)` against `clock.instant()`.
  2. Registered `ProblemDetailJacksonMixin` in `JacksonConfig.strictJsonMapperCustomizer()` and extracted `ProblemDetailFactory` so both `AuthRbacFilter` and `GlobalExceptionHandler` emit identical `application/problem+json` envelopes with `code`, `message`, `details`, and `request_id`.
- **Verification Added:**
  - `AuthCryptoAndJwtTest` verifies deterministic boundary behavior at `14m59s` (valid), `15m00s` (`TOKEN_EXPIRED`), and `15m01s`, plus `alg=none` and tampered-signature rejection.
  - `Lab2AuthAndRbacIntegrationTest` and `AuthorizationMatrixIntegrationTest` assert `401`/`403` `ProblemDetail` structure, `code`, `details`, and matching `X-Request-Id` headers across every filter-rejected path.

#### Entry 3: PostgreSQL RLS Pre-Auth Lookup, `app_runtime` Role Separation, and Pool Bleed

- **Date / Context:** 2026-12-03 / Lab 2 (`V2__auth_and_refresh_tokens.sql`, `V4__enable_rls_policies.sql`, `TenantTransactionTemplate`, `DealerRepository`)
- **What AI Generated:**
  Early RLS designs either kept a single database user (`app`) for both Flyway and runtime queries, relied on direct `SELECT ... FROM dealers WHERE email = :email` during login, or risked using session-level `SET app.current_dealer_id = ...`.
- **Observed Bug or Subtle Risk:**
  - Connecting the app pool as table owner `app` silently bypasses RLS unless `FORCE ROW LEVEL SECURITY` and a `NOBYPASSRLS` role are enforced—and running as owner still permits accidental DDL/`TRUNCATE` or `flyway_schema_history` reads.
  - With `FORCE ROW LEVEL SECURITY` active on `dealers`, unauthenticated `/auth/login` has no tenant GUC and returns 0 rows.
  - Session-level `SET` leaks tenant identity across HikariCP connections on rollback or unhandled exceptions.
- **My Reasoning & Fix:**
  1. Created least-privilege `app_runtime` (`NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS`, DML-only grants, `flyway_schema_history` revoked) in `V2` while keeping Flyway on `app`.
  2. Enabled and forced RLS on `dealers`, `reservations`, and `reservation_items` in `V4`, and added minimal `SECURITY DEFINER` function `public.auth_lookup_dealer_by_email(TEXT)` (`OWNER TO app`, `SET search_path = public`, `EXECUTE` granted only to `app_runtime`) for active-dealer login lookup.
  3. Implemented `TenantTransactionTemplate` with parameterized `SELECT set_config('app.current_dealer_id', ?, true)` and `SELECT set_config('app.current_role', ?, true)` inside Spring transactions so commit or rollback clears context automatically.
- **Verification Added:**
  - `Lab2RoleSeparationAndAuthSchemaTest` confirms runtime `current_user = 'app_runtime'` and verifies SQLState `42501` on `CREATE TABLE`, `ALTER TABLE`, `DROP TABLE`, `TRUNCATE`, and `SELECT ... FROM flyway_schema_history`.
  - `RowLevelSecurityIntegrationTest` and `Lab2RlsTenantIsolationTest` verify missing-`WHERE` queries, cross-tenant `42501` rejections, fail-closed empty context, and `SUPPORT_READONLY` read-only enforcement.
  - `ConnectionPoolIsolationIntegrationTest` pins HikariCP to `maximum-pool-size=1` and asserts zero GUC bleed across committed and rolled-back transactions on the same `pg_backend_pid()`.

### Design Decisions: Accepted vs. Modified vs. Rejected (Lab 2)

- **Accepted as proposed:**
  - **15m HS256 access JWT + 7d SHA-256 hashed rotating refresh tokens (`refresh_tokens`):** Fast stateless request auth with bounded token exposure and family-based replay detection.
  - **Spring Boot `OncePerRequestFilter` (`AuthRbacFilter`) + `TenantTransactionTemplate`:** Explicit, transparent request authentication and transaction-scoped DB context without pulling in Spring Security's full filter-chain/session machinery.
- **Modified before accepting:**
  - **Transaction semantics on token reuse (`AuthService.refresh`):** Added `noRollbackFor = UnauthorizedException.class` and `FOR UPDATE` row locking so family revocation survives the `401` exception.
  - **Filter error formatting & path checks (`AuthRbacFilter`, `JacksonConfig`):** Unified on `ProblemDetailFactory` + `ProblemDetailJacksonMixin` and tightened path normalization (`..`, `//`, single-segment child checks).
  - **Lab 1 contract tests (`FlashDropIntegrationContractTest`, `Lab1HttpContractTest`, `Lab1PostgresIntegrationTest`):** Updated to authenticate domain calls while explicitly asserting `/health/live` and `/health/ready` remain public and preserving all clock-determinism tests.
- **Rejected:**
  - **Session-level `SET` / `RESET` for RLS GUCs:** Rejected in favor of transaction-local `set_config(..., true)` to prevent pool bleed on rollbacks.
  - **Application-only `WHERE dealer_id = ...` filtering or single owner DB user:** Rejected in favor of `app_runtime` (`NOBYPASSRLS`) + `ENABLE`/`FORCE ROW LEVEL SECURITY`.
  - **Raw `dealers` table `SELECT` policy for unauthenticated login:** Rejected in favor of narrow `SECURITY DEFINER` `auth_lookup_dealer_by_email(TEXT)` scoped to active accounts.

### Verification & Prompting Takeaways (Lab 2)

- **Fastest bug-catching guardrails:**
  - Single-connection pool isolation tests (`hikari.maximum-pool-size=1` checking `pg_backend_pid()`) immediately prove whether tenant GUCs leak across commits and rollbacks.
  - Parameterized `AuthorizationMatrixIntegrationTest` (97 actor x endpoint cases) catches subtle `401` vs. `403` vs. `404` and ownership-spoofing discrepancies across all roles in one run.
  - Running `SELECT id FROM reservations` without a `WHERE` clause in `RowLevelSecurityIntegrationTest` directly proves database-layer isolation rather than testing application mocks.
- **Effective prompting & review practices:**
  - Explicitly pairing happy-path auth with adversarial failure cases (replaying `rt1` after `rt2 -> rt3` rotation, advancing `MutableClock` by `14m59s` vs. `15m00s`, inserting for a sibling dealer, querying `flyway_schema_history` as `app_runtime`) prevented superficial security implementations.
  - Verifying `make lab-2` from `docker compose down -v` and running `mvn test` with all env vars unset ensured Flyway `app` vs. `app_runtime` bootstrapping and CI execution work with zero manual setup.


---

## Lab 3: Query Performance, Indexing & Zero-Downtime Migrations Review Log

### Observed AI Bugs & Corrections (Lab 3)

| Date / Lab | Component / Area | AI Output | Observed Bug / Failure Mode | Fix & Reasoning | Preventive Guardrail |
| --- | --- | --- | --- | --- | --- |
| 2026-12-04 / Lab 3 | Flyway & Concurrent DDL (`V6`, `V8`, `application.yml`, `FlashDropApiApplication`) | Placed `CREATE INDEX CONCURRENTLY` and multi-step `VALIDATE CONSTRAINT` in standard Flyway SQL scripts without `.sql.conf` or `transactional-lock` overrides | PostgreSQL rejects `CREATE INDEX CONCURRENTLY` inside a transaction block (SQLState `25001`), Flyway's default `postgresql.transactional.lock=true` wraps migrations in a transactional advisory lock, and `idx_bids_lot_amount_created` already existed in `V1` | Added `V6__add_composite_indexes.sql.conf` and `V8__validate_lots_money_columns.sql.conf` (`executeInTransaction=false`), set `spring.flyway.postgresql.transactional-lock: false` in `application.yml` and `--migrate-only`, used `IF NOT EXISTS`, and verified `pg_index.indisvalid = true` | `ZeroDowntimeLotsMoneyMigrationTest`, `QueryPerformanceIntegrationTest`, `make lab-3` |
| 2026-12-04 / Lab 3 | Batched Availability & Covering Index (`AvailabilityService`, `AvailabilityRepository`, `V6`) | Naive per-SKU loop / untyped `IN` binding and non-covering `(warehouse_id, sku_id)` index | Per-SKU lookups cause 25x N+1 round-trips; mixing UUID `sku_id` and string `sku_code` breaks PostgreSQL UUID array casts; omitting `INCLUDE (available_qty)` forces heap fetches; map lookups drop duplicate/missing item ordering | Deduplicated items into `LinkedHashSet<UUID>` and `LinkedHashSet<String>` (`AvailabilityService`), bound typed JDBC arrays (`createArrayOf`) with `ANY(...)`, reassembled responses in original order defaulting missing/wrong-warehouse SKUs to `0`/`false`, and created `idx_inventory_wh_sku_avail (warehouse_id, sku_id) INCLUDE (available_qty)` | `AvailabilityServiceBatchingTest`, `QueryPerformanceIntegrationTest`, `make lab-3` |
| 2026-12-04 / Lab 3 | Zero-Downtime Expand-and-Contract & Backfill (`V7`–`V9`, `LotRepository`, `CreateLotRequest`, `backfill_lots_money.sh`) | Unguarded `ALTER TABLE` / single-transaction `UPDATE`, un-trimmed `CHAR(3)` reads, and hard schema cutover | Unguarded `ALTER TABLE` queues behind active queries and blocks all traffic (`ACCESS EXCLUSIVE`); single-transaction backfills hold long row locks; `CHAR(3)` pads strings; hard schema cutover breaks live requests with `starting_price_cents` | Added `SET lock_timeout = '2s'` before every DDL in `V7`–`V9`, used `NOT VALID` + online `VALIDATE CONSTRAINT`, backfilled in `5,000`-row `FOR UPDATE SKIP LOCKED` chunks (`25ms` pause), trimmed `currency_code`, and implemented `LEGACY`/`DUAL_WRITE`/`NEW_ONLY` branching in `LotRepository` + `CreateLotRequest` | `ZeroDowntimeLotsMoneyMigrationTest`, `scripts/verify_zero_downtime_migration.sh` (`http_req_failed: rate==0`), `make lab-3` |

### Detailed Bug / Review Entries (Lab 3)

#### Entry 1: Flyway Transactional Locking Breaking `CREATE INDEX CONCURRENTLY` & Online `VALIDATE`

- **Date / Context:** 2026-12-04 / Lab 3 (`V6__add_composite_indexes.sql`, `V8__validate_lots_money_columns.sql`, `application.yml`, `FlashDropApiApplication`)
- **What AI Generated:**
  Initial concurrent index and constraint validation migrations used `CREATE INDEX CONCURRENTLY` (`V6`) and `VALIDATE CONSTRAINT` + `SET NOT NULL` (`V8`) as plain `.sql` files under Flyway's default PostgreSQL configuration.
- **Observed Bug or Subtle Risk:**
  - Flyway executes `.sql` migrations inside a single transaction by default and acquires a transactional advisory lock (`flyway.postgresql.transactional.lock=true`), causing PostgreSQL to fail `CREATE INDEX CONCURRENTLY` with SQLState `25001` (`cannot run inside a transaction block`).
  - Without `IF NOT EXISTS` on `idx_bids_lot_amount_created`, fresh databases that already applied `V1__init_core_schema.sql` fail on duplicate index creation; additionally, an interrupted `CONCURRENTLY` build can leave an `INVALID` index (`indisvalid = false`) unnoticed.
- **My Reasoning & Fix:**
  1. Added companion `.sql.conf` files (`V6__add_composite_indexes.sql.conf` and `V8__validate_lots_money_columns.sql.conf`) with `executeInTransaction=false`.
  2. Set `spring.flyway.postgresql.transactional-lock: false` in `application.yml` and passed `Map.of("flyway.postgresql.transactional.lock", "false")` in `FlashDropApiApplication.runMigrationsOnly()` (`--migrate-only`).
  3. Kept `CREATE INDEX CONCURRENTLY IF NOT EXISTS` in `V6` and asserted `pg_index.indisvalid = true` for both Lab 3 indexes in `make lab-3`.
- **Verification Added:**
  - `ZeroDowntimeLotsMoneyMigrationTest.migrationScriptsFollowLockTimeoutNotValidAndNonTransactionalRules` verifies `V8__validate_lots_money_columns.sql.conf` and `SET lock_timeout = '2s'`.
  - `make lab-3` checks `pg_index.indisvalid = true` (`Valid Lab 3 indexes: 2/2`) before running `EXPLAIN (ANALYZE, BUFFERS)`.

#### Entry 2: Batched Availability Type Splitting, Order Preservation, and Covering Index Heap Fetches

- **Date / Context:** 2026-12-04 / Lab 3 (`AvailabilityService`, `AvailabilityRepository`, `V6__add_composite_indexes.sql`, `scripts/seed_1m.sql`)
- **What AI Generated:**
  Early availability batching prototypes either queried one SKU per iteration (25 round-trips per `POST /availability`), passed mixed UUID/text identifiers into a single `uuid[]` parameter, or created a composite index on `(warehouse_id, sku_id)` without `INCLUDE (available_qty)`.
- **Observed Bug or Subtle Risk:**
  - Sending mixed UUIDs and string `sku_code` values (such as `"SKU-NONEXISTENT-999"`) to `createArrayOf("uuid", ...)` throws `IllegalArgumentException` / SQL type errors; conversely, returning a DB `Map` directly drops duplicate cart lines, wrong-warehouse items, or missing SKUs instead of preserving request order.
  - Without `INCLUDE (available_qty)` and a post-seed `VACUUM ANALYZE`, PostgreSQL falls back to an `Index Scan` with heap fetches on every matched SKU instead of a pure `Index Only Scan`.
- **My Reasoning & Fix:**
  1. Split incoming items in `AvailabilityService.checkAvailability` into deduplicated `LinkedHashSet<UUID>` and `LinkedHashSet<String>` sets, calling `AvailabilityRepository.findAvailableQuantitiesByWarehouseAndSkuIds` and `...AndSkuCodes` via JDBC `createArrayOf` with `ANY(...)`.
  2. Reconstructed the response list in original request order so duplicate SKUs, wrong-warehouse SKUs, and nonexistent SKUs deterministically return `available_qty = 0, in_stock = false` when absent from the matched warehouse map.
  3. Defined `idx_inventory_wh_sku_avail ON inventory_items (warehouse_id, sku_id) INCLUDE (available_qty)` in `V6` and included `VACUUM ANALYZE inventory_items, lots, bids;` in `scripts/seed_1m.sql` and `QueryPerformanceIntegrationTest`.
- **Verification Added:**
  - `AvailabilityServiceBatchingTest.checkAvailabilityBatches25UuidItemsIntoSingleRepositoryCallAndPreservesOrder` asserts `times(1)` repository invocation, deduplication (`25 -> 24` distinct UUIDs), and exact item-order fidelity.
  - `QueryPerformanceIntegrationTest` asserts `EXPLAIN (FORMAT JSON)` selects `Index Only Scan` on `idx_inventory_wh_sku_avail` with zero `Seq Scan`, and `make lab-3` asserts `Heap Fetches: 0` (`0.077 ms`).

#### Entry 3: Expand-and-Contract Lock Safety, Chunked Backfill, and Live Dual-Write Compatibility

- **Date / Context:** 2026-12-04 / Lab 3 (`V7`–`V9`, `LotRepository`, `CreateLotRequest`, `AdminMigrationController`, `scripts/backfill_lots_money.sh`)
- **What AI Generated:**
  A direct schema refactor (`ALTER TABLE lots ADD COLUMN ... NOT NULL` + `UPDATE lots SET ...` + `DROP COLUMN starting_price_cents`) or fixed startup-only phase config cannot complete without locking live `POST /lots` and `GET /lots/{id}` requests or restarting the API mid-migration.
- **Observed Bug or Subtle Risk:**
  - An unguarded `ALTER TABLE` waiting for an `ACCESS EXCLUSIVE` lock stalls every subsequent reader and writer behind the lock queue; a single-transaction `UPDATE` across `50,000+` rows locks the whole table during backfill.
  - `CHAR(3)` columns in PostgreSQL return fixed-width padded strings via JDBC unless trimmed, and legacy payloads sending `starting_price_cents` without `currency_code` fail once `V9` drops `starting_price_cents` unless `LotService` and `LotRepository` bridge phases cleanly.
- **My Reasoning & Fix:**
  1. Guarded every DDL statement in `V7`, `V8`, and `V9` with `SET lock_timeout = '2s';` (`RESET lock_timeout;` at script end) and split constraint addition (`NOT VALID` in `V7`) from online validation (`VALIDATE CONSTRAINT` + `SET NOT NULL` in `V8`).
  2. Implemented `LotsMoneyPhaseState` (`LEGACY -> DUAL_WRITE -> NEW_ONLY`) toggleable at runtime via `ADMIN`-only `POST /admin/migration/lots-money-phase`, paired with `COALESCE` dual-read / dual-write SQL in `LotRepository` and `.trim()` on `CHAR(3)` `currency_code`.
  3. Implemented `scripts/backfill_lots_money.sh` using `ORDER BY id LIMIT 5000 FOR UPDATE SKIP LOCKED` with a `25ms` inter-batch sleep and ran `V7`–`V9` online via `FlashDropApiApplication --migrate-only`.
- **Verification Added:**
  - `ZeroDowntimeLotsMoneyMigrationTest` verifies sequential `V6 -> V7 -> DUAL_WRITE -> backfill -> V8 -> NEW_ONLY -> V9` behavior across legacy, `EUR`, and `CAD` payloads.
  - `scripts/verify_zero_downtime_migration.sh` runs continuous k6 `POST /lots` + `GET /lots/{id}` traffic (`15 req/s`) across all 4 phases and asserts `failed_requests == 0` (`209` requests, `0` failed requests, `0` failed checks in `make lab-3`).

### Design Decisions: Accepted vs. Modified vs. Rejected (Lab 3)

- **Accepted as proposed:**
  - **Batched `ANY(...)` + covering `INCLUDE (available_qty)` index (`idx_inventory_wh_sku_avail`) and bid composite index (`idx_bids_lot_amount_created`):** Eliminates N+1 round-trips and top-N sorts with zero stale-cache risk.
  - **`CREATE INDEX CONCURRENTLY` + 4-phase Expand-and-Contract (`V7`–`V9`) + `--migrate-only`:** Enables online index builds and live column splitting without API restarts or write outages.
- **Modified before accepting:**
  - **Flyway execution mode:** Added `.sql.conf` (`executeInTransaction=false`) on `V6`/`V8`, set `transactional-lock: false` in `application.yml` and `--migrate-only`, and made `V6` idempotent (`IF NOT EXISTS`).
  - **DDL & backfill safety guards:** Added `SET lock_timeout = '2s'` before every DDL statement in `V7`–`V9`, `FOR UPDATE SKIP LOCKED` (`5,000` rows/tx, `25ms` pause) in `scripts/backfill_lots_money.sh`, and `LotsMoneyPhase` runtime switching via `AdminMigrationController`.
- **Rejected:**
  - **Per-SKU Redis caching for `POST /availability`:** Rejected due to stock staleness/invalidation races under concurrent flash-drop reservations.
  - **Blocking `CREATE INDEX` or maintenance-window `ALTER TABLE ... NOT NULL DEFAULT ...`:** Rejected due to `SHARE` / `ACCESS EXCLUSIVE` lock queues on live traffic.
  - **ORM batching (`@BatchSize` / JPA):** Rejected to preserve explicit JDBC SQL control and ADR-001's zero-Hibernate boundary.

### Verification & Prompting Takeaways (Lab 3)

- **Fastest bug-catching guardrails:**
  - `QueryPerformanceIntegrationTest` parsing `EXPLAIN (FORMAT JSON)` as `app_runtime` catches `Seq Scan`, `Sort`, and missing index usage deterministically inside Testcontainers.
  - `AvailabilityServiceBatchingTest` verifying `times(1)` repository call count and duplicate/missing/wrong-warehouse edge cases catches accidental N+1 regressions without needing Docker.
  - `scripts/verify_zero_downtime_migration.sh` driving live k6 traffic (`http_req_failed: rate==0`) across `V7 -> DUAL_WRITE -> backfill -> V8 -> NEW_ONLY -> V9` immediately surfaces any lock stall, constraint violation, or payload mismatch.
- **Effective prompting & review practices:**
  - Requiring `make lab-3` to verify `pg_index.indisvalid`, `Heap Fetches: 0`, `Index Scan` / `Index Only Scan`, live zero-downtime migration, and `176/176` Maven tests from `docker compose down -v` ensured schema, SQL plans, and runtime toggles work end-to-end with zero manual intervention.
