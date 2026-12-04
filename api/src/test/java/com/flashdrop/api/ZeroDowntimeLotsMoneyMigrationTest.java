package com.flashdrop.api;

import com.flashdrop.api.config.LotsMoneyPhase;
import com.flashdrop.api.config.LotsMoneyPhaseState;
import com.flashdrop.api.repository.Lot;
import com.flashdrop.api.repository.LotRepository;
import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.PasswordHasher;
import com.flashdrop.api.security.Role;
import com.flashdrop.api.security.TenantTransactionTemplate;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestClockConfig.class)
class ZeroDowntimeLotsMoneyMigrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("postgres:18-alpine")
    )
            .withDatabaseName("flashdrop_test")
            .withUsername("app")
            .withPassword("app");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(
            DockerImageName.parse("redis:7-alpine")
    )
            .withExposedPorts(6379)
            .waitingFor(Wait.forListeningPort());

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "app_runtime");
        registry.add("spring.datasource.password", () -> "app_runtime");
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @LocalServerPort
    private int port;

    @Autowired
    private MutableClock mutableClock;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private PasswordHasher passwordHasher;

    @Autowired
    private TenantTransactionTemplate tenantTransactionTemplate;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Test
    void migrationScriptsFollowLockTimeoutNotValidAndNonTransactionalRules() throws IOException {
        String v7 = loadResource("db/migration/V7__expand_lots_money_columns.sql");
        String v8 = loadResource("db/migration/V8__validate_lots_money_columns.sql");
        String v8Conf = loadResource("db/migration/V8__validate_lots_money_columns.sql.conf");
        String v9 = loadResource("db/migration/V9__contract_drop_legacy_starting_price.sql");

        assertEveryDdlGuardedByLockTimeout(v7, "V7");
        assertThat(v7).containsIgnoringCase("ADD COLUMN starting_amount_cents BIGINT");
        assertThat(v7).containsIgnoringCase("ADD COLUMN currency_code CHAR(3)");
        assertThat(v7).containsIgnoringCase("ADD CONSTRAINT chk_lots_starting_amount_pos");
        assertThat(v7).containsIgnoringCase("ADD CONSTRAINT chk_lots_currency_code");
        assertThat(v7).containsIgnoringCase("NOT VALID");

        assertThat(v8Conf).contains("executeInTransaction=false");
        assertEveryDdlGuardedByLockTimeout(v8, "V8");
        assertThat(v8).containsIgnoringCase("VALIDATE CONSTRAINT chk_lots_starting_amount_pos");
        assertThat(v8).containsIgnoringCase("VALIDATE CONSTRAINT chk_lots_currency_code");
        assertThat(v8).containsIgnoringCase("ADD CONSTRAINT chk_lots_starting_amount_not_null");
        assertThat(v8).containsIgnoringCase("ADD CONSTRAINT chk_lots_currency_not_null");
        assertThat(v8).containsIgnoringCase("VALIDATE CONSTRAINT chk_lots_starting_amount_not_null");
        assertThat(v8).containsIgnoringCase("VALIDATE CONSTRAINT chk_lots_currency_not_null");
        assertThat(v8).containsIgnoringCase("ALTER COLUMN starting_amount_cents SET NOT NULL");
        assertThat(v8).containsIgnoringCase("ALTER COLUMN currency_code SET NOT NULL");
        assertThat(v8).containsIgnoringCase("ALTER COLUMN starting_price_cents DROP NOT NULL");

        assertEveryDdlGuardedByLockTimeout(v9, "V9");
        assertThat(v9).containsIgnoringCase("DROP CONSTRAINT chk_lots_starting_amount_not_null");
        assertThat(v9).containsIgnoringCase("DROP CONSTRAINT chk_lots_currency_not_null");
        assertThat(v9).containsIgnoringCase("DROP COLUMN starting_price_cents");
    }

    @Test
    void adminMigrationPhaseEndpointEnforcesRbacAndValidatesInput() throws Exception {
        AuthenticatedPrincipal adminPrincipal = new AuthenticatedPrincipal(UUID.randomUUID(), Role.ADMIN);
        tenantTransactionTemplate.executeWithPrincipal(adminPrincipal, false, () -> {
            jdbcClient.sql("DELETE FROM refresh_tokens").update();
            jdbcClient.sql("DELETE FROM bids").update();
            jdbcClient.sql("DELETE FROM reservation_items").update();
            jdbcClient.sql("DELETE FROM reservations").update();
            jdbcClient.sql("DELETE FROM lots").update();
            jdbcClient.sql("DELETE FROM dealers").update();
            return null;
        });

        String dealerEmail = "phase-dealer@flashdrop.local";
        String readonlyEmail = "phase-support@flashdrop.local";
        String adminEmail = "phase-admin@flashdrop.local";
        String password = "PhasePassword123!";
        String hash = passwordHasher.hash(password);
        Instant now = mutableClock.instant();

        tenantTransactionTemplate.executeWithPrincipal(adminPrincipal, false, () -> {
            seedDealer(UUID.randomUUID(), dealerEmail, hash, "DEALER", now);
            seedDealer(UUID.randomUUID(), readonlyEmail, hash, "SUPPORT_READONLY", now);
            seedDealer(UUID.randomUUID(), adminEmail, hash, "ADMIN", now);
            return null;
        });

        String dealerToken = login(dealerEmail, password);
        String readonlyToken = login(readonlyEmail, password);
        String adminToken = login(adminEmail, password);

        // Unauthenticated -> 401
        HttpResponse<String> unauth = postJson("/admin/migration/lots-money-phase", "{\"phase\":\"DUAL_WRITE\"}", null);
        assertThat(unauth.statusCode()).isEqualTo(401);

        // DEALER -> 403
        HttpResponse<String> dealerResp = postJson("/admin/migration/lots-money-phase", "{\"phase\":\"DUAL_WRITE\"}", dealerToken);
        assertThat(dealerResp.statusCode()).isEqualTo(403);

        // SUPPORT_READONLY -> 403
        HttpResponse<String> readonlyResp = postJson("/admin/migration/lots-money-phase", "{\"phase\":\"DUAL_WRITE\"}", readonlyToken);
        assertThat(readonlyResp.statusCode()).isEqualTo(403);

        // Invalid phase -> 400
        HttpResponse<String> invalidResp = postJson("/admin/migration/lots-money-phase", "{\"phase\":\"BOGUS\"}", adminToken);
        assertThat(invalidResp.statusCode()).isEqualTo(400);

        // ADMIN switches DUAL_WRITE -> NEW_ONLY
        HttpResponse<String> toDual = postJson("/admin/migration/lots-money-phase", "{\"phase\":\"DUAL_WRITE\"}", adminToken);
        assertThat(toDual.statusCode()).isEqualTo(200);
        JsonNode toDualJson = jsonMapper.readTree(toDual.body());
        assertThat(toDualJson.path("previous_phase").asString()).isEqualTo("NEW_ONLY");
        assertThat(toDualJson.path("current_phase").asString()).isEqualTo("DUAL_WRITE");

        HttpResponse<String> toNew = postJson("/admin/migration/lots-money-phase", "{\"phase\":\"NEW_ONLY\"}", adminToken);
        assertThat(toNew.statusCode()).isEqualTo(200);
        JsonNode toNewJson = jsonMapper.readTree(toNew.body());
        assertThat(toNewJson.path("previous_phase").asString()).isEqualTo("DUAL_WRITE");
        assertThat(toNewJson.path("current_phase").asString()).isEqualTo("NEW_ONLY");
    }

    @Test
    void lotCreationValidatesCurrencyAndAmountFields() throws Exception {
        AuthenticatedPrincipal adminPrincipal = new AuthenticatedPrincipal(UUID.randomUUID(), Role.ADMIN);
        String adminEmail = "lot-val-admin@flashdrop.local";
        String password = "LotValidation123!";
        String hash = passwordHasher.hash(password);
        Instant now = mutableClock.instant();

        tenantTransactionTemplate.executeWithPrincipal(adminPrincipal, false, () -> {
            jdbcClient.sql("DELETE FROM refresh_tokens").update();
            jdbcClient.sql("DELETE FROM dealers WHERE email = :email").param("email", adminEmail).update();
            seedDealer(UUID.randomUUID(), adminEmail, hash, "ADMIN", now);
            return null;
        });

        String adminToken = login(adminEmail, password);
        String futureClose = now.plus(1, ChronoUnit.HOURS).toString();

        // Missing both starting_amount_cents and starting_price_cents -> 400
        HttpResponse<String> missingPrice = postJson("/lots", """
                {
                  "title": "Missing Price Lot",
                  "currency_code": "USD",
                  "close_time": "%s"
                }
                """.formatted(futureClose), adminToken);
        assertThat(missingPrice.statusCode()).isEqualTo(400);
        assertThat(jsonMapper.readTree(missingPrice.body()).path("code").asString()).isEqualTo("VALIDATION_ERROR");

        // Unsupported currency -> 400
        HttpResponse<String> badCurrency = postJson("/lots", """
                {
                  "title": "GBP Lot",
                  "starting_amount_cents": 2500,
                  "currency_code": "GBP",
                  "close_time": "%s"
                }
                """.formatted(futureClose), adminToken);
        assertThat(badCurrency.statusCode()).isEqualTo(400);
        assertThat(jsonMapper.readTree(badCurrency.body()).path("code").asString()).isEqualTo("VALIDATION_ERROR");

        // Mismatched legacy and new amounts -> 400
        HttpResponse<String> mismatch = postJson("/lots", """
                {
                  "title": "Mismatch Lot",
                  "starting_price_cents": 2500,
                  "starting_amount_cents": 3000,
                  "currency_code": "CAD",
                  "close_time": "%s"
                }
                """.formatted(futureClose), adminToken);
        assertThat(mismatch.statusCode()).isEqualTo(400);
        assertThat(jsonMapper.readTree(mismatch.body()).path("code").asString()).isEqualTo("VALIDATION_ERROR");
    }

    @Test
    void steppedExpandBackfillValidateContractLifecycleWorksAgainstPostgres18() {
        try (PostgreSQLContainer pg = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
                .withDatabaseName("stepped_migration_test")
                .withUsername("app")
                .withPassword("app")) {
            pg.start();

            DriverManagerDataSource ds = new DriverManagerDataSource(
                    pg.getJdbcUrl(),
                    pg.getUsername(),
                    pg.getPassword()
            );
            JdbcClient stepJdbc = JdbcClient.create(ds);
            LotsMoneyPhaseState stepPhase = new LotsMoneyPhaseState("LEGACY");
            LotRepository stepRepo = new LotRepository(stepJdbc, stepPhase);

            // 1. Migrate to V6 (pre-refactor baseline) in LEGACY phase
            migrateTo(ds, "6");
            Instant now = Instant.parse("2026-12-01T12:00:00Z");
            Instant close = now.plus(2, ChronoUnit.HOURS);

            Lot legacyLot = new Lot(
                    UUID.randomUUID(),
                    null,
                    null,
                    "Legacy Lot",
                    "Inserted in LEGACY phase",
                    12500L,
                    "USD",
                    100L,
                    null,
                    null,
                    "OPEN",
                    close,
                    0L,
                    now,
                    now
            );
            stepRepo.insert(legacyLot);
            Lot readInLegacy = stepRepo.findById(legacyLot.id()).orElseThrow();
            assertThat(readInLegacy.startingAmountCents()).isEqualTo(12500L);
            assertThat(readInLegacy.currencyCode()).isEqualTo("USD");

            // 2. Apply V7 (Expand)
            migrateTo(ds, "7");
            List<Map<String, Object>> v7Constraints = stepJdbc.sql("""
                            SELECT conname, convalidated
                            FROM pg_constraint
                            WHERE conrelid = 'lots'::regclass
                              AND conname IN ('chk_lots_starting_amount_pos', 'chk_lots_currency_code')
                            ORDER BY conname
                            """)
                    .query()
                    .listOfRows();
            assertThat(v7Constraints).hasSize(2);
            assertThat(v7Constraints).allMatch(row -> Boolean.FALSE.equals(row.get("convalidated")));

            // Switch to DUAL_WRITE
            stepPhase.setPhase(LotsMoneyPhase.DUAL_WRITE);
            Lot eurLot = new Lot(
                    UUID.randomUUID(),
                    null,
                    null,
                    "Dual Write EUR Lot",
                    "Inserted in DUAL_WRITE phase",
                    45000L,
                    "EUR",
                    250L,
                    null,
                    null,
                    "OPEN",
                    close,
                    0L,
                    now,
                    now
            );
            stepRepo.insert(eurLot);

            // Legacy lot has null starting_amount_cents until backfill, so DUAL_WRITE COALESCE reads legacy value + 'USD'
            Lot legacyReadInDual = stepRepo.findById(legacyLot.id()).orElseThrow();
            assertThat(legacyReadInDual.startingAmountCents()).isEqualTo(12500L);
            assertThat(legacyReadInDual.currencyCode()).isEqualTo("USD");

            Lot eurReadInDual = stepRepo.findById(eurLot.id()).orElseThrow();
            assertThat(eurReadInDual.startingAmountCents()).isEqualTo(45000L);
            assertThat(eurReadInDual.currencyCode()).isEqualTo("EUR");

            // 3. Chunked backfill (same SQL as scripts/backfill_lots_money.sh)
            int backfilled = stepJdbc.sql("""
                            WITH batch AS (
                                SELECT id
                                FROM lots
                                WHERE starting_amount_cents IS NULL OR currency_code IS NULL
                                ORDER BY id
                                LIMIT 5000
                                FOR UPDATE SKIP LOCKED
                            )
                            UPDATE lots l
                            SET starting_amount_cents = COALESCE(l.starting_amount_cents, l.starting_price_cents),
                                currency_code         = COALESCE(l.currency_code, 'USD')
                            FROM batch b
                            WHERE l.id = b.id
                            """)
                    .update();
            assertThat(backfilled).isEqualTo(1);

            // 4. Apply V8 (Validate + NOT NULL)
            migrateTo(ds, "8");
            List<Map<String, Object>> v8Constraints = stepJdbc.sql("""
                            SELECT conname, convalidated
                            FROM pg_constraint
                            WHERE conrelid = 'lots'::regclass
                              AND conname IN (
                                  'chk_lots_starting_amount_pos',
                                  'chk_lots_currency_code',
                                  'chk_lots_starting_amount_not_null',
                                  'chk_lots_currency_not_null'
                              )
                            """)
                    .query()
                    .listOfRows();
            assertThat(v8Constraints).hasSize(4);
            assertThat(v8Constraints).allMatch(row -> Boolean.TRUE.equals(row.get("convalidated")));

            Map<String, String> nullability = stepJdbc.sql("""
                            SELECT column_name, is_nullable
                            FROM information_schema.columns
                            WHERE table_schema = 'public'
                              AND table_name = 'lots'
                              AND column_name IN ('starting_price_cents', 'starting_amount_cents', 'currency_code')
                            """)
                    .query()
                    .listOfRows()
                    .stream()
                    .collect(java.util.stream.Collectors.toMap(
                            r -> (String) r.get("column_name"),
                            r -> (String) r.get("is_nullable")
                    ));
            assertThat(nullability.get("starting_amount_cents")).isEqualTo("NO");
            assertThat(nullability.get("currency_code")).isEqualTo("NO");
            assertThat(nullability.get("starting_price_cents")).isEqualTo("YES");

            // 5. Switch to NEW_ONLY and apply V9 (Contract)
            stepPhase.setPhase(LotsMoneyPhase.NEW_ONLY);
            Lot cadLot = new Lot(
                    UUID.randomUUID(),
                    null,
                    null,
                    "New Only CAD Lot",
                    "Inserted in NEW_ONLY phase",
                    88000L,
                    "CAD",
                    500L,
                    null,
                    null,
                    "OPEN",
                    close,
                    0L,
                    now,
                    now
            );
            stepRepo.insert(cadLot);

            migrateTo(ds, "9");

            Integer legacyColCount = stepJdbc.sql("""
                            SELECT count(*)
                            FROM information_schema.columns
                            WHERE table_schema = 'public'
                              AND table_name = 'lots'
                              AND column_name = 'starting_price_cents'
                            """)
                    .query(Integer.class)
                    .single();
            assertThat(legacyColCount).isZero();

            Integer helperConstraintCount = stepJdbc.sql("""
                            SELECT count(*)
                            FROM pg_constraint
                            WHERE conrelid = 'lots'::regclass
                              AND conname IN ('chk_lots_starting_amount_not_null', 'chk_lots_currency_not_null')
                            """)
                    .query(Integer.class)
                    .single();
            assertThat(helperConstraintCount).isZero();

            Lot cadReadAfterContract = stepRepo.findById(cadLot.id()).orElseThrow();
            assertThat(cadReadAfterContract.startingAmountCents()).isEqualTo(88000L);
            assertThat(cadReadAfterContract.currencyCode()).isEqualTo("CAD");
        }
    }

    private static void migrateTo(DriverManagerDataSource ds, String target) {
        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .target(target)
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load()
                .migrate();
    }

    private static void assertEveryDdlGuardedByLockTimeout(String sql, String label) {
        String stripped = sql.replaceAll("(?m)--.*$", "");
        String[] statements = stripped.split(";");
        boolean lockTimeoutActive = false;
        int ddlCount = 0;
        for (String rawStmt : statements) {
            String stmt = rawStmt.trim();
            if (stmt.isEmpty()) {
                continue;
            }
            String upper = stmt.toUpperCase(java.util.Locale.ROOT);
            if (upper.matches("SET\\s+LOCK_TIMEOUT\\s*=\\s*'2S'")) {
                lockTimeoutActive = true;
            } else if (upper.startsWith("RESET LOCK_TIMEOUT")) {
                lockTimeoutActive = false;
            } else if (upper.startsWith("ALTER TABLE")) {
                ddlCount++;
                assertThat(lockTimeoutActive)
                        .as("%s DDL statement must be preceded by SET lock_timeout = '2s'; -> %s", label, stmt)
                        .isTrue();
                lockTimeoutActive = false;
            }
        }
        assertThat(ddlCount).as("Expected DDL statements in %s", label).isGreaterThan(0);
    }

    private String loadResource(String path) throws IOException {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream(path)) {
            assertThat(is).as("Missing resource %s", path).isNotNull();
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private void seedDealer(UUID id, String email, String hash, String role, Instant now) {
        jdbcClient.sql("""
                        INSERT INTO dealers (id, name, email, status, password_hash, role, created_at, updated_at)
                        VALUES (:id, :name, :email, 'ACTIVE', :hash, :role, :now, :now)
                        """)
                .param("id", id)
                .param("name", "Test " + role)
                .param("email", email)
                .param("hash", hash)
                .param("role", role)
                .param("now", java.time.OffsetDateTime.ofInstant(now, java.time.ZoneOffset.UTC))
                .update();
    }

    private String login(String email, String password) throws Exception {
        HttpResponse<String> resp = postJson("/auth/login", """
                {
                  "email": "%s",
                  "password": "%s"
                }
                """.formatted(email, password), null);
        assertThat(resp.statusCode()).isEqualTo(200);
        return jsonMapper.readTree(resp.body()).path("access_token").asString();
    }

    private HttpResponse<String> postJson(String path, String body, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
