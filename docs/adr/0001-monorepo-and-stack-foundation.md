# ADR-0001: Monorepo Layout and Core Stack Foundation

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

We are building a Flash-Drop & Live-Auction platform that requires predictable SQL execution, low-overhead data access, explicit schema migrations, fast in-memory state/coordination via Redis, and container-native health probes from day one.

## Decisions

1. **Monorepo Structure:**
   - `/api` hosts the core backend service.
   - `/docs/adr` stores Architecture Decision Records.
   - `/.github/workflows` houses CI automation.
2. **Runtime & Framework:**
   - **Java 21 (LTS)** and **Spring Boot 4.2.0** (Maven) with `spring-boot-starter-webmvc`.
3. **Persistence & Migrations (No JPA / Hibernate):**
   - Explicitly exclude `spring-boot-starter-data-jpa` and Hibernate to avoid hidden query generation, lazy-loading pitfalls, and ORM overhead under flash-drop contention.
   - Use **`spring-boot-starter-jdbc`** (`JdbcTemplate` / `JdbcClient`), **`spring-boot-starter-validation`**, and **Flyway** (`spring-boot-starter-flyway` + `flyway-database-postgresql`) against **PostgreSQL 18** (`postgres:18-alpine`).
4. **In-Memory Coordination:**
   - Use **`spring-boot-starter-data-redis`** backed by **Redis 7** (`redis:7-alpine`).
5. **Observability & Probes:**
   - Expose Spring Boot Actuator liveness at `/health/live` (`livenessState`) and readiness at `/health/ready` (`readinessState`, `db`, `redis`) on the main server port.
   - Orchestrate local infrastructure via `docker-compose.yml` with explicit healthchecks and `depends_on: condition: service_healthy`.

## Consequences

- All database schema changes must be authored as versioned Flyway SQL migrations under `api/src/main/resources/db/migration`.
- Data access logic remains explicit, testable, and tightly coupled to PostgreSQL capabilities without ORM indirection.
- PostgreSQL 18 container volumes mount at `/var/lib/postgresql` per Postgres 18 image conventions.
