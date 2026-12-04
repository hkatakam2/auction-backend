# ADR-002: Authentication, RBAC Authorization, and PostgreSQL Row-Level Security

- **Status:** Accepted
- **Date:** 2026-12-03
- **Author:** Nagami2 (hkatakam2)
- **Related:**
  - [ADR-001: Core Schema Design and Clock Discipline](001-core-schema-and-clock.md)
  - [V2__auth_and_refresh_tokens.sql](../../api/src/main/resources/db/migration/V2__auth_and_refresh_tokens.sql)
  - [V3__lab2_lot_seller_and_reservation_held.sql](../../api/src/main/resources/db/migration/V3__lab2_lot_seller_and_reservation_held.sql)
  - [V4__enable_rls_policies.sql](../../api/src/main/resources/db/migration/V4__enable_rls_policies.sql)
  - [JwtService.java](../../api/src/main/java/com/flashdrop/api/security/JwtService.java)
  - [AuthService.java](../../api/src/main/java/com/flashdrop/api/service/AuthService.java)
  - [AuthRbacFilter.java](../../api/src/main/java/com/flashdrop/api/security/AuthRbacFilter.java)
  - [TenantTransactionTemplate.java](../../api/src/main/java/com/flashdrop/api/security/TenantTransactionTemplate.java)

## Context

Lab 2 introduces authentication, role-based access control (`DEALER`, `SUPPORT_READONLY`, `ADMIN`), and multi-tenant data isolation across dealers, lots, inventory, and reservations. Public health probes (`/health/live`, `/health/ready`) and `/auth/*` endpoints remain accessible without a bearer token, while all domain routes must fail closed when unauthenticated or unauthorized.

Because dealers are competing B2B tenants sharing one PostgreSQL database, Lab 2 addresses four concrete threat vectors:
1. **Token theft & replay:** A leaked bearer JWT or replayed refresh token must have a tightly bounded blast radius and trigger family-wide revocation.
2. **Vertical & horizontal privilege escalation:** A `DEALER` must not list all dealers/reservations, create inventory/dealers, or spoof another `dealer_id` / `seller_dealer_id`; `SUPPORT_READONLY` must never mutate state.
3. **Missing-`WHERE` SQL regressions:** Any repository query or join that omits `WHERE dealer_id = :id` must still be prevented from reading or modifying another dealer's rows.
4. **Connection-pool tenant bleed:** Reusing pooled HikariCP connections across requests—especially after exceptions or rollbacks—must never leak one dealer's PostgreSQL session context into the next request.

## Decisions

### 1. Short-Lived HS256 JWTs + Rotating Hashed Refresh Tokens (vs. Server-Side Sessions / Non-Rotating JWTs)

- **Access tokens:** Signed HS256 JWTs minted by `JwtService` with a 15-minute TTL (`ACCESS_TOKEN_TTL`), claims `sub` (dealer UUID), `role`, `iat`, and `exp`, and a minimum 256-bit `JWT_SECRET` checked at startup. Validation uses `acceptLeeway(0)` and the injected UTC `Clock` (rejecting `alg=none` and expired tokens deterministically).
- **Refresh tokens:** 256-bit random opaque tokens (`RefreshTokenCodec`) with a 7-day TTL (`REFRESH_TOKEN_TTL`). Only the SHA-256 hex digest (`token_hash`) is persisted in `refresh_tokens`, linked via `token_family_id` and `replaced_by_id`.
- **Rotation & replay detection:** `AuthService.refresh` locks the token row (`FOR UPDATE`), issues a replacement token in the same `token_family_id`, marks the prior row `revoked_at` / `replaced_by_id`, and revokes the entire family if a previously revoked token is replayed (`@Transactional(noRollbackFor = UnauthorizedException.class)` commits the family revocation even while returning `401 REFRESH_TOKEN_REUSED`).
- **Password storage:** Salted BCrypt hashes via `PasswordHasher` with a dummy verification path on unknown emails.

**Reasoning:**
- Stateless HS256 JWT verification avoids a Redis/DB session lookup on every API request during high-frequency auction and inventory reads, while the 15-minute TTL caps the exposure window of a leaked access token without maintaining an unbounded token denylist.
- Storing only SHA-256 digests of 256-bit opaque refresh tokens ensures a read-only database dump or log leak cannot be replayed to mint new access tokens.
- Row-locked (`FOR UPDATE`) single-use rotation with `token_family_id` + `replaced_by_id` detects concurrent or post-rotation reuse immediately; `noRollbackFor = UnauthorizedException.class` guarantees the family revocation persists even as the endpoint returns `401 REFRESH_TOKEN_REUSED`.
- Wiring `Clock` into `JWTVerifier.BaseVerification.build(clock)` with zero leeway (`acceptLeeway(0)`) keeps token expiration deterministic under `MutableClock` and blocks `alg=none` downgrade attempts.

### 2. PostgreSQL RLS + Least-Privilege `app_runtime` Role (vs. Application-Only `WHERE` Clauses)

- **Database role separation:** Flyway runs migrations as the table-owner role (`app`), while the application `DataSource` connects as least-privilege `app_runtime` (`LOGIN`, `NOSUPERUSER`, `NOCREATEDB`, `NOCREATEROLE`, `NOBYPASSRLS`) with `SELECT, INSERT, UPDATE, DELETE` grants on public tables and `flyway_schema_history` revoked.
- **Row-Level Security:** `V4__enable_rls_policies.sql` enables and forces (`ENABLE` + `FORCE ROW LEVEL SECURITY`) policies on `dealers`, `reservations`, and `reservation_items`:
  - `DEALER` rows are restricted to `id = current_dealer_id` / `dealer_id = current_dealer_id` (and parent reservation ownership for `reservation_items`), failing closed to zero rows or SQLState `42501` when no tenant context is bound.
  - `SUPPORT_READONLY` can `SELECT` across tenants (`USING`) but fails `WITH CHECK` (`42501`) on writes.
  - `ADMIN` can read and write across tenants.
- **Pre-auth login lookup:** `public.auth_lookup_dealer_by_email(TEXT)` is a minimal `SECURITY DEFINER` function (`OWNER TO app`, `SET search_path = public`, `EXECUTE` granted only to `app_runtime`) returning active dealer auth records before a JWT exists.
- **Defense-in-depth:** `AuthRbacFilter` and controller/service checks (`DealerController`, `LotController`, `ReservationService`) enforce endpoint RBAC and ownership boundaries before SQL executes.

**Reasoning:**
- Application-only `WHERE dealer_id = :id` filters fail open if a single future query, join, or refactor omits the predicate. `ENABLE` + `FORCE ROW LEVEL SECURITY` enforces tenant boundaries inside PostgreSQL so even an unfiltered `SELECT * FROM reservations` returns only the active tenant's rows and cross-tenant or `SUPPORT_READONLY` writes fail with SQLState `42501`.
- Separating Flyway's schema-owner role (`app`) from `app_runtime` (`NOBYPASSRLS`, DML-only, no `flyway_schema_history` access) prevents runtime connections from bypassing RLS via table ownership or running DDL/`TRUNCATE`.
- Pre-authentication `/auth/login` has no authenticated dealer ID to bind; isolating email lookup behind `auth_lookup_dealer_by_email(TEXT)` (`SECURITY DEFINER`, pinned `search_path = public`, active rows only) solves the login bootstrap without relaxing `dealers` RLS policies.

### 3. Transaction-Local `set_config(..., true)` (vs. Session-Level `SET`)

- `TenantTransactionTemplate` wraps every tenant-scoped database unit of work in a Spring transaction and executes parameterized `SELECT set_config('app.current_dealer_id', ?, true)` and `SELECT set_config('app.current_role', ?, true)` at transaction start.
- Passing `is_local = true` scopes both GUCs strictly to the current PostgreSQL transaction so commit or rollback clears them before HikariCP returns the physical connection to the pool.

**Reasoning:**
- HikariCP pools and reuses physical connections across requests belonging to different dealers. With session-level `SET`, an unhandled exception, early return, or forgotten `RESET` leaves `app.current_dealer_id` / `app.current_role` attached to the socket, silently bleeding Tenant A's privileges into Tenant B's next request.
- Transaction-local `set_config(..., true)` guarantees PostgreSQL discards both GUCs automatically on commit or rollback—even if the JVM fails to run cleanup—and parameterized binding (`?`) avoids string interpolation in SQL.

## Alternatives Considered

- **Short-lived JWTs + rotating hashed refresh tokens vs. server-side sessions / non-rotating JWTs:**
  - *Server-side sessions* offer instant revocation on every call but add a DB/Redis lookup to every authenticated read/write. *Non-rotating long-lived JWTs* cannot detect token theft or revoke sessions cleanly. Pairing 15m stateless JWTs with 7d rotating SHA-256 refresh tokens keeps per-request auth fast while bounding token lifetime and enabling family revocation on replay.
- **PostgreSQL RLS + `app_runtime` vs. application-only `WHERE` clauses:**
  - *Application-only `WHERE` clauses* are simpler to trace in code but provide zero protection against a missed predicate or SQL bug, and connecting as the table owner bypasses RLS unless `FORCE` and a `NOBYPASSRLS` runtime role are used. The small complexity of `V4` policies and `auth_lookup_dealer_by_email` buys fail-closed database-enforced isolation.
- **`set_config(..., true)` vs. session-level `SET` (plus `RESET` on return):**
  - *Session-level `SET` + manual `RESET`* depends on application `finally` hooks running reliably on every code path and driver state. Transaction-local `set_config(..., true)` delegates cleanup to PostgreSQL's transaction boundary, making connection-pool bleed structurally impossible.

## Consequences

### Positive
- Cross-tenant reads and writes on RLS-protected tables fail closed at the database boundary even if an application query omits a `WHERE dealer_id = ...` clause.
- Pooled physical connections never retain stale tenant GUCs across committed or rolled-back transactions.
- Token expiration, refresh rotation, and reuse detection are deterministic under the injected `Clock`.
- Endpoint-level RBAC errors and filter-level auth errors share one consistent RFC 9457 `ProblemDetail` envelope with `X-Request-Id` correlation.

### Negative / Trade-offs
- Every DB operation on RLS-protected tables must execute inside `TenantTransactionTemplate` (bare queries without context fail closed to zero rows / `42501`).
- Unauthenticated credential lookup requires maintaining a narrow `SECURITY DEFINER` function (`auth_lookup_dealer_by_email`).
- Refresh token rotation requires a synchronous DB read/lock/write on `/auth/refresh`, and `AuthService.refresh` must preserve `noRollbackFor = UnauthorizedException.class` so reuse revocation commits.

### Risks & Mitigations
- **Risk:** A new repository method or service bypasses `TenantTransactionTemplate` or leaves `app.current_role` unset.
  - **Mitigation:** RLS policies fail closed (zero rows / `42501`), caught immediately by integration tests (`RowLevelSecurityIntegrationTest`, `Lab2RlsTenantIsolationTest`).
- **Risk:** `noRollbackFor = UnauthorizedException.class` is omitted on a future token-revocation path, rolling back family revocation on `401`.
  - **Mitigation:** `Lab2AuthAndRbacIntegrationTest` and `AuthTokenLifecycleIntegrationTest` assert both `401 REFRESH_TOKEN_REUSED` and committed `revoked_at` timestamps across the entire `token_family_id`.
- **Risk:** `AuthRbacFilter` or Jackson filter serialization diverges from `GlobalExceptionHandler` error envelopes or misses path-normalization edge cases (`..`, `//`, trailing slashes).
  - **Mitigation:** `AuthRbacFilter` shares `ProblemDetailFactory` + `JsonMapper` (`ProblemDetailJacksonMixin`) and enforces `hasUnsafePathSyntax`/`isSingleSegmentChild`, verified across 97 role-endpoint cases in `AuthorizationMatrixIntegrationTest`.

## Verification

- `AuthCryptoAndJwtTest` & `AuthSchemaMigrationTest`: BCrypt hashing, 256-bit `JWT_SECRET` enforcement, `MutableClock` JWT expiration boundaries, `alg=none` rejection, and `V2` DDL/role assertions.
- `AuthTokenLifecycleIntegrationTest` & `Lab2AuthAndRbacIntegrationTest`: Login, SHA-256 refresh token storage, rotation, reuse family revocation, `MutableClock` 15m access / 7d refresh expiry, and endpoint RBAC/ownership enforcement.
- `AuthorizationMatrixIntegrationTest`: Parameterized role-by-endpoint matrix (`MISSING_JWT`, `TAMPERED_JWT`, `DEALER_A`, `DEALER_B`, `SUPPORT_READONLY`, `ADMIN`) across public probes and protected routes.
- `RowLevelSecurityIntegrationTest` & `Lab2RlsTenantIsolationTest`: Missing-`WHERE` `SELECT` isolation, cross-tenant write rejection (`42501`), fail-closed empty context, `SUPPORT_READONLY` read-only enforcement, and `SECURITY DEFINER` lookup behavior.
- `ConnectionPoolIsolationIntegrationTest`: Single-connection Hikari pool (`maximum-pool-size=1`) verifying zero tenant GUC bleed across committed and rolled-back transactions on the same `pg_backend_pid()`.
- `Lab2RoleSeparationAndAuthSchemaTest`: Verifies runtime connection runs as `app_runtime` (`NOBYPASSRLS`) and cannot execute DDL, `TRUNCATE`, or read `flyway_schema_history`.
- `FlashDropIntegrationContractTest`, `make lab-2`, and `.github/workflows/ci.yml`: Verify Lab 1 contracts + clock determinism alongside Lab 2 auth/RLS end-to-end with zero manual env setup.
