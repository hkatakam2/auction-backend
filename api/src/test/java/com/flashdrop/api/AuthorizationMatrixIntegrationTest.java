package com.flashdrop.api;

import com.flashdrop.api.config.RequestIdFilter;
import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.PasswordHasher;
import com.flashdrop.api.security.Role;
import com.flashdrop.api.security.TenantTransactionTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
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
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestClockConfig.class)
class AuthorizationMatrixIntegrationTest {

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

    enum Actor {
        MISSING_JWT,
        TAMPERED_JWT,
        DEALER_A,
        DEALER_B,
        SUPPORT_READONLY,
        ADMIN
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
    private static final AtomicInteger UNIQUE_COUNTER = new AtomicInteger(1);

    private static boolean fixtureInitialized;
    private static UUID dealerAId;
    private static UUID dealerBId;
    private static UUID skuId;
    private static UUID lotId;
    private static UUID resAId;
    private static UUID resBId;
    private static String dealerAToken;
    private static String dealerBToken;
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

        dealerAId = seedDealer("matrix-dealer-a@example.com", "Dealer A", "pass-dealer-a", "DEALER");
        dealerBId = seedDealer("matrix-dealer-b@example.com", "Dealer B", "pass-dealer-b", "DEALER");
        seedDealer("matrix-support@example.com", "Support User", "pass-support", "SUPPORT_READONLY");
        seedDealer("matrix-admin@example.com", "Admin User", "pass-admin", "ADMIN");

        dealerAToken = login("matrix-dealer-a@example.com", "pass-dealer-a");
        dealerBToken = login("matrix-dealer-b@example.com", "pass-dealer-b");
        supportToken = login("matrix-support@example.com", "pass-support");
        adminToken = login("matrix-admin@example.com", "pass-admin");
        tamperedToken = tamperSignature(dealerAToken);

        skuId = seedInventory("SKU-MATRIX-001");
        lotId = seedLot(skuId, dealerAId, "Matrix Seed Lot", PINNED_INSTANT.plus(Duration.ofHours(2)));
        resAId = seedReservation(dealerAId, skuId, 1, "seed-res-a");
        resBId = seedReservation(dealerBId, skuId, 1, "seed-res-b");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("authorizationMatrix")
    void enforcesAuthorizationMatrixAcrossAllEndpointsAndRoles(
            String caseName,
            Actor actor,
            String method,
            String pathTemplate,
            String bodyTemplate,
            int expectedStatus,
            String expectedProblemCode
    ) throws IOException, InterruptedException {
        int unique = UNIQUE_COUNTER.getAndIncrement();
        String path = resolvePlaceholders(pathTemplate, unique);
        String body = bodyTemplate != null ? resolvePlaceholders(bodyTemplate, unique) : null;
        String token = tokenFor(actor);

        HttpResponse<String> response = sendRequest(method, path, body, token);
        assertThat(response.statusCode())
                .as("Case [%s] %s %s as %s", caseName, method, path, actor)
                .isEqualTo(expectedStatus);

        if (expectedStatus >= 400) {
            assertThat(expectedProblemCode).isNotBlank();
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            assertThat(contentType).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);

            String headerRequestId = response.headers().firstValue(RequestIdFilter.REQUEST_ID_HEADER).orElse("");
            assertThat(headerRequestId).isNotBlank();

            JsonNode problem = jsonMapper.readTree(response.body());
            assertThat(problem.path("code").asString()).isEqualTo(expectedProblemCode);
            assertThat(problem.path("request_id").asString()).isEqualTo(headerRequestId);
        }
    }

    static Stream<Arguments> authorizationMatrix() {
        String validDealerPayload = """
                {
                  "name": "Matrix Created {unique}",
                  "email": "created-{unique}@example.com",
                  "password": "secret-password",
                  "role": "DEALER"
                }
                """;
        String validInventoryPayload = """
                {
                  "sku_code": "SKU-MAT-{unique}",
                  "name": "Matrix Watch {unique}",
                  "unit_price_cents": 25000,
                  "total_qty": 100,
                  "available_qty": 100
                }
                """;
        String lotDealerAPayload = """
                {
                  "sku_id": "{skuId}",
                  "seller_dealer_id": "{dealerAId}",
                  "title": "Lot A {unique}",
                  "starting_amount_cents": 15000,
                  "close_time": "{closeTime}"
                }
                """;
        String lotDealerBPayload = """
                {
                  "sku_id": "{skuId}",
                  "seller_dealer_id": "{dealerBId}",
                  "title": "Lot B {unique}",
                  "starting_amount_cents": 15000,
                  "close_time": "{closeTime}"
                }
                """;
        String lotMissingSellerPayload = """
                {
                  "sku_id": "{skuId}",
                  "title": "Lot Missing Seller {unique}",
                  "starting_amount_cents": 15000,
                  "close_time": "{closeTime}"
                }
                """;
        String resDefaultDealerPayload = """
                {
                  "idempotency_key": "idem-mat-{unique}",
                  "items": [{"sku_id": "{skuId}", "quantity": 1}]
                }
                """;
        String resForDealerAPayload = """
                {
                  "dealer_id": "{dealerAId}",
                  "idempotency_key": "idem-mat-{unique}",
                  "items": [{"sku_id": "{skuId}", "quantity": 1}]
                }
                """;
        String resForDealerBPayload = """
                {
                  "dealer_id": "{dealerBId}",
                  "idempotency_key": "idem-mat-{unique}",
                  "items": [{"sku_id": "{skuId}", "quantity": 1}]
                }
                """;

        return Stream.of(
                // Public health probes
                Arguments.of("GET /health/live as MISSING_JWT -> 200", Actor.MISSING_JWT, "GET", "/health/live", null, 200, null),
                Arguments.of("GET /health/live as TAMPERED_JWT -> 200", Actor.TAMPERED_JWT, "GET", "/health/live", null, 200, null),
                Arguments.of("GET /health/live as DEALER_A -> 200", Actor.DEALER_A, "GET", "/health/live", null, 200, null),
                Arguments.of("GET /health/live as SUPPORT_READONLY -> 200", Actor.SUPPORT_READONLY, "GET", "/health/live", null, 200, null),
                Arguments.of("GET /health/live as ADMIN -> 200", Actor.ADMIN, "GET", "/health/live", null, 200, null),

                Arguments.of("GET /health/ready as MISSING_JWT -> 200", Actor.MISSING_JWT, "GET", "/health/ready", null, 200, null),
                Arguments.of("GET /health/ready as TAMPERED_JWT -> 200", Actor.TAMPERED_JWT, "GET", "/health/ready", null, 200, null),
                Arguments.of("GET /health/ready as DEALER_A -> 200", Actor.DEALER_A, "GET", "/health/ready", null, 200, null),
                Arguments.of("GET /health/ready as SUPPORT_READONLY -> 200", Actor.SUPPORT_READONLY, "GET", "/health/ready", null, 200, null),
                Arguments.of("GET /health/ready as ADMIN -> 200", Actor.ADMIN, "GET", "/health/ready", null, 200, null),

                // POST /dealers
                Arguments.of("POST /dealers as MISSING_JWT -> 401", Actor.MISSING_JWT, "POST", "/dealers", validDealerPayload, 401, "UNAUTHORIZED"),
                Arguments.of("POST /dealers as TAMPERED_JWT -> 401", Actor.TAMPERED_JWT, "POST", "/dealers", validDealerPayload, 401, "INVALID_TOKEN"),
                Arguments.of("POST /dealers as DEALER_A -> 403", Actor.DEALER_A, "POST", "/dealers", validDealerPayload, 403, "FORBIDDEN"),
                Arguments.of("POST /dealers as DEALER_B -> 403", Actor.DEALER_B, "POST", "/dealers", validDealerPayload, 403, "FORBIDDEN"),
                Arguments.of("POST /dealers as SUPPORT_READONLY -> 403", Actor.SUPPORT_READONLY, "POST", "/dealers", validDealerPayload, 403, "FORBIDDEN"),
                Arguments.of("POST /dealers as ADMIN -> 201", Actor.ADMIN, "POST", "/dealers", validDealerPayload, 201, null),

                // GET /dealers
                Arguments.of("GET /dealers as MISSING_JWT -> 401", Actor.MISSING_JWT, "GET", "/dealers", null, 401, "UNAUTHORIZED"),
                Arguments.of("GET /dealers as TAMPERED_JWT -> 401", Actor.TAMPERED_JWT, "GET", "/dealers", null, 401, "INVALID_TOKEN"),
                Arguments.of("GET /dealers as DEALER_A -> 403", Actor.DEALER_A, "GET", "/dealers", null, 403, "FORBIDDEN"),
                Arguments.of("GET /dealers as DEALER_B -> 403", Actor.DEALER_B, "GET", "/dealers", null, 403, "FORBIDDEN"),
                Arguments.of("GET /dealers as SUPPORT_READONLY -> 200", Actor.SUPPORT_READONLY, "GET", "/dealers", null, 200, null),
                Arguments.of("GET /dealers as ADMIN -> 200", Actor.ADMIN, "GET", "/dealers", null, 200, null),

                // GET /dealers/{dealerAId}
                Arguments.of("GET /dealers/{dealerA} as MISSING_JWT -> 401", Actor.MISSING_JWT, "GET", "/dealers/{dealerAId}", null, 401, "UNAUTHORIZED"),
                Arguments.of("GET /dealers/{dealerA} as TAMPERED_JWT -> 401", Actor.TAMPERED_JWT, "GET", "/dealers/{dealerAId}", null, 401, "INVALID_TOKEN"),
                Arguments.of("GET /dealers/{dealerA} as DEALER_A -> 200", Actor.DEALER_A, "GET", "/dealers/{dealerAId}", null, 200, null),
                Arguments.of("GET /dealers/{dealerA} as DEALER_B -> 403", Actor.DEALER_B, "GET", "/dealers/{dealerAId}", null, 403, "FORBIDDEN"),
                Arguments.of("GET /dealers/{dealerA} as SUPPORT_READONLY -> 200", Actor.SUPPORT_READONLY, "GET", "/dealers/{dealerAId}", null, 200, null),
                Arguments.of("GET /dealers/{dealerA} as ADMIN -> 200", Actor.ADMIN, "GET", "/dealers/{dealerAId}", null, 200, null),

                // GET /dealers/{dealerBId}
                Arguments.of("GET /dealers/{dealerB} as MISSING_JWT -> 401", Actor.MISSING_JWT, "GET", "/dealers/{dealerBId}", null, 401, "UNAUTHORIZED"),
                Arguments.of("GET /dealers/{dealerB} as TAMPERED_JWT -> 401", Actor.TAMPERED_JWT, "GET", "/dealers/{dealerBId}", null, 401, "INVALID_TOKEN"),
                Arguments.of("GET /dealers/{dealerB} as DEALER_A -> 403", Actor.DEALER_A, "GET", "/dealers/{dealerBId}", null, 403, "FORBIDDEN"),
                Arguments.of("GET /dealers/{dealerB} as DEALER_B -> 200", Actor.DEALER_B, "GET", "/dealers/{dealerBId}", null, 200, null),
                Arguments.of("GET /dealers/{dealerB} as SUPPORT_READONLY -> 200", Actor.SUPPORT_READONLY, "GET", "/dealers/{dealerBId}", null, 200, null),
                Arguments.of("GET /dealers/{dealerB} as ADMIN -> 200", Actor.ADMIN, "GET", "/dealers/{dealerBId}", null, 200, null),

                // POST /inventory
                Arguments.of("POST /inventory as MISSING_JWT -> 401", Actor.MISSING_JWT, "POST", "/inventory", validInventoryPayload, 401, "UNAUTHORIZED"),
                Arguments.of("POST /inventory as TAMPERED_JWT -> 401", Actor.TAMPERED_JWT, "POST", "/inventory", validInventoryPayload, 401, "INVALID_TOKEN"),
                Arguments.of("POST /inventory as DEALER_A -> 403", Actor.DEALER_A, "POST", "/inventory", validInventoryPayload, 403, "FORBIDDEN"),
                Arguments.of("POST /inventory as DEALER_B -> 403", Actor.DEALER_B, "POST", "/inventory", validInventoryPayload, 403, "FORBIDDEN"),
                Arguments.of("POST /inventory as SUPPORT_READONLY -> 403", Actor.SUPPORT_READONLY, "POST", "/inventory", validInventoryPayload, 403, "FORBIDDEN"),
                Arguments.of("POST /inventory as ADMIN -> 201", Actor.ADMIN, "POST", "/inventory", validInventoryPayload, 201, null),

                // GET /inventory
                Arguments.of("GET /inventory as MISSING_JWT -> 401", Actor.MISSING_JWT, "GET", "/inventory", null, 401, "UNAUTHORIZED"),
                Arguments.of("GET /inventory as TAMPERED_JWT -> 401", Actor.TAMPERED_JWT, "GET", "/inventory", null, 401, "INVALID_TOKEN"),
                Arguments.of("GET /inventory as DEALER_A -> 403", Actor.DEALER_A, "GET", "/inventory", null, 403, "FORBIDDEN"),
                Arguments.of("GET /inventory as DEALER_B -> 403", Actor.DEALER_B, "GET", "/inventory", null, 403, "FORBIDDEN"),
                Arguments.of("GET /inventory as SUPPORT_READONLY -> 200", Actor.SUPPORT_READONLY, "GET", "/inventory", null, 200, null),
                Arguments.of("GET /inventory as ADMIN -> 200", Actor.ADMIN, "GET", "/inventory", null, 200, null),

                // GET /inventory/{skuId}
                Arguments.of("GET /inventory/{skuId} as MISSING_JWT -> 401", Actor.MISSING_JWT, "GET", "/inventory/{skuId}", null, 401, "UNAUTHORIZED"),
                Arguments.of("GET /inventory/{skuId} as TAMPERED_JWT -> 401", Actor.TAMPERED_JWT, "GET", "/inventory/{skuId}", null, 401, "INVALID_TOKEN"),
                Arguments.of("GET /inventory/{skuId} as DEALER_A -> 200", Actor.DEALER_A, "GET", "/inventory/{skuId}", null, 200, null),
                Arguments.of("GET /inventory/{skuId} as DEALER_B -> 200", Actor.DEALER_B, "GET", "/inventory/{skuId}", null, 200, null),
                Arguments.of("GET /inventory/{skuId} as SUPPORT_READONLY -> 200", Actor.SUPPORT_READONLY, "GET", "/inventory/{skuId}", null, 200, null),
                Arguments.of("GET /inventory/{skuId} as ADMIN -> 200", Actor.ADMIN, "GET", "/inventory/{skuId}", null, 200, null),

                // POST /lots
                Arguments.of("POST /lots as MISSING_JWT -> 401", Actor.MISSING_JWT, "POST", "/lots", lotDealerAPayload, 401, "UNAUTHORIZED"),
                Arguments.of("POST /lots as TAMPERED_JWT -> 401", Actor.TAMPERED_JWT, "POST", "/lots", lotDealerAPayload, 401, "INVALID_TOKEN"),
                Arguments.of("POST /lots as DEALER_A own seller_dealer_id -> 201", Actor.DEALER_A, "POST", "/lots", lotDealerAPayload, 201, null),
                Arguments.of("POST /lots as DEALER_A spoofing dealerB -> 403", Actor.DEALER_A, "POST", "/lots", lotDealerBPayload, 403, "FORBIDDEN"),
                Arguments.of("POST /lots as DEALER_A missing seller_dealer_id -> 403", Actor.DEALER_A, "POST", "/lots", lotMissingSellerPayload, 403, "FORBIDDEN"),
                Arguments.of("POST /lots as DEALER_B own seller_dealer_id -> 201", Actor.DEALER_B, "POST", "/lots", lotDealerBPayload, 201, null),
                Arguments.of("POST /lots as SUPPORT_READONLY -> 403", Actor.SUPPORT_READONLY, "POST", "/lots", lotDealerAPayload, 403, "FORBIDDEN"),
                Arguments.of("POST /lots as ADMIN for dealerB -> 201", Actor.ADMIN, "POST", "/lots", lotDealerBPayload, 201, null),

                // GET /lots
                Arguments.of("GET /lots as MISSING_JWT -> 401", Actor.MISSING_JWT, "GET", "/lots", null, 401, "UNAUTHORIZED"),
                Arguments.of("GET /lots as TAMPERED_JWT -> 401", Actor.TAMPERED_JWT, "GET", "/lots", null, 401, "INVALID_TOKEN"),
                Arguments.of("GET /lots as DEALER_A -> 200", Actor.DEALER_A, "GET", "/lots", null, 200, null),
                Arguments.of("GET /lots as DEALER_B -> 200", Actor.DEALER_B, "GET", "/lots", null, 200, null),
                Arguments.of("GET /lots as SUPPORT_READONLY -> 200", Actor.SUPPORT_READONLY, "GET", "/lots", null, 200, null),
                Arguments.of("GET /lots as ADMIN -> 200", Actor.ADMIN, "GET", "/lots", null, 200, null),

                // GET /lots/{lotId}
                Arguments.of("GET /lots/{lotId} as MISSING_JWT -> 401", Actor.MISSING_JWT, "GET", "/lots/{lotId}", null, 401, "UNAUTHORIZED"),
                Arguments.of("GET /lots/{lotId} as TAMPERED_JWT -> 401", Actor.TAMPERED_JWT, "GET", "/lots/{lotId}", null, 401, "INVALID_TOKEN"),
                Arguments.of("GET /lots/{lotId} as DEALER_A -> 200", Actor.DEALER_A, "GET", "/lots/{lotId}", null, 200, null),
                Arguments.of("GET /lots/{lotId} as DEALER_B -> 200", Actor.DEALER_B, "GET", "/lots/{lotId}", null, 200, null),
                Arguments.of("GET /lots/{lotId} as SUPPORT_READONLY -> 200", Actor.SUPPORT_READONLY, "GET", "/lots/{lotId}", null, 200, null),
                Arguments.of("GET /lots/{lotId} as ADMIN -> 200", Actor.ADMIN, "GET", "/lots/{lotId}", null, 200, null),

                // POST /reservations
                Arguments.of("POST /reservations as MISSING_JWT -> 401", Actor.MISSING_JWT, "POST", "/reservations", resDefaultDealerPayload, 401, "UNAUTHORIZED"),
                Arguments.of("POST /reservations as TAMPERED_JWT -> 401", Actor.TAMPERED_JWT, "POST", "/reservations", resDefaultDealerPayload, 401, "INVALID_TOKEN"),
                Arguments.of("POST /reservations as DEALER_A own -> 201", Actor.DEALER_A, "POST", "/reservations", resDefaultDealerPayload, 201, null),
                Arguments.of("POST /reservations as DEALER_A spoofing dealerB -> 403", Actor.DEALER_A, "POST", "/reservations", resForDealerBPayload, 403, "FORBIDDEN"),
                Arguments.of("POST /reservations as DEALER_B own -> 201", Actor.DEALER_B, "POST", "/reservations", resDefaultDealerPayload, 201, null),
                Arguments.of("POST /reservations as SUPPORT_READONLY -> 403", Actor.SUPPORT_READONLY, "POST", "/reservations", resDefaultDealerPayload, 403, "FORBIDDEN"),
                Arguments.of("POST /reservations as ADMIN for dealerA -> 201", Actor.ADMIN, "POST", "/reservations", resForDealerAPayload, 201, null),

                // GET /reservations
                Arguments.of("GET /reservations as MISSING_JWT -> 401", Actor.MISSING_JWT, "GET", "/reservations", null, 401, "UNAUTHORIZED"),
                Arguments.of("GET /reservations as TAMPERED_JWT -> 401", Actor.TAMPERED_JWT, "GET", "/reservations", null, 401, "INVALID_TOKEN"),
                Arguments.of("GET /reservations as DEALER_A -> 403", Actor.DEALER_A, "GET", "/reservations", null, 403, "FORBIDDEN"),
                Arguments.of("GET /reservations as DEALER_B -> 403", Actor.DEALER_B, "GET", "/reservations", null, 403, "FORBIDDEN"),
                Arguments.of("GET /reservations as SUPPORT_READONLY -> 200", Actor.SUPPORT_READONLY, "GET", "/reservations", null, 200, null),
                Arguments.of("GET /reservations as ADMIN -> 200", Actor.ADMIN, "GET", "/reservations", null, 200, null),

                // GET /reservations/{resAId}
                Arguments.of("GET /reservations/{resA} as MISSING_JWT -> 401", Actor.MISSING_JWT, "GET", "/reservations/{resAId}", null, 401, "UNAUTHORIZED"),
                Arguments.of("GET /reservations/{resA} as TAMPERED_JWT -> 401", Actor.TAMPERED_JWT, "GET", "/reservations/{resAId}", null, 401, "INVALID_TOKEN"),
                Arguments.of("GET /reservations/{resA} as DEALER_A -> 200", Actor.DEALER_A, "GET", "/reservations/{resAId}", null, 200, null),
                Arguments.of("GET /reservations/{resA} as DEALER_B -> 404", Actor.DEALER_B, "GET", "/reservations/{resAId}", null, 404, "NOT_FOUND"),
                Arguments.of("GET /reservations/{resA} as SUPPORT_READONLY -> 200", Actor.SUPPORT_READONLY, "GET", "/reservations/{resAId}", null, 200, null),
                Arguments.of("GET /reservations/{resA} as ADMIN -> 200", Actor.ADMIN, "GET", "/reservations/{resAId}", null, 200, null),

                // GET /reservations/{resBId}
                Arguments.of("GET /reservations/{resB} as MISSING_JWT -> 401", Actor.MISSING_JWT, "GET", "/reservations/{resBId}", null, 401, "UNAUTHORIZED"),
                Arguments.of("GET /reservations/{resB} as TAMPERED_JWT -> 401", Actor.TAMPERED_JWT, "GET", "/reservations/{resBId}", null, 401, "INVALID_TOKEN"),
                Arguments.of("GET /reservations/{resB} as DEALER_A -> 404", Actor.DEALER_A, "GET", "/reservations/{resBId}", null, 404, "NOT_FOUND"),
                Arguments.of("GET /reservations/{resB} as DEALER_B -> 200", Actor.DEALER_B, "GET", "/reservations/{resBId}", null, 200, null),
                Arguments.of("GET /reservations/{resB} as SUPPORT_READONLY -> 200", Actor.SUPPORT_READONLY, "GET", "/reservations/{resBId}", null, 200, null),
                Arguments.of("GET /reservations/{resB} as ADMIN -> 200", Actor.ADMIN, "GET", "/reservations/{resBId}", null, 200, null)
        );
    }

    private String resolvePlaceholders(String template, int unique) {
        String closeTime = mutableClock.instant().plus(Duration.ofHours(2)).toString();
        return template
                .replace("{dealerAId}", dealerAId.toString())
                .replace("{dealerBId}", dealerBId.toString())
                .replace("{skuId}", skuId.toString())
                .replace("{lotId}", lotId.toString())
                .replace("{resAId}", resAId.toString())
                .replace("{resBId}", resBId.toString())
                .replace("{unique}", Integer.toString(unique))
                .replace("{closeTime}", closeTime);
    }

    private String tokenFor(Actor actor) {
        return switch (actor) {
            case MISSING_JWT -> null;
            case TAMPERED_JWT -> tamperedToken;
            case DEALER_A -> dealerAToken;
            case DEALER_B -> dealerBToken;
            case SUPPORT_READONLY -> supportToken;
            case ADMIN -> adminToken;
        };
    }

    private static String tamperSignature(String jwt) {
        String[] parts = jwt.split("\\.");
        assertThat(parts).hasSize(3);
        String sig = parts[2];
        char flipped = sig.charAt(0) == 'A' ? 'B' : 'A';
        return parts[0] + "." + parts[1] + "." + flipped + sig.substring(1);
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

    private UUID seedInventory(String skuCode) {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        jdbcClient.sql("""
                        INSERT INTO inventory_items (
                            sku_id, sku_code, name, unit_price_cents, total_qty,
                            available_qty, status, version, created_at, updated_at
                        )
                        VALUES (:skuId, :skuCode, 'Matrix Seed SKU', 10000, 500, 500, 'ACTIVE', 0, :now, :now)
                        """)
                .param("skuId", id)
                .param("skuCode", skuCode)
                .param("now", now)
                .update();
        return id;
    }

    private UUID seedLot(UUID lotSkuId, UUID sellerDealerId, String title, Instant closeTime) {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        jdbcClient.sql("""
                        INSERT INTO lots (
                            id, sku_id, seller_dealer_id, title, starting_amount_cents, currency_code,
                            min_increment_cents, status, close_time, version, created_at, updated_at
                        )
                        VALUES (:id, :skuId, :sellerDealerId, :title, 10000, 'USD', 100, 'OPEN', :closeTime, 0, :now, :now)
                        """)
                .param("id", id)
                .param("skuId", lotSkuId)
                .param("sellerDealerId", sellerDealerId)
                .param("title", title)
                .param("closeTime", OffsetDateTime.ofInstant(closeTime, ZoneOffset.UTC))
                .param("now", now)
                .update();
        return id;
    }

    private UUID seedReservation(UUID dealerId, UUID itemSkuId, int quantity, String idempotencyKey) {
        UUID reservationId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        OffsetDateTime expiresAt = OffsetDateTime.ofInstant(mutableClock.instant().plus(Duration.ofMinutes(10)), ZoneOffset.UTC);
        tenantTransactionTemplate.executeWithPrincipal(SEED_ADMIN_PRINCIPAL, false, () -> {
            jdbcClient.sql("""
                            INSERT INTO reservations (id, dealer_id, idempotency_key, status, expires_at, created_at, updated_at)
                            VALUES (:id, :dealerId, :idempotencyKey, 'HELD', :expiresAt, :now, :now)
                            """)
                    .param("id", reservationId)
                    .param("dealerId", dealerId)
                    .param("idempotencyKey", idempotencyKey)
                    .param("expiresAt", expiresAt)
                    .param("now", now)
                    .update();
            jdbcClient.sql("""
                            INSERT INTO reservation_items (reservation_id, sku_id, quantity, created_at)
                            VALUES (:reservationId, :skuId, :quantity, :now)
                            """)
                    .param("reservationId", reservationId)
                    .param("skuId", itemSkuId)
                    .param("quantity", quantity)
                    .param("now", now)
                    .update();
            return null;
        });
        return reservationId;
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
}
