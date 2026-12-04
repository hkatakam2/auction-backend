package com.flashdrop.api;

import com.flashdrop.api.config.RequestIdFilter;
import com.flashdrop.api.security.PasswordHasher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.SqlTypeValue;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestClockConfig.class)
class QueryPerformanceIntegrationTest {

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
    private static final UUID DEALER_ID = UUID.fromString("11111111-1111-4111-8111-000000000001");
    private static final UUID SUPPORT_ID = UUID.fromString("11111111-1111-4111-8111-000000000002");
    private static final UUID ADMIN_ID = UUID.fromString("11111111-1111-4111-8111-000000000003");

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

    private final HttpClient httpClient = HttpClient.newHttpClient();

    private static boolean fixtureInitialized;
    private static String dealerToken;
    private static String supportToken;
    private static String adminToken;

    @BeforeEach
    void ensureFixtureInitialized() throws IOException, InterruptedException, SQLException {
        mutableClock.set(PINNED_INSTANT);
        if (!fixtureInitialized) {
            initFixture();
            fixtureInitialized = true;
        }
    }

    private void initFixture() throws SQLException, IOException, InterruptedException {
        String dealerHash = passwordHasher.hash("pass-dealer");
        String supportHash = passwordHasher.hash("pass-support");
        String adminHash = passwordHasher.hash("pass-admin");

        try (Connection conn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            conn.setAutoCommit(false);
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("SELECT set_config('app.current_role', 'ADMIN', true)");
                stmt.executeUpdate("DELETE FROM refresh_tokens");
                stmt.executeUpdate("DELETE FROM bids");
                stmt.executeUpdate("DELETE FROM reservation_items");
                stmt.executeUpdate("DELETE FROM reservations");
                stmt.executeUpdate("DELETE FROM lots");
                stmt.executeUpdate("DELETE FROM inventory_items");
                stmt.executeUpdate("DELETE FROM dealers");
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dealers (id, name, email, status, password_hash, role, created_at, updated_at)
                    VALUES (?, ?, ?, 'ACTIVE', ?, ?, TIMESTAMPTZ '2026-01-01T00:00:00Z', TIMESTAMPTZ '2026-01-01T00:00:00Z')
                    """)) {
                insertDealer(ps, DEALER_ID, "QPerf Dealer", "qperf-dealer@example.com", dealerHash, "DEALER");
                insertDealer(ps, SUPPORT_ID, "QPerf Support", "qperf-support@example.com", supportHash, "SUPPORT_READONLY");
                insertDealer(ps, ADMIN_ID, "QPerf Admin", "qperf-admin@example.com", adminHash, "ADMIN");
            }

            try (Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("""
                        INSERT INTO inventory_items (
                            sku_id,
                            sku_code,
                            warehouse_id,
                            name,
                            unit_price_cents,
                            total_qty,
                            available_qty,
                            status,
                            version,
                            created_at,
                            updated_at
                        )
                        SELECT
                            md5('sku-' || g::text)::uuid,
                            'SKU-' || lpad(g::text, 7, '0'),
                            'WH-' || lpad((((g - 1) % 20) + 1)::text, 2, '0'),
                            'Item ' || lpad(g::text, 7, '0'),
                            1000::bigint + ((g % 500) * 100::bigint),
                            100,
                            ((g - 1) % 50),
                            'ACTIVE',
                            0,
                            TIMESTAMPTZ '2026-01-01T00:00:00Z',
                            TIMESTAMPTZ '2026-01-01T00:00:00Z'
                        FROM generate_series(1, 50000) AS g
                        """);

                stmt.executeUpdate("""
                        INSERT INTO lots (
                            id,
                            sku_id,
                            seller_dealer_id,
                            title,
                            description,
                            starting_amount_cents,
                            currency_code,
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
                            ('22222222-2222-4222-8222-' || lpad(to_hex(g), 12, '0'))::uuid,
                            md5('sku-' || g::text)::uuid,
                            '11111111-1111-4111-8111-000000000001'::uuid,
                            'QPerf Lot ' || lpad(g::text, 4, '0'),
                            'Synthetic query performance lot ' || g,
                            10000::bigint,
                            'USD',
                            100::bigint,
                            NULL,
                            NULL,
                            'OPEN',
                            TIMESTAMPTZ '2027-01-01T00:00:00Z' + (g * INTERVAL '1 minute'),
                            0,
                            TIMESTAMPTZ '2026-01-01T00:00:00Z' + (g * INTERVAL '1 second'),
                            TIMESTAMPTZ '2026-01-01T00:00:00Z' + (g * INTERVAL '1 second')
                        FROM generate_series(1, 200) AS g
                        """);

                stmt.executeUpdate("""
                        INSERT INTO bids (
                            id,
                            lot_id,
                            dealer_id,
                            amount_cents,
                            idempotency_key,
                            status,
                            created_at,
                            updated_at
                        )
                        SELECT
                            ('33333333-3333-4333-8333-' || lpad(to_hex(g), 12, '0'))::uuid,
                            ('22222222-2222-4222-8222-' || lpad(to_hex(((g - 1) % 200) + 1), 12, '0'))::uuid,
                            CASE
                                WHEN (g % 2) = 0 THEN '11111111-1111-4111-8111-000000000001'::uuid
                                ELSE '11111111-1111-4111-8111-000000000003'::uuid
                            END,
                            10000::bigint + (((g::bigint * 7919) % 500) * 100::bigint),
                            NULL,
                            'ACCEPTED',
                            TIMESTAMPTZ '2026-01-01T00:00:00Z' + (g * INTERVAL '100 milliseconds'),
                            TIMESTAMPTZ '2026-01-01T00:00:00Z' + (g * INTERVAL '100 milliseconds')
                        FROM generate_series(1, 50000) AS g
                        """);
            }
            conn.commit();

            conn.setAutoCommit(true);
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("VACUUM ANALYZE inventory_items, lots, bids;");
            }
        }

        assertThat(jdbcClient.sql("SELECT count(*) FROM inventory_items").query(Long.class).single())
                .isEqualTo(50_000L);
        assertThat(jdbcClient.sql("SELECT count(DISTINCT warehouse_id) FROM inventory_items").query(Long.class).single())
                .isEqualTo(20L);
        assertThat(jdbcClient.sql("SELECT count(*) FROM lots").query(Long.class).single())
                .isEqualTo(200L);
        assertThat(jdbcClient.sql("SELECT count(*) FROM bids").query(Long.class).single())
                .isEqualTo(50_000L);

        dealerToken = login("qperf-dealer@example.com", "pass-dealer");
        supportToken = login("qperf-support@example.com", "pass-support");
        adminToken = login("qperf-admin@example.com", "pass-admin");
    }

    @Test
    void explainBatchedAvailabilitySqlAsAppRuntimeUsesCoveringIndexWithNoSeqScan() throws IOException {
        assertThat(jdbcClient.sql("SELECT current_user").query(String.class).single())
                .isEqualTo("app_runtime");

        UUID[] wh01SkuIds = new UUID[25];
        for (int i = 0; i < 25; i++) {
            wh01SkuIds[i] = skuUuid(1 + (i * 20));
        }

        SqlTypeValue skuIdsParam = (ps, paramIndex, sqlType, typeName) -> {
            Array sqlArray = ps.getConnection().createArrayOf("uuid", wh01SkuIds);
            ps.setArray(paramIndex, sqlArray);
        };

        String explainJson = jdbcClient.sql("""
                        EXPLAIN (FORMAT JSON)
                        SELECT sku_id, available_qty
                        FROM inventory_items
                        WHERE warehouse_id = :warehouseId
                          AND sku_id = ANY(:skuIds)
                        """)
                .param("warehouseId", "WH-01")
                .param("skuIds", skuIdsParam)
                .query(String.class)
                .single();

        List<PlanNode> nodes = parsePlanNodes(explainJson);
        assertThat(nodes).isNotEmpty();
        assertThat(nodes)
                .extracting(PlanNode::nodeType)
                .doesNotContain("Seq Scan");
        assertThat(nodes)
                .as("Expected Index Only Scan using idx_inventory_wh_sku_avail, raw plan: %s", explainJson)
                .anySatisfy(node -> {
                    assertThat(node.indexName()).isEqualTo("idx_inventory_wh_sku_avail");
                    assertThat(node.nodeType()).isEqualTo("Index Only Scan");
                });
    }

    @Test
    void explainLotBidsSqlAsAppRuntimeUsesCompositeIndexWithNoSeqScanOrSort() throws IOException {
        assertThat(jdbcClient.sql("SELECT current_user").query(String.class).single())
                .isEqualTo("app_runtime");

        String explainJson = jdbcClient.sql("""
                        EXPLAIN (FORMAT JSON)
                        SELECT id, lot_id, dealer_id, amount_cents, created_at
                        FROM bids
                        WHERE lot_id = :lotId
                        ORDER BY amount_cents DESC, created_at ASC
                        LIMIT :limit
                        """)
                .param("lotId", lotUuid(1))
                .param("limit", 20)
                .query(String.class)
                .single();

        List<PlanNode> nodes = parsePlanNodes(explainJson);
        assertThat(nodes).isNotEmpty();
        assertThat(nodes)
                .extracting(PlanNode::nodeType)
                .doesNotContain("Seq Scan", "Sort", "Incremental Sort");
        assertThat(nodes)
                .anySatisfy(node -> assertThat(node.indexName()).isEqualTo("idx_bids_lot_amount_created"));
    }

    @Test
    void postAvailabilityWith25SkusReturnsAccurateQtyAndInStockIncludingMissingAndWrongWarehouse()
            throws IOException, InterruptedException {
        record ExpectedItem(String skuId, int requestedQty, int expectedAvailableQty, boolean expectedInStock) {
        }

        List<ExpectedItem> expectedItems = new ArrayList<>(25);
        // 21 real WH-01 SKUs covering edge cases (0, >, ==, <)
        expectedItems.add(new ExpectedItem(skuUuid(1).toString(), 1, 0, false));    // avail=0 < req=1
        expectedItems.add(new ExpectedItem(skuUuid(21).toString(), 5, 20, true));   // avail=20 > req=5
        expectedItems.add(new ExpectedItem(skuUuid(41).toString(), 40, 40, true));  // avail=40 == req=40
        expectedItems.add(new ExpectedItem(skuUuid(61).toString(), 15, 10, false)); // avail=10 < req=15
        for (int i = 4; i < 21; i++) {
            int g = 1 + (i * 20);
            int avail = (g - 1) % 50;
            int req = 10;
            expectedItems.add(new ExpectedItem(skuUuid(g).toString(), req, avail, avail >= req));
        }

        // 2 wrong-warehouse SKUs (seeded in WH-02 and WH-03) -> must return 0 / false for WH-01
        expectedItems.add(new ExpectedItem(skuUuid(22).toString(), 1, 0, false));
        expectedItems.add(new ExpectedItem(skuUuid(43).toString(), 1, 0, false));

        // 2 missing SKUs (unknown UUID and unknown sku_code) -> must return 0 / false
        expectedItems.add(new ExpectedItem("99999999-9999-4999-8999-999999999999", 1, 0, false));
        expectedItems.add(new ExpectedItem("SKU-NONEXISTENT-999", 1, 0, false));

        assertThat(expectedItems).hasSize(25);

        StringBuilder payload = new StringBuilder("{\"warehouse_id\":\"WH-01\",\"items\":[");
        for (int i = 0; i < expectedItems.size(); i++) {
            if (i > 0) {
                payload.append(',');
            }
            ExpectedItem item = expectedItems.get(i);
            payload.append("{\"sku_id\":\"").append(item.skuId())
                    .append("\",\"requested_qty\":").append(item.requestedQty()).append('}');
        }
        payload.append("]}");

        HttpResponse<String> resp = sendRequest("POST", "/availability", payload.toString(), dealerToken);
        assertThat(resp.statusCode()).isEqualTo(200);

        JsonNode body = jsonMapper.readTree(resp.body());
        assertThat(body.path("warehouse_id").asString()).isEqualTo("WH-01");
        JsonNode items = body.path("items");
        assertThat(items).hasSize(25);

        for (int i = 0; i < expectedItems.size(); i++) {
            ExpectedItem exp = expectedItems.get(i);
            JsonNode actual = items.get(i);
            assertThat(actual.path("sku_id").asString()).isEqualTo(exp.skuId());
            assertThat(actual.path("requested_qty").asInt()).isEqualTo(exp.requestedQty());
            assertThat(actual.path("available_qty").asInt()).isEqualTo(exp.expectedAvailableQty());
            assertThat(actual.path("in_stock").asBoolean()).isEqualTo(exp.expectedInStock());
        }
    }

    @Test
    void postAvailabilityWith26SkusReturns400Rfc9457ProblemDetail() throws IOException, InterruptedException {
        StringBuilder payload = new StringBuilder("{\"warehouse_id\":\"WH-01\",\"items\":[");
        for (int i = 0; i < 26; i++) {
            if (i > 0) {
                payload.append(',');
            }
            payload.append("{\"sku_id\":\"").append(skuUuid(1 + (i * 20)))
                    .append("\",\"requested_qty\":1}");
        }
        payload.append("]}");

        HttpResponse<String> resp = sendRequest("POST", "/availability", payload.toString(), dealerToken);
        JsonNode problem = assertProblemDetail(resp, 400, "VALIDATION_ERROR", "/availability");
        assertThat(problem.path("title").asString()).isEqualTo("Bad Request");
        assertThat(problem.path("details"))
                .anySatisfy(err -> assertThat(err.path("field").asString()).isEqualTo("items"));
    }

    @Test
    void availabilityAndLotBidsRequireJwtAndEnforceRbac() throws IOException, InterruptedException {
        String availabilityPayload = """
                {
                  "warehouse_id": "WH-01",
                  "items": [{"sku_id": "%s", "requested_qty": 1}]
                }
                """.formatted(skuUuid(21));
        String bidsPath = "/lots/" + lotUuid(1) + "/bids?limit=20";

        assertProblemDetail(
                sendRequest("POST", "/availability", availabilityPayload, null),
                401,
                "UNAUTHORIZED",
                "/availability"
        );
        assertProblemDetail(
                sendRequest("GET", bidsPath, null, null),
                401,
                "UNAUTHORIZED",
                "/lots/" + lotUuid(1) + "/bids"
        );

        for (String token : List.of(dealerToken, supportToken, adminToken)) {
            assertThat(sendRequest("POST", "/availability", availabilityPayload, token).statusCode())
                    .isEqualTo(200);

            HttpResponse<String> bidsResp = sendRequest("GET", bidsPath, null, token);
            assertThat(bidsResp.statusCode()).isEqualTo(200);
            JsonNode bids = jsonMapper.readTree(bidsResp.body());
            assertThat(bids).hasSize(20);

            for (int i = 1; i < bids.size(); i++) {
                long prevAmount = bids.get(i - 1).path("amount_cents").asLong();
                long currAmount = bids.get(i).path("amount_cents").asLong();
                assertThat(prevAmount).isGreaterThanOrEqualTo(currAmount);
                if (prevAmount == currAmount) {
                    Instant prevCreatedAt = Instant.parse(bids.get(i - 1).path("created_at").asString());
                    Instant currCreatedAt = Instant.parse(bids.get(i).path("created_at").asString());
                    assertThat(prevCreatedAt).isBeforeOrEqualTo(currCreatedAt);
                }
            }
        }
    }

    @Test
    void lotsCreateAndGetWorkOnFinalSchemaAndRejectUnsupportedCurrency()
            throws IOException, InterruptedException, SQLException {
        String closeTime = PINNED_INSTANT.plus(Duration.ofHours(2)).toString();
        List<UUID> createdLotIds = new ArrayList<>();

        try {
            HttpResponse<String> createEurResp = sendRequest("POST", "/lots", """
                    {
                      "sku_id": "%s",
                      "seller_dealer_id": "%s",
                      "title": "QPerf EUR Lot",
                      "description": "Created on final V7-V9 schema",
                      "starting_amount_cents": 25000,
                      "currency_code": "EUR",
                      "close_time": "%s"
                    }
                    """.formatted(skuUuid(1), DEALER_ID, closeTime), dealerToken);

            assertThat(createEurResp.statusCode()).isEqualTo(201);
            JsonNode createdEur = jsonMapper.readTree(createEurResp.body());
            UUID eurLotId = UUID.fromString(createdEur.path("id").asString());
            createdLotIds.add(eurLotId);

            assertThat(createdEur.path("starting_amount_cents").asLong()).isEqualTo(25_000L);
            assertThat(createdEur.path("currency_code").asString()).isEqualTo("EUR");
            assertThat(Instant.parse(createdEur.path("created_at").asString())).isEqualTo(PINNED_INSTANT);
            assertThat(createdEur.has("starting_price_cents")).isFalse();

            HttpResponse<String> getEurResp = sendRequest("GET", "/lots/" + eurLotId, null, dealerToken);
            assertThat(getEurResp.statusCode()).isEqualTo(200);
            JsonNode fetchedEur = jsonMapper.readTree(getEurResp.body());
            assertThat(fetchedEur.path("id").asString()).isEqualTo(eurLotId.toString());
            assertThat(fetchedEur.path("starting_amount_cents").asLong()).isEqualTo(25_000L);
            assertThat(fetchedEur.path("currency_code").asString()).isEqualTo("EUR");

            // Omitted currency_code defaults to USD
            HttpResponse<String> createDefaultResp = sendRequest("POST", "/lots", """
                    {
                      "sku_id": "%s",
                      "seller_dealer_id": "%s",
                      "title": "QPerf Default USD Lot",
                      "starting_amount_cents": 15000,
                      "close_time": "%s"
                    }
                    """.formatted(skuUuid(2), DEALER_ID, closeTime), dealerToken);
            assertThat(createDefaultResp.statusCode()).isEqualTo(201);
            JsonNode createdUsd = jsonMapper.readTree(createDefaultResp.body());
            createdLotIds.add(UUID.fromString(createdUsd.path("id").asString()));
            assertThat(createdUsd.path("starting_amount_cents").asLong()).isEqualTo(15_000L);
            assertThat(createdUsd.path("currency_code").asString()).isEqualTo("USD");

            // Unsupported currency 'BTC' -> 400 ProblemDetail
            HttpResponse<String> badCurrencyResp = sendRequest("POST", "/lots", """
                    {
                      "sku_id": "%s",
                      "seller_dealer_id": "%s",
                      "title": "Unsupported BTC Lot",
                      "starting_amount_cents": 15000,
                      "currency_code": "BTC",
                      "close_time": "%s"
                    }
                    """.formatted(skuUuid(3), DEALER_ID, closeTime), dealerToken);

            JsonNode problem = assertProblemDetail(badCurrencyResp, 400, "VALIDATION_ERROR", "/lots");
            assertThat(problem.path("details"))
                    .anySatisfy(err -> assertThat(err.path("field").asString()).isEqualTo("currency_code"));
        } finally {
            if (!createdLotIds.isEmpty()) {
                try (Connection conn = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                     PreparedStatement ps = conn.prepareStatement("DELETE FROM lots WHERE id = ?")) {
                    for (UUID id : createdLotIds) {
                        ps.setObject(1, id);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }
        }
    }

    private record PlanNode(String nodeType, String indexName) {
    }

    private List<PlanNode> parsePlanNodes(String explainJson) throws IOException {
        JsonNode root = jsonMapper.readTree(explainJson);
        assertThat(root.isArray()).isTrue();
        assertThat(root).isNotEmpty();
        JsonNode planRoot = root.get(0).path("Plan");
        List<PlanNode> nodes = new ArrayList<>();
        collectPlanNodes(planRoot, nodes);
        return nodes;
    }

    private static void collectPlanNodes(JsonNode node, List<PlanNode> out) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return;
        }
        String nodeType = node.path("Node Type").asString(null);
        String indexName = node.path("Index Name").asString(null);
        if (nodeType != null) {
            out.add(new PlanNode(nodeType, indexName));
        }
        JsonNode children = node.path("Plans");
        if (children.isArray()) {
            for (JsonNode child : children) {
                collectPlanNodes(child, out);
            }
        }
    }

    private JsonNode assertProblemDetail(
            HttpResponse<String> response,
            int expectedStatus,
            String expectedCode,
            String expectedInstance
    ) {
        assertThat(response.statusCode()).isEqualTo(expectedStatus);
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        assertThat(contentType).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);

        String headerRequestId = response.headers().firstValue(RequestIdFilter.REQUEST_ID_HEADER).orElse("");
        assertThat(headerRequestId).isNotBlank();

        JsonNode problem = jsonMapper.readTree(response.body());
        assertThat(problem.path("type").asString()).startsWith("urn:flashdrop:error:");
        assertThat(problem.path("title").asString()).isNotBlank();
        assertThat(problem.path("status").asInt()).isEqualTo(expectedStatus);
        assertThat(problem.path("detail").asString()).isNotBlank();
        assertThat(problem.path("instance").asString()).isEqualTo(expectedInstance);
        assertThat(problem.path("code").asString()).isEqualTo(expectedCode);
        assertThat(problem.path("message").asString()).isNotBlank();
        assertThat(problem.path("request_id").asString()).isEqualTo(headerRequestId);
        assertThat(problem.has("details")).isTrue();
        return problem;
    }

    private String login(String email, String password) throws IOException, InterruptedException {
        HttpResponse<String> resp = sendRequest("POST", "/auth/login", """
                {"email": "%s", "password": "%s"}
                """.formatted(email, password), null);
        assertThat(resp.statusCode()).isEqualTo(200);
        return jsonMapper.readTree(resp.body()).path("access_token").asString();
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

    private static void insertDealer(
            PreparedStatement ps,
            UUID id,
            String name,
            String email,
            String passwordHash,
            String role
    ) throws SQLException {
        ps.setObject(1, id);
        ps.setString(2, name);
        ps.setString(3, email);
        ps.setString(4, passwordHash);
        ps.setString(5, role);
        ps.executeUpdate();
    }

    private static UUID skuUuid(int seq) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5")
                    .digest(("sku-" + seq).getBytes(StandardCharsets.UTF_8));
            ByteBuffer bb = ByteBuffer.wrap(digest);
            return new UUID(bb.getLong(), bb.getLong());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static UUID lotUuid(int seq) {
        return UUID.fromString(String.format("22222222-2222-4222-8222-%012x", seq));
    }
}
