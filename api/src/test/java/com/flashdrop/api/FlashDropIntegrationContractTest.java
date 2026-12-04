package com.flashdrop.api;

import com.flashdrop.api.config.RequestIdFilter;
import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.JwtService;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestClockConfig.class)
class FlashDropIntegrationContractTest {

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
    private Clock injectedClock;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private TenantTransactionTemplate tenantTransactionTemplate;

    private static final AuthenticatedPrincipal ADMIN_PRINCIPAL =
            new AuthenticatedPrincipal(UUID.randomUUID(), Role.ADMIN);

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private String adminToken;

    @BeforeEach
    void setUp() {
        mutableClock.set(TestClockConfig.DEFAULT_INITIAL_INSTANT);
        adminToken = jwtService.mintAccessToken(ADMIN_PRINCIPAL.dealerId(), Role.ADMIN);
        tenantTransactionTemplate.executeWithPrincipal(ADMIN_PRINCIPAL, false, () -> {
            jdbcClient.sql("DELETE FROM refresh_tokens").update();
            jdbcClient.sql("DELETE FROM bids").update();
            jdbcClient.sql("DELETE FROM reservation_items").update();
            jdbcClient.sql("DELETE FROM reservations").update();
            jdbcClient.sql("DELETE FROM lots").update();
            jdbcClient.sql("DELETE FROM inventory_items").update();
            jdbcClient.sql("DELETE FROM dealers").update();
            return null;
        });
    }

    @Test
    void readinessProbeConfirmsPostgresAndRedisContainersUpAndClockOverridden() throws Exception {
        assertThat(injectedClock).isSameAs(mutableClock);

        HttpResponse<String> liveResponse = getUnauthenticated("/health/live");
        assertThat(liveResponse.statusCode()).isEqualTo(200);
        JsonNode liveBody = jsonMapper.readTree(liveResponse.body());
        assertThat(liveBody.path("status").asString()).isEqualTo("UP");

        HttpResponse<String> readyResponse = getUnauthenticated("/health/ready");
        assertThat(readyResponse.statusCode()).isEqualTo(200);

        JsonNode body = jsonMapper.readTree(readyResponse.body());
        assertThat(body.path("status").asString()).isEqualTo("UP");
        assertThat(body.path("components").path("db").path("status").asString()).isEqualTo("UP");
        assertThat(body.path("components").path("redis").path("status").asString()).isEqualTo("UP");

        HttpResponse<String> unauthLots = getUnauthenticated("/lots");
        assertErrorResponse(unauthLots, 401, "UNAUTHORIZED");
    }

    @Test
    void happyPathCreateAndFetchDealerInventoryAndLotPersistExactPinnedClockInstant() throws Exception {
        Instant pinned = Instant.parse("2026-12-01T12:00:00Z");
        mutableClock.set(pinned);

        // 1. Dealer create + fetch + DB persisted created_at check
        HttpResponse<String> dealerCreateResp = postJson("/dealers", """
                {
                  "name": "Velocity Motors",
                  "email": "velocity@example.com"
                }
                """);
        assertThat(dealerCreateResp.statusCode()).isEqualTo(201);
        String dealerLocation = dealerCreateResp.headers().firstValue("Location").orElseThrow();
        assertThat(dealerLocation).startsWith("/dealers/");
        UUID dealerId = UUID.fromString(dealerLocation.substring("/dealers/".length()));

        JsonNode dealerCreated = jsonMapper.readTree(dealerCreateResp.body());
        assertThat(dealerCreated.path("id").asString()).isEqualTo(dealerId.toString());
        assertThat(dealerCreated.path("name").asString()).isEqualTo("Velocity Motors");
        assertThat(dealerCreated.path("email").asString()).isEqualTo("velocity@example.com");
        assertThat(dealerCreated.path("status").asString()).isEqualTo("ACTIVE");
        assertThat(Instant.parse(dealerCreated.path("created_at").asString())).isEqualTo(pinned);
        assertThat(Instant.parse(dealerCreated.path("updated_at").asString())).isEqualTo(pinned);

        HttpResponse<String> dealerGetResp = get(dealerLocation);
        assertThat(dealerGetResp.statusCode()).isEqualTo(200);
        JsonNode dealerFetched = jsonMapper.readTree(dealerGetResp.body());
        assertThat(dealerFetched.path("id").asString()).isEqualTo(dealerId.toString());
        assertThat(Instant.parse(dealerFetched.path("created_at").asString())).isEqualTo(pinned);

        Instant dealerDbCreatedAt = tenantTransactionTemplate.executeWithPrincipal(
                ADMIN_PRINCIPAL,
                true,
                () -> jdbcClient.sql("SELECT created_at FROM dealers WHERE id = :id")
                        .param("id", dealerId)
                        .query(OffsetDateTime.class)
                        .single()
                        .toInstant()
        );
        assertThat(dealerDbCreatedAt).isEqualTo(pinned);

        // 2. Inventory create + fetch + DB persisted created_at check
        HttpResponse<String> invCreateResp = postJson("/inventory", """
                {
                  "sku_code": "SKU-GT3-001",
                  "name": "Porsche GT3 Titanium Exhaust",
                  "unit_price_cents": 325000,
                  "total_qty": 10,
                  "available_qty": 8
                }
                """);
        assertThat(invCreateResp.statusCode()).isEqualTo(201);
        String invLocation = invCreateResp.headers().firstValue("Location").orElseThrow();
        assertThat(invLocation).startsWith("/inventory/");
        UUID skuId = UUID.fromString(invLocation.substring("/inventory/".length()));

        JsonNode invCreated = jsonMapper.readTree(invCreateResp.body());
        assertThat(invCreated.path("sku_id").asString()).isEqualTo(skuId.toString());
        assertThat(invCreated.path("sku_code").asString()).isEqualTo("SKU-GT3-001");
        assertThat(invCreated.path("total_qty").asInt()).isEqualTo(10);
        assertThat(invCreated.path("available_qty").asInt()).isEqualTo(8);
        assertThat(Instant.parse(invCreated.path("created_at").asString())).isEqualTo(pinned);
        assertThat(Instant.parse(invCreated.path("updated_at").asString())).isEqualTo(pinned);

        HttpResponse<String> invGetResp = get(invLocation);
        assertThat(invGetResp.statusCode()).isEqualTo(200);
        JsonNode invFetched = jsonMapper.readTree(invGetResp.body());
        assertThat(invFetched.path("sku_id").asString()).isEqualTo(skuId.toString());
        assertThat(Instant.parse(invFetched.path("created_at").asString())).isEqualTo(pinned);

        Instant invDbCreatedAt = jdbcClient.sql("SELECT created_at FROM inventory_items WHERE sku_id = :skuId")
                .param("skuId", skuId)
                .query(OffsetDateTime.class)
                .single()
                .toInstant();
        assertThat(invDbCreatedAt).isEqualTo(pinned);

        // 3. Lot create + fetch + DB persisted created_at check
        String closeTime = "2026-12-01T12:30:00Z";
        HttpResponse<String> lotCreateResp = postJson("/lots", """
                {
                  "sku_id": "%s",
                  "title": "Lot 01 - GT3 Exhaust Drop",
                  "description": "Factory sealed titanium unit",
                  "starting_amount_cents": 150000,
                  "min_increment_cents": 500,
                  "close_time": "%s"
                }
                """.formatted(skuId, closeTime));
        assertThat(lotCreateResp.statusCode()).isEqualTo(201);
        String lotLocation = lotCreateResp.headers().firstValue("Location").orElseThrow();
        assertThat(lotLocation).startsWith("/lots/");
        UUID lotId = UUID.fromString(lotLocation.substring("/lots/".length()));

        JsonNode lotCreated = jsonMapper.readTree(lotCreateResp.body());
        assertThat(lotCreated.path("id").asString()).isEqualTo(lotId.toString());
        assertThat(lotCreated.path("sku_id").asString()).isEqualTo(skuId.toString());
        assertThat(lotCreated.path("starting_amount_cents").asLong()).isEqualTo(150000L);
        assertThat(lotCreated.path("currency_code").asString()).isEqualTo("USD");
        assertThat(lotCreated.path("status").asString()).isEqualTo("OPEN");
        assertThat(Instant.parse(lotCreated.path("close_time").asString())).isEqualTo(Instant.parse(closeTime));
        assertThat(Instant.parse(lotCreated.path("created_at").asString())).isEqualTo(pinned);
        assertThat(Instant.parse(lotCreated.path("updated_at").asString())).isEqualTo(pinned);

        HttpResponse<String> lotGetResp = get(lotLocation);
        assertThat(lotGetResp.statusCode()).isEqualTo(200);
        JsonNode lotFetched = jsonMapper.readTree(lotGetResp.body());
        assertThat(lotFetched.path("id").asString()).isEqualTo(lotId.toString());
        assertThat(Instant.parse(lotFetched.path("created_at").asString())).isEqualTo(pinned);

        Instant lotDbCreatedAt = jdbcClient.sql("SELECT created_at FROM lots WHERE id = :id")
                .param("id", lotId)
                .query(OffsetDateTime.class)
                .single()
                .toInstant();
        assertThat(lotDbCreatedAt).isEqualTo(pinned);
    }

    @Test
    void clockDeterminismLotCloseTimeTransitionsFromValidToInvalidWithoutSleep() throws Exception {
        Instant initialTime = Instant.parse("2026-12-01T12:00:00Z");
        mutableClock.set(initialTime);

        String lotPayload = """
                {
                  "title": "Clock Determinism Lot",
                  "starting_amount_cents": 50000,
                  "close_time": "2026-12-01T12:05:00Z"
                }
                """;

        HttpResponse<String> firstAttempt = postJson("/lots", lotPayload);
        assertThat(firstAttempt.statusCode()).isEqualTo(201);
        JsonNode created = jsonMapper.readTree(firstAttempt.body());
        assertThat(Instant.parse(created.path("created_at").asString())).isEqualTo(initialTime);
        assertThat(Instant.parse(created.path("close_time").asString()))
                .isEqualTo(Instant.parse("2026-12-01T12:05:00Z"));

        mutableClock.advance(Duration.ofMinutes(6));

        HttpResponse<String> secondAttempt = postJson("/lots", lotPayload);
        JsonNode error = assertErrorResponse(secondAttempt, 400, "INVALID_CLOSE_TIME");
        assertThat(error.path("details").isArray()).isTrue();
        assertThat(error.path("details").get(0).path("field").asString()).isEqualTo("close_time");
    }

    @Test
    void duplicateDealerEmailReturns409WithCleanErrorEnvelope() throws Exception {
        String payload = """
                {
                  "name": "Apex Dealers",
                  "email": "dup@example.com"
                }
                """;

        HttpResponse<String> first = postJson("/dealers", payload);
        assertThat(first.statusCode()).isEqualTo(201);

        HttpResponse<String> duplicate = postJson("/dealers", """
                {
                  "name": "Apex Dealers Clone",
                  "email": "dup@example.com"
                }
                """);
        assertErrorResponse(duplicate, 409, "CONFLICT");
    }

    @Test
    void negativeStockReturns400WithCleanErrorEnvelope() throws Exception {
        HttpResponse<String> negAvailable = postJson("/inventory", """
                {
                  "sku_code": "SKU-NEG-AVAIL",
                  "name": "Negative Available Stock",
                  "unit_price_cents": 1000,
                  "available_qty": -1
                }
                """);
        JsonNode negAvailBody = assertErrorResponse(negAvailable, 400, "VALIDATION_ERROR");
        assertThat(negAvailBody.path("details").get(0).path("field").asString()).isEqualTo("available_qty");

        HttpResponse<String> negTotal = postJson("/inventory", """
                {
                  "sku_code": "SKU-NEG-TOTAL",
                  "name": "Negative Total Stock",
                  "unit_price_cents": 1000,
                  "total_qty": -1,
                  "available_qty": 0
                }
                """);
        JsonNode negTotalBody = assertErrorResponse(negTotal, 400, "VALIDATION_ERROR");
        assertThat(negTotalBody.path("details"))
                .anySatisfy(item -> assertThat(item.path("field").asString()).isEqualTo("total_qty"));
    }

    @Test
    void missingLotReturns404WithCleanErrorEnvelope() throws Exception {
        UUID missingId = UUID.randomUUID();
        HttpResponse<String> response = get("/lots/" + missingId);
        JsonNode error = assertErrorResponse(response, 404, "NOT_FOUND");
        assertThat(error.path("details").path("resource").asString()).isEqualTo("lot");
        assertThat(error.path("details").path("id").asString()).isEqualTo(missingId.toString());
    }

    private JsonNode assertErrorResponse(
            HttpResponse<String> response,
            int expectedStatus,
            String expectedCode
    ) {
        assertThat(response.statusCode()).isEqualTo(expectedStatus);

        String contentType = response.headers().firstValue("Content-Type").orElse("");
        assertThat(contentType).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);

        String headerRequestId = response.headers().firstValue(RequestIdFilter.REQUEST_ID_HEADER).orElse("");
        assertThat(headerRequestId).isNotBlank();

        String rawBody = response.body();
        assertThat(rawBody)
                .doesNotContain("stackTrace")
                .doesNotContain("stack_trace")
                .doesNotContain("\"trace\"")
                .doesNotContain("Exception")
                .doesNotContain("java.lang")
                .doesNotContain("org.springframework")
                .doesNotContain("com.flashdrop.api.")
                .doesNotContain("\tat ");

        JsonNode json = jsonMapper.readTree(rawBody);
        assertThat(json.has("trace")).isFalse();
        assertThat(json.has("stackTrace")).isFalse();
        assertThat(json.has("stack_trace")).isFalse();
        assertThat(json.has("exception")).isFalse();

        assertThat(json.path("code").asString()).isEqualTo(expectedCode);
        assertThat(json.path("message").asString()).isNotBlank();
        assertThat(json.path("request_id").asString())
                .isNotBlank()
                .isEqualTo(headerRequestId);

        return json;
    }

    private HttpResponse<String> postJson(String path, String jsonBody) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("Authorization", "Bearer " + adminToken)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + adminToken)
                .GET()
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> getUnauthenticated(String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .GET()
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
