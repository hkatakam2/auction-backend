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
