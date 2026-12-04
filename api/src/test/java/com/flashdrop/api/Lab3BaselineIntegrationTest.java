package com.flashdrop.api;

import com.flashdrop.api.config.RequestIdFilter;
import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.PasswordHasher;
import com.flashdrop.api.security.Role;
import com.flashdrop.api.security.TenantTransactionTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestClockConfig.class)
class Lab3BaselineIntegrationTest {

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

    private static final Instant PINNED_INSTANT = Instant.parse("2026-12-01T12:00:00Z");
    private static final AuthenticatedPrincipal SEED_ADMIN_PRINCIPAL =
            new AuthenticatedPrincipal(UUID.randomUUID(), Role.ADMIN);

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

    private static boolean fixtureInitialized;
    private static UUID dealerId;
    private static UUID secondDealerId;
    private static UUID lotWithBidsId;
    private static UUID emptyLotId;
    private static List<UUID> wh01Skus;
    private static UUID wh02SkuId;
    private static String dealerToken;
    private static String supportToken;
    private static String adminToken;
    private static String tamperedToken;

    @BeforeEach
    void ensureFixtureInitialized() throws IOException, InterruptedException {
        mutableClock.set(PINNED_INSTANT);
        if (!fixtureInitialized) {
            initFixture();
            fixtureInitialized = true;
        }
    }

    private void initFixture() throws IOException, InterruptedException {
        tenantTransactionTemplate.executeWithPrincipal(SEED_ADMIN_PRINCIPAL, false, () -> {
            jdbcClient.sql("DELETE FROM refresh_tokens").update();
            jdbcClient.sql("DELETE FROM bids").update();
            jdbcClient.sql("DELETE FROM reservation_items").update();
            jdbcClient.sql("DELETE FROM reservations").update();
            jdbcClient.sql("DELETE FROM lots").update();
            jdbcClient.sql("DELETE FROM inventory_items").update();
            jdbcClient.sql("DELETE FROM dealers").update();
            return null;
        });

        dealerId = seedDealer("lab3-dealer@example.com", "Lab3 Dealer", "pass-dealer", "DEALER");
        secondDealerId = seedDealer("lab3-dealer2@example.com", "Lab3 Dealer 2", "pass-dealer2", "DEALER");
        seedDealer("lab3-support@example.com", "Lab3 Support", "pass-support", "SUPPORT_READONLY");
        seedDealer("lab3-admin@example.com", "Lab3 Admin", "pass-admin", "ADMIN");

        dealerToken = login("lab3-dealer@example.com", "pass-dealer");
        supportToken = login("lab3-support@example.com", "pass-support");
        adminToken = login("lab3-admin@example.com", "pass-admin");
        tamperedToken = tamperSignature(dealerToken);

        wh01Skus = new ArrayList<>();
        for (int i = 1; i <= 25; i++) {
            UUID id = seedInventory(
                    String.format("SKU-L3-%03d", i),
                    "WH-01",
                    10 + i
            );
            wh01Skus.add(id);
        }
        wh02SkuId = seedInventory("SKU-L3-WH02", "WH-02", 42);

        lotWithBidsId = seedLot(wh01Skus.get(0), dealerId, "Lab3 Lot With Bids");
        emptyLotId = seedLot(wh01Skus.get(1), dealerId, "Lab3 Empty Lot");

        // Seed 25 bids, including tied top amounts with different created_at timestamps
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        // Tie at 50_000 cents: earlier created_at should appear first
        seedBid(lotWithBidsId, dealerId, 50_000L, base.plusSeconds(20));
        seedBid(lotWithBidsId, secondDealerId, 50_000L, base.plusSeconds(10));
        for (int i = 0; i < 23; i++) {
            UUID bidder = (i % 2 == 0) ? dealerId : secondDealerId;
            seedBid(lotWithBidsId, bidder, 20_000L + (i * 500L), base.plusSeconds(30 + i));
        }
    }

    @Test
    void seedScriptAndK6ScriptMeetLab3Invariants() throws IOException {
        Path seedPath = resolveScriptPath("scripts/seed_1m.sql");
        String seedSql = Files.readString(seedPath, StandardCharsets.UTF_8);

        assertThat(seedSql).contains("generate_series");
        assertThat(seedSql).contains("ON CONFLICT DO NOTHING");
        assertThat(seedSql.trim()).endsWith("VACUUM ANALYZE inventory_items, lots, bids;");
        assertThat(seedSql).doesNotContainPattern("(?i)\\b(NOW\\s*\\(|CURRENT_TIMESTAMP|clock_timestamp\\s*\\()");

        Matcher hashMatcher = Pattern.compile("(\\$2[aby]\\$10\\$[./A-Za-z0-9]{53})").matcher(seedSql);
        List<String> hashes = new ArrayList<>();
        while (hashMatcher.find()) {
            hashes.add(hashMatcher.group(1));
        }
        assertThat(hashes).isNotEmpty();
        assertThat(hashes).allSatisfy(hash ->
                assertThat(passwordHasher.verify("FlashDropLab3!", hash)).isTrue()
        );

        Path k6Path = resolveScriptPath("scripts/load_lab3_baseline.js");
        String k6Source = Files.readString(k6Path, StandardCharsets.UTF_8);
        assertThat(k6Source).contains("/auth/login");
        assertThat(k6Source).contains("/availability");
        assertThat(k6Source).contains("/bids?limit=20");
        assertThat(k6Source).contains("vus: 20");
        assertThat(k6Source).contains("duration: '30s'");
    }

    @Test
    void postAvailabilityEnforcesRbac() throws IOException, InterruptedException {
        String payload = """
                {
                  "warehouse_id": "WH-01",
                  "items": [{"sku_id": "%s", "requested_qty": 2}]
                }
                """.formatted(wh01Skus.get(0));

        HttpResponse<String> unauth = sendRequest("POST", "/availability", payload, null);
        assertProblemResponse(unauth, 401, "UNAUTHORIZED");

        HttpResponse<String> tampered = sendRequest("POST", "/availability", payload, tamperedToken);
        assertProblemResponse(tampered, 401, "INVALID_TOKEN");

        assertThat(sendRequest("POST", "/availability", payload, dealerToken).statusCode()).isEqualTo(200);
        assertThat(sendRequest("POST", "/availability", payload, supportToken).statusCode()).isEqualTo(200);
        assertThat(sendRequest("POST", "/availability", payload, adminToken).statusCode()).isEqualTo(200);
    }

    @Test
    void postAvailabilityReturnsAccurateStockAcrossMatchingAndMismatchedItemsAndMaxCart()
            throws IOException, InterruptedException {
        // SKU 0 has available_qty=11; SKU 1 has available_qty=12; SKU 2 has available_qty=13
        String unknownUuid = "99999999-9999-4999-8999-999999999999";
        String payload = """
                {
                  "warehouse_id": "WH-01",
                  "items": [
                    {"sku_id": "%s", "requested_qty": 5},
                    {"sku_id": "%s", "requested_qty": 12},
                    {"sku_id": "SKU-L3-003", "requested_qty": 20},
                    {"sku_id": "%s", "requested_qty": 1},
                    {"sku_id": "%s", "requested_qty": 1}
                  ]
                }
                """.formatted(wh01Skus.get(0), wh01Skus.get(1), wh02SkuId, unknownUuid);

        HttpResponse<String> resp = sendRequest("POST", "/availability", payload, dealerToken);
        assertThat(resp.statusCode()).isEqualTo(200);
        JsonNode body = jsonMapper.readTree(resp.body());
        assertThat(body.path("warehouse_id").asString()).isEqualTo("WH-01");
        JsonNode items = body.path("items");
        assertThat(items).hasSize(5);

        // available >= requested
        assertThat(items.get(0).path("sku_id").asString()).isEqualTo(wh01Skus.get(0).toString());
        assertThat(items.get(0).path("requested_qty").asInt()).isEqualTo(5);
        assertThat(items.get(0).path("available_qty").asInt()).isEqualTo(11);
        assertThat(items.get(0).path("in_stock").asBoolean()).isTrue();

        // available == requested
        assertThat(items.get(1).path("available_qty").asInt()).isEqualTo(12);
        assertThat(items.get(1).path("in_stock").asBoolean()).isTrue();

        // sku_code lookup where available < requested
        assertThat(items.get(2).path("sku_id").asString()).isEqualTo("SKU-L3-003");
        assertThat(items.get(2).path("available_qty").asInt()).isEqualTo(13);
        assertThat(items.get(2).path("in_stock").asBoolean()).isFalse();

        // wrong warehouse
        assertThat(items.get(3).path("available_qty").asInt()).isZero();
        assertThat(items.get(3).path("in_stock").asBoolean()).isFalse();

        // unknown sku
        assertThat(items.get(4).path("available_qty").asInt()).isZero();
        assertThat(items.get(4).path("in_stock").asBoolean()).isFalse();

        // Exactly 25 items succeeds
        StringBuilder maxCart = new StringBuilder("{\"warehouse_id\":\"WH-01\",\"items\":[");
        for (int i = 0; i < 25; i++) {
            if (i > 0) {
                maxCart.append(',');
            }
            maxCart.append("{\"sku_id\":\"").append(wh01Skus.get(i)).append("\",\"requested_qty\":1}");
        }
        maxCart.append("]}");
        HttpResponse<String> maxResp = sendRequest("POST", "/availability", maxCart.toString(), dealerToken);
        assertThat(maxResp.statusCode()).isEqualTo(200);
        assertThat(jsonMapper.readTree(maxResp.body()).path("items")).hasSize(25);
    }

    @Test
    void v6CompositeIndexesMigrationRunsNonTransactionallyAndCreatesExpectedIndexes() throws IOException {
        ClassLoader cl = getClass().getClassLoader();
        try (InputStream sqlIs = cl.getResourceAsStream("db/migration/V6__add_composite_indexes.sql");
             InputStream confIs = cl.getResourceAsStream("db/migration/V6__add_composite_indexes.sql.conf")) {
            assertThat(sqlIs).isNotNull();
            assertThat(confIs).isNotNull();

            String sql = new String(sqlIs.readAllBytes(), StandardCharsets.UTF_8);
            String conf = new String(confIs.readAllBytes(), StandardCharsets.UTF_8);

            assertThat(conf).contains("executeInTransaction=false");
            assertThat(sql).containsIgnoringCase("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_inventory_wh_sku_avail");
            assertThat(sql).containsIgnoringCase("INCLUDE (available_qty)");
            assertThat(sql).containsIgnoringCase("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_bids_lot_amount_created");
        }

        String inventoryIdxDef = jdbcClient.sql("""
                        SELECT indexdef
                        FROM pg_indexes
                        WHERE schemaname = 'public'
                          AND tablename = 'inventory_items'
                          AND indexname = 'idx_inventory_wh_sku_avail'
                        """)
                .query(String.class)
                .single();
        assertThat(inventoryIdxDef)
                .contains("(warehouse_id, sku_id)")
                .containsIgnoringCase("INCLUDE (available_qty)");

        String bidsIdxDef = jdbcClient.sql("""
                        SELECT indexdef
                        FROM pg_indexes
                        WHERE schemaname = 'public'
                          AND tablename = 'bids'
                          AND indexname = 'idx_bids_lot_amount_created'
                        """)
                .query(String.class)
                .single();
        assertThat(bidsIdxDef).contains("(lot_id, amount_cents DESC, created_at)");
    }

    @Test
    void postAvailabilityPreservesOrderAcrossDuplicatesUppercaseUuidsAndMismatches()
            throws IOException, InterruptedException {
        String upperSku0 = wh01Skus.get(0).toString().toUpperCase(Locale.ROOT);
        String missingUuid = "88888888-8888-4888-8888-888888888888";
        String payload = """
                {
                  "warehouse_id": "WH-01",
                  "items": [
                    {"sku_id": "%s", "requested_qty": 5},
                    {"sku_id": "%s", "requested_qty": 1},
                    {"sku_id": "%s", "requested_qty": 1},
                    {"sku_id": "%s", "requested_qty": 12},
                    {"sku_id": "SKU-L3-002", "requested_qty": 15}
                  ]
                }
                """.formatted(upperSku0, wh02SkuId, missingUuid, wh01Skus.get(0));

        HttpResponse<String> resp = sendRequest("POST", "/availability", payload, dealerToken);
        assertThat(resp.statusCode()).isEqualTo(200);
        JsonNode items = jsonMapper.readTree(resp.body()).path("items");
        assertThat(items).hasSize(5);

        // 0: uppercase UUID echoes original string and resolves available_qty=11
        assertThat(items.get(0).path("sku_id").asString()).isEqualTo(upperSku0);
        assertThat(items.get(0).path("available_qty").asInt()).isEqualTo(11);
        assertThat(items.get(0).path("in_stock").asBoolean()).isTrue();

        // 1: wrong warehouse returns 0 / false
        assertThat(items.get(1).path("sku_id").asString()).isEqualTo(wh02SkuId.toString());
        assertThat(items.get(1).path("available_qty").asInt()).isZero();
        assertThat(items.get(1).path("in_stock").asBoolean()).isFalse();

        // 2: missing UUID returns 0 / false
        assertThat(items.get(2).path("sku_id").asString()).isEqualTo(missingUuid);
        assertThat(items.get(2).path("available_qty").asInt()).isZero();
        assertThat(items.get(2).path("in_stock").asBoolean()).isFalse();

        // 3: duplicate of sku 0 with requested_qty=12 (> 11) evaluates independently
        assertThat(items.get(3).path("sku_id").asString()).isEqualTo(wh01Skus.get(0).toString());
        assertThat(items.get(3).path("requested_qty").asInt()).isEqualTo(12);
        assertThat(items.get(3).path("available_qty").asInt()).isEqualTo(11);
        assertThat(items.get(3).path("in_stock").asBoolean()).isFalse();

        // 4: sku_code lookup preserved in order (available_qty=12, requested_qty=15)
        assertThat(items.get(4).path("sku_id").asString()).isEqualTo("SKU-L3-002");
        assertThat(items.get(4).path("available_qty").asInt()).isEqualTo(12);
        assertThat(items.get(4).path("in_stock").asBoolean()).isFalse();
    }

    @Test
    void postAvailabilityReturnsRfc9457ProblemDetailOnValidationErrors()
            throws IOException, InterruptedException {
        // 26 items (> 25)
        StringBuilder overLimit = new StringBuilder("{\"warehouse_id\":\"WH-01\",\"items\":[");
        for (int i = 0; i < 26; i++) {
            if (i > 0) {
                overLimit.append(',');
            }
            overLimit.append("{\"sku_id\":\"").append(wh01Skus.get(i % 25)).append("\",\"requested_qty\":1}");
        }
        overLimit.append("]}");
        assertProblemResponse(
                sendRequest("POST", "/availability", overLimit.toString(), dealerToken),
                400,
                "VALIDATION_ERROR"
        );

        // Empty items
        assertProblemResponse(
                sendRequest("POST", "/availability", """
                        {"warehouse_id": "WH-01", "items": []}
                        """, dealerToken),
                400,
                "VALIDATION_ERROR"
        );

        // requested_qty = 0
        assertProblemResponse(
                sendRequest("POST", "/availability", """
                        {"warehouse_id": "WH-01", "items": [{"sku_id": "%s", "requested_qty": 0}]}
                        """.formatted(wh01Skus.get(0)), dealerToken),
                400,
                "VALIDATION_ERROR"
        );

        // requested_qty = -3
        assertProblemResponse(
                sendRequest("POST", "/availability", """
                        {"warehouse_id": "WH-01", "items": [{"sku_id": "%s", "requested_qty": -3}]}
                        """.formatted(wh01Skus.get(0)), dealerToken),
                400,
                "VALIDATION_ERROR"
        );

        // Blank warehouse_id
        assertProblemResponse(
                sendRequest("POST", "/availability", """
                        {"warehouse_id": " ", "items": [{"sku_id": "%s", "requested_qty": 1}]}
                        """.formatted(wh01Skus.get(0)), dealerToken),
                400,
                "VALIDATION_ERROR"
        );

        // Unknown field
        assertProblemResponse(
                sendRequest("POST", "/availability", """
                        {"warehouse_id": "WH-01", "extra": 1, "items": [{"sku_id": "%s", "requested_qty": 1}]}
                        """.formatted(wh01Skus.get(0)), dealerToken),
                400,
                "UNKNOWN_FIELD"
        );
    }

    @Test
    void getLotBidsEnforcesRbac() throws IOException, InterruptedException {
        String path = "/lots/" + lotWithBidsId + "/bids?limit=20";

        assertProblemResponse(sendRequest("GET", path, null, null), 401, "UNAUTHORIZED");
        assertProblemResponse(sendRequest("GET", path, null, tamperedToken), 401, "INVALID_TOKEN");

        assertThat(sendRequest("GET", path, null, dealerToken).statusCode()).isEqualTo(200);
        assertThat(sendRequest("GET", path, null, supportToken).statusCode()).isEqualTo(200);
        assertThat(sendRequest("GET", path, null, adminToken).statusCode()).isEqualTo(200);
    }

    @Test
    void getLotBidsOrdersDeterministicallyAndSupportsLimitsAndEmptyLot()
            throws IOException, InterruptedException {
        // Default limit=20
        HttpResponse<String> defaultResp = sendRequest("GET", "/lots/" + lotWithBidsId + "/bids", null, dealerToken);
        assertThat(defaultResp.statusCode()).isEqualTo(200);
        JsonNode defaultBids = jsonMapper.readTree(defaultResp.body());
        assertThat(defaultBids).hasSize(20);

        // Tie-break check: both top bids are 50_000 cents, earlier created_at (+10s) must come first
        assertThat(defaultBids.get(0).path("amount_cents").asLong()).isEqualTo(50_000L);
        assertThat(defaultBids.get(0).path("dealer_id").asString()).isEqualTo(secondDealerId.toString());
        assertThat(defaultBids.get(1).path("amount_cents").asLong()).isEqualTo(50_000L);
        assertThat(defaultBids.get(1).path("dealer_id").asString()).isEqualTo(dealerId.toString());
        assertThat(Instant.parse(defaultBids.get(0).path("created_at").asString()))
                .isBefore(Instant.parse(defaultBids.get(1).path("created_at").asString()));

        for (int i = 1; i < defaultBids.size(); i++) {
            long prevAmt = defaultBids.get(i - 1).path("amount_cents").asLong();
            long currAmt = defaultBids.get(i).path("amount_cents").asLong();
            assertThat(prevAmt).isGreaterThanOrEqualTo(currAmt);
            if (prevAmt == currAmt) {
                Instant prevTime = Instant.parse(defaultBids.get(i - 1).path("created_at").asString());
                Instant currTime = Instant.parse(defaultBids.get(i).path("created_at").asString());
                assertThat(prevTime).isBeforeOrEqualTo(currTime);
            }
        }

        // ?limit=5
        HttpResponse<String> top5Resp = sendRequest("GET", "/lots/" + lotWithBidsId + "/bids?limit=5", null, dealerToken);
        assertThat(top5Resp.statusCode()).isEqualTo(200);
        assertThat(jsonMapper.readTree(top5Resp.body())).hasSize(5);

        // ?limit=100 returns all 25 seeded bids
        HttpResponse<String> maxResp = sendRequest("GET", "/lots/" + lotWithBidsId + "/bids?limit=100", null, dealerToken);
        assertThat(maxResp.statusCode()).isEqualTo(200);
        assertThat(jsonMapper.readTree(maxResp.body())).hasSize(25);

        // Empty lot returns []
        HttpResponse<String> emptyResp = sendRequest("GET", "/lots/" + emptyLotId + "/bids", null, dealerToken);
        assertThat(emptyResp.statusCode()).isEqualTo(200);
        assertThat(jsonMapper.readTree(emptyResp.body())).isEmpty();
    }

    @Test
    void getLotBidsReturnsRfc9457ProblemDetailOnValidationErrors()
            throws IOException, InterruptedException {
        assertProblemResponse(
                sendRequest("GET", "/lots/" + lotWithBidsId + "/bids?limit=0", null, dealerToken),
                400,
                "VALIDATION_ERROR"
        );
        assertProblemResponse(
                sendRequest("GET", "/lots/" + lotWithBidsId + "/bids?limit=-1", null, dealerToken),
                400,
                "VALIDATION_ERROR"
        );
        assertProblemResponse(
                sendRequest("GET", "/lots/" + lotWithBidsId + "/bids?limit=101", null, dealerToken),
                400,
                "VALIDATION_ERROR"
        );
        assertProblemResponse(
                sendRequest("GET", "/lots/" + lotWithBidsId + "/bids?limit=abc", null, dealerToken),
                400,
                "INVALID_PARAMETER"
        );
        assertProblemResponse(
                sendRequest("GET", "/lots/not-a-uuid/bids", null, dealerToken),
                400,
                "INVALID_PARAMETER"
        );
    }

    private void assertProblemResponse(HttpResponse<String> response, int expectedStatus, String expectedCode)
            throws IOException {
        assertThat(response.statusCode()).isEqualTo(expectedStatus);
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        assertThat(contentType).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);

        String headerRequestId = response.headers().firstValue(RequestIdFilter.REQUEST_ID_HEADER).orElse("");
        assertThat(headerRequestId).isNotBlank();

        JsonNode problem = jsonMapper.readTree(response.body());
        assertThat(problem.path("code").asString()).isEqualTo(expectedCode);
        assertThat(problem.path("request_id").asString()).isEqualTo(headerRequestId);
        assertThat(problem.has("details")).isTrue();
    }

    private static Path resolveScriptPath(String relativeFromRepoRoot) {
        Path direct = Path.of(relativeFromRepoRoot);
        if (Files.exists(direct)) {
            return direct;
        }
        Path fromApiModule = Path.of("..").resolve(relativeFromRepoRoot);
        if (Files.exists(fromApiModule)) {
            return fromApiModule;
        }
        throw new IllegalStateException("Could not locate " + relativeFromRepoRoot);
    }

    private UUID seedDealer(String email, String name, String rawPassword, String role) {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        tenantTransactionTemplate.executeWithPrincipal(SEED_ADMIN_PRINCIPAL, false, () -> {
            jdbcClient.sql("""
                            INSERT INTO dealers (id, name, email, status, password_hash, role, created_at, updated_at)
                            VALUES (:id, :name, :email, 'ACTIVE', :passwordHash, :role, :createdAt, :updatedAt)
                            """)
                    .param("id", id)
                    .param("name", name)
                    .param("email", email)
                    .param("passwordHash", passwordHasher.hash(rawPassword))
                    .param("role", role)
                    .param("createdAt", now)
                    .param("updatedAt", now)
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedInventory(String skuCode, String warehouseId, int availableQty) {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        jdbcClient.sql("""
                        INSERT INTO inventory_items (
                            sku_id, sku_code, warehouse_id, name, unit_price_cents, total_qty,
                            available_qty, status, version, created_at, updated_at
                        )
                        VALUES (:skuId, :skuCode, :warehouseId, 'Lab3 SKU', 10000, 100, :availableQty, 'ACTIVE', 0, :now, :now)
                        """)
                .param("skuId", id)
                .param("skuCode", skuCode)
                .param("warehouseId", warehouseId)
                .param("availableQty", availableQty)
                .param("now", now)
                .update();
        return id;
    }

    private UUID seedLot(UUID skuId, UUID sellerDealerId, String title) {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        OffsetDateTime closeTime = OffsetDateTime.ofInstant(mutableClock.instant().plus(Duration.ofHours(2)), ZoneOffset.UTC);
        jdbcClient.sql("""
                        INSERT INTO lots (
                            id, sku_id, seller_dealer_id, title, starting_amount_cents, currency_code,
                            min_increment_cents, status, close_time, version, created_at, updated_at
                        )
                        VALUES (:id, :skuId, :sellerDealerId, :title, 10000, 'USD', 100, 'OPEN', :closeTime, 0, :now, :now)
                        """)
                .param("id", id)
                .param("skuId", skuId)
                .param("sellerDealerId", sellerDealerId)
                .param("title", title)
                .param("closeTime", closeTime)
                .param("now", now)
                .update();
        return id;
    }

    private void seedBid(UUID lotId, UUID bidderId, long amountCents, Instant createdAt) {
        OffsetDateTime ts = OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC);
        jdbcClient.sql("""
                        INSERT INTO bids (id, lot_id, dealer_id, amount_cents, status, created_at, updated_at)
                        VALUES (:id, :lotId, :dealerId, :amountCents, 'ACCEPTED', :ts, :ts)
                        """)
                .param("id", UUID.randomUUID())
                .param("lotId", lotId)
                .param("dealerId", bidderId)
                .param("amountCents", amountCents)
                .param("ts", ts)
                .update();
    }

    private String login(String email, String password) throws IOException, InterruptedException {
        HttpResponse<String> resp = sendRequest("POST", "/auth/login", """
                {"email": "%s", "password": "%s"}
                """.formatted(email, password), null);
        assertThat(resp.statusCode()).isEqualTo(200);
        return jsonMapper.readTree(resp.body()).path("access_token").asString();
    }

    private static String tamperSignature(String jwt) {
        String[] parts = jwt.split("\\.");
        assertThat(parts).hasSize(3);
        String sig = parts[2];
        char flipped = sig.charAt(0) == 'A' ? 'B' : 'A';
        return parts[0] + "." + parts[1] + "." + flipped + sig.substring(1);
    }

    private HttpResponse<String> sendRequest(String method, String path, String jsonBody, String bearerToken)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        if ("POST".equals(method)) {
            builder.header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody != null ? jsonBody : ""));
        } else {
            builder.GET();
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
