package com.flashdrop.api;

import com.flashdrop.api.config.RequestIdFilter;
import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.PasswordHasher;
import com.flashdrop.api.security.RefreshTokenCodec;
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
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestClockConfig.class)
class Lab2AuthAndRbacIntegrationTest {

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
    private RefreshTokenCodec refreshTokenCodec;

    @Autowired
    private TenantTransactionTemplate tenantTransactionTemplate;

    private static final AuthenticatedPrincipal ADMIN_PRINCIPAL =
            new AuthenticatedPrincipal(UUID.randomUUID(), Role.ADMIN);

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @BeforeEach
    void setUp() {
        mutableClock.set(TestClockConfig.DEFAULT_INITIAL_INSTANT);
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
    void loginPersistsSha256TokenHashWith7DayTtlAndRejectsBadCredentials() throws Exception {
        Instant loginTime = Instant.parse("2026-12-01T12:00:00Z");
        mutableClock.set(loginTime);

        UUID dealerId = seedDealer("dealer1@example.com", "Dealer One", "secret-pass-1", "DEALER", "ACTIVE");
        seedDealer("inactive@example.com", "Inactive", "secret-pass-2", "DEALER", "SUSPENDED");

        HttpResponse<String> loginResp = postJson("/auth/login", """
                {
                  "email": "dealer1@example.com",
                  "password": "secret-pass-1"
                }
                """, null);
        assertThat(loginResp.statusCode()).isEqualTo(200);

        JsonNode body = jsonMapper.readTree(loginResp.body());
        String accessToken = body.path("access_token").asString();
        String refreshToken = body.path("refresh_token").asString();
        assertThat(accessToken).isNotBlank();
        assertThat(refreshToken).isNotBlank();
        assertThat(body.path("expires_in_seconds").asLong()).isEqualTo(900L);

        String expectedHash = refreshTokenCodec.sha256Hex(refreshToken);
        Map<String, Object> storedRow = jdbcClient.sql("""
                        SELECT dealer_id, token_family_id, token_hash, expires_at, revoked_at, replaced_by_id, created_at
                        FROM refresh_tokens
                        WHERE token_hash = :hash
                        """)
                .param("hash", expectedHash)
                .query()
                .singleRow();
        assertThat(storedRow.get("dealer_id")).isEqualTo(dealerId);
        assertThat(storedRow.get("token_hash")).isEqualTo(expectedHash);
        assertThat(storedRow.get("revoked_at")).isNull();
        assertThat(storedRow.get("replaced_by_id")).isNull();
        assertThat(toInstant(storedRow.get("created_at"))).isEqualTo(loginTime);
        assertThat(toInstant(storedRow.get("expires_at")))
                .isEqualTo(loginTime.plus(Duration.ofDays(7)));

        // Wrong password -> 401 ProblemDetail
        HttpResponse<String> badPass = postJson("/auth/login", """
                {
                  "email": "dealer1@example.com",
                  "password": "wrong-password"
                }
                """, null);
        assertProblemResponse(badPass, 401, "INVALID_CREDENTIALS");

        // Unknown email -> 401 ProblemDetail
        HttpResponse<String> unknownEmail = postJson("/auth/login", """
                {
                  "email": "nobody@example.com",
                  "password": "secret-pass-1"
                }
                """, null);
        assertProblemResponse(unknownEmail, 401, "INVALID_CREDENTIALS");

        // Inactive dealer -> 401 ProblemDetail
        HttpResponse<String> inactive = postJson("/auth/login", """
                {
                  "email": "inactive@example.com",
                  "password": "secret-pass-2"
                }
                """, null);
        assertProblemResponse(inactive, 401, "INVALID_CREDENTIALS");
    }

    @Test
    void refreshTokenRotationReuseDetectionRevokesEntireFamilyWithoutRollback() throws Exception {
        Instant t0 = Instant.parse("2026-12-01T12:00:00Z");
        mutableClock.set(t0);
        seedDealer("rot@example.com", "Rotator", "pass-123", "DEALER", "ACTIVE");

        JsonNode login = login("rot@example.com", "pass-123");
        String rt1 = login.path("refresh_token").asString();
        String rt1Hash = refreshTokenCodec.sha256Hex(rt1);

        // Advance 1 hour and rotate rt1 -> rt2
        Instant t1 = t0.plus(Duration.ofHours(1));
        mutableClock.set(t1);
        HttpResponse<String> refresh1Resp = postJson("/auth/refresh", """
                {"refresh_token": "%s"}
                """.formatted(rt1), null);
        assertThat(refresh1Resp.statusCode()).isEqualTo(200);
        JsonNode refresh1 = jsonMapper.readTree(refresh1Resp.body());
        String rt2 = refresh1.path("refresh_token").asString();
        assertThat(rt2).isNotBlank().isNotEqualTo(rt1);
        String rt2Hash = refreshTokenCodec.sha256Hex(rt2);

        Map<String, Object> row1 = jdbcClient.sql("""
                        SELECT id, token_family_id, revoked_at, replaced_by_id
                        FROM refresh_tokens WHERE token_hash = :hash
                        """).param("hash", rt1Hash).query().singleRow();
        Map<String, Object> row2 = jdbcClient.sql("""
                        SELECT id, token_family_id, revoked_at, replaced_by_id
                        FROM refresh_tokens WHERE token_hash = :hash
                        """).param("hash", rt2Hash).query().singleRow();

        assertThat(row1.get("token_family_id")).isEqualTo(row2.get("token_family_id"));
        assertThat(toInstant(row1.get("revoked_at"))).isEqualTo(t1);
        assertThat(row1.get("replaced_by_id")).isEqualTo(row2.get("id"));
        assertThat(row2.get("revoked_at")).isNull();

        // Advance 2 hours and rotate rt2 -> rt3
        Instant t2 = t1.plus(Duration.ofHours(2));
        mutableClock.set(t2);
        HttpResponse<String> refresh2Resp = postJson("/auth/refresh", """
                {"refresh_token": "%s"}
                """.formatted(rt2), null);
        assertThat(refresh2Resp.statusCode()).isEqualTo(200);
        String rt3 = jsonMapper.readTree(refresh2Resp.body()).path("refresh_token").asString();

        // Reuse already-revoked rt1 -> MUST return 401 AND commit revocation of ALL tokens in family (including rt3!)
        Instant t3 = t2.plus(Duration.ofMinutes(5));
        mutableClock.set(t3);
        HttpResponse<String> reuseResp = postJson("/auth/refresh", """
                {"refresh_token": "%s"}
                """.formatted(rt1), null);
        assertProblemResponse(reuseResp, 401, "REFRESH_TOKEN_REUSED");

        UUID familyId = (UUID) row1.get("token_family_id");
        List<Map<String, Object>> familyRows = jdbcClient.sql("""
                        SELECT token_hash, revoked_at
                        FROM refresh_tokens
                        WHERE token_family_id = :familyId
                        """).param("familyId", familyId).query().listOfRows();
        assertThat(familyRows).hasSize(3);
        assertThat(familyRows).allSatisfy(r -> assertThat(r.get("revoked_at")).isNotNull());

        // Presenting rt3 after reuse detection must fail with 401
        HttpResponse<String> rt3AfterCompromise = postJson("/auth/refresh", """
                {"refresh_token": "%s"}
                """.formatted(rt3), null);
        assertProblemResponse(rt3AfterCompromise, 401, "REFRESH_TOKEN_REUSED");
    }

    @Test
    void expiredAndUnknownRefreshTokensAndLogoutFamilyRevocation() throws Exception {
        Instant t0 = Instant.parse("2026-12-01T12:00:00Z");
        mutableClock.set(t0);
        seedDealer("logout@example.com", "Logout Dealer", "pass-logout", "DEALER", "ACTIVE");

        // Family A and Family B for same dealer
        JsonNode familyA = login("logout@example.com", "pass-logout");
        String rtA = familyA.path("refresh_token").asString();
        JsonNode familyB = login("logout@example.com", "pass-logout");
        String rtB = familyB.path("refresh_token").asString();

        // Logout Family A -> revokes Family A only
        HttpResponse<String> logoutResp = postJson("/auth/logout", """
                {"refresh_token": "%s"}
                """.formatted(rtA), null);
        assertThat(logoutResp.statusCode()).isEqualTo(204);

        HttpResponse<String> refreshA = postJson("/auth/refresh", """
                {"refresh_token": "%s"}
                """.formatted(rtA), null);
        assertProblemResponse(refreshA, 401, "REFRESH_TOKEN_REUSED");

        // Family B still works before 7d TTL
        mutableClock.set(t0.plus(Duration.ofDays(7)).minusSeconds(5));
        HttpResponse<String> refreshBValid = postJson("/auth/refresh", """
                {"refresh_token": "%s"}
                """.formatted(rtB), null);
        assertThat(refreshBValid.statusCode()).isEqualTo(200);
        String rtB2 = jsonMapper.readTree(refreshBValid.body()).path("refresh_token").asString();

        // Advance past 7d TTL of rtB2 -> 401 REFRESH_TOKEN_EXPIRED
        mutableClock.advance(Duration.ofDays(7).plusSeconds(1));
        HttpResponse<String> refreshBExpired = postJson("/auth/refresh", """
                {"refresh_token": "%s"}
                """.formatted(rtB2), null);
        assertProblemResponse(refreshBExpired, 401, "REFRESH_TOKEN_EXPIRED");

        // Unknown refresh token -> 401 INVALID_REFRESH_TOKEN
        HttpResponse<String> unknownResp = postJson("/auth/refresh", """
                {"refresh_token": "completely-unknown-opaque-token"}
                """, null);
        assertProblemResponse(unknownResp, 401, "INVALID_REFRESH_TOKEN");
    }

    @Test
    void accessTokenExpirationAndReservationsHoldAndRbacMatrix() throws Exception {
        Instant t0 = Instant.parse("2026-12-01T12:00:00Z");
        mutableClock.set(t0);

        UUID dealerAId = seedDealer("dealera@example.com", "Dealer A", "pass-a", "DEALER", "ACTIVE");
        UUID dealerBId = seedDealer("dealerb@example.com", "Dealer B", "pass-b", "DEALER", "ACTIVE");
        seedDealer("support@example.com", "Support User", "pass-s", "SUPPORT_READONLY", "ACTIVE");
        seedDealer("admin@example.com", "Admin User", "pass-adm", "ADMIN", "ACTIVE");

        String dealerAToken = login("dealera@example.com", "pass-a").path("access_token").asString();
        String dealerBToken = login("dealerb@example.com", "pass-b").path("access_token").asString();
        String supportToken = login("support@example.com", "pass-s").path("access_token").asString();
        String adminToken = login("admin@example.com", "pass-adm").path("access_token").asString();

        // 1. Public health probes work without Authorization header
        assertThat(get("/health/live", null).statusCode()).isEqualTo(200);
        assertThat(get("/health/ready", null).statusCode()).isEqualTo(200);

        // 2. Unauthenticated requests fail closed with 401 ProblemDetail
        assertProblemResponse(get("/lots", null), 401, "UNAUTHORIZED");
        assertProblemResponse(postJson("/lots", "{}", null), 401, "UNAUTHORIZED");
        assertProblemResponse(get("/dealers/" + dealerAId, null), 401, "UNAUTHORIZED");
        assertProblemResponse(postJson("/reservations", "{}", null), 401, "UNAUTHORIZED");
        assertProblemResponse(postJson("/dealers", "{}", null), 401, "UNAUTHORIZED");
        assertProblemResponse(postJson("/inventory", "{}", null), 401, "UNAUTHORIZED");

        // 3. ADMIN creates inventory + lot + dealer
        HttpResponse<String> adminInvResp = postJson("/inventory", """
                {
                  "sku_code": "SKU-LAB2-01",
                  "name": "Lab 2 Watch",
                  "unit_price_cents": 100000,
                  "total_qty": 5,
                  "available_qty": 5
                }
                """, adminToken);
        assertThat(adminInvResp.statusCode()).isEqualTo(201);
        UUID skuId = UUID.fromString(jsonMapper.readTree(adminInvResp.body()).path("sku_id").asString());

        HttpResponse<String> adminCreateDealerResp = postJson("/dealers", """
                {
                  "name": "Created By Admin",
                  "email": "created-admin@example.com",
                  "password": "new-password",
                  "role": "DEALER"
                }
                """, adminToken);
        assertThat(adminCreateDealerResp.statusCode()).isEqualTo(201);
        JsonNode createdDealerJson = jsonMapper.readTree(adminCreateDealerResp.body());
        assertThat(createdDealerJson.has("password_hash")).isFalse();
        assertThat(createdDealerJson.path("role").asString()).isEqualTo("DEALER");

        String closeTime = t0.plus(Duration.ofHours(2)).toString();
        HttpResponse<String> dealerALotResp = postJson("/lots", """
                {
                  "sku_id": "%s",
                  "seller_dealer_id": "%s",
                  "title": "Dealer A Lot",
                  "starting_amount_cents": 50000,
                  "close_time": "%s"
                }
                """.formatted(skuId, dealerAId, closeTime), dealerAToken);
        assertThat(dealerALotResp.statusCode()).isEqualTo(201);
        UUID lotId = UUID.fromString(jsonMapper.readTree(dealerALotResp.body()).path("id").asString());

        // 4. DEALER A lot spoofing & omitted seller_dealer_id rejected with 403 ProblemDetail
        HttpResponse<String> spoofLotResp = postJson("/lots", """
                {
                  "seller_dealer_id": "%s",
                  "title": "Spoofed Seller Lot",
                  "starting_amount_cents": 50000,
                  "close_time": "%s"
                }
                """.formatted(dealerBId, closeTime), dealerAToken);
        assertProblemResponse(spoofLotResp, 403, "FORBIDDEN");

        HttpResponse<String> missingSellerLotResp = postJson("/lots", """
                {
                  "title": "Missing Seller Lot",
                  "starting_amount_cents": 50000,
                  "close_time": "%s"
                }
                """.formatted(closeTime), dealerAToken);
        assertProblemResponse(missingSellerLotResp, 403, "FORBIDDEN");

        // 5. DEALER A reads allowed endpoints
        assertThat(get("/lots", dealerAToken).statusCode()).isEqualTo(200);
        assertThat(get("/lots/" + lotId, dealerAToken).statusCode()).isEqualTo(200);
        assertThat(get("/inventory/" + skuId, dealerAToken).statusCode()).isEqualTo(200);
        assertThat(get("/dealers/" + dealerAId, dealerAToken).statusCode()).isEqualTo(200);

        // DEALER A blocked from other dealers, dealer listing, inventory listing, admin writes
        assertProblemResponse(get("/dealers/" + dealerBId, dealerAToken), 403, "FORBIDDEN");
        assertProblemResponse(get("/dealers", dealerAToken), 403, "FORBIDDEN");
        assertProblemResponse(get("/inventory", dealerAToken), 403, "FORBIDDEN");
        assertProblemResponse(get("/reservations", dealerAToken), 403, "FORBIDDEN");
        assertProblemResponse(postJson("/dealers", """
                {"name": "X", "email": "x@example.com"}
                """, dealerAToken), 403, "FORBIDDEN");
        assertProblemResponse(postJson("/inventory", """
                {"sku_code": "S", "name": "N", "unit_price_cents": 100, "available_qty": 1}
                """, dealerAToken), 403, "FORBIDDEN");

        // 6. Reservations: DEALER A creates HELD reservation with expires_at = clock.now() + 10m
        HttpResponse<String> resCreateResp = postJson("/reservations", """
                {
                  "idempotency_key": "idem-a-1",
                  "items": [
                    {"sku_id": "%s", "quantity": 2}
                  ]
                }
                """.formatted(skuId), dealerAToken);
        assertThat(resCreateResp.statusCode()).isEqualTo(201);
        JsonNode resBody = jsonMapper.readTree(resCreateResp.body());
        UUID reservationId = UUID.fromString(resBody.path("id").asString());
        assertThat(resBody.path("dealer_id").asString()).isEqualTo(dealerAId.toString());
        assertThat(resBody.path("status").asString()).isEqualTo("HELD");
        assertThat(Instant.parse(resBody.path("expires_at").asString()))
                .isEqualTo(t0.plus(Duration.ofMinutes(10)));
        assertThat(resBody.path("items")).hasSize(1);
        assertThat(resBody.path("items").get(0).path("quantity").asInt()).isEqualTo(2);

        // DEALER A can read own reservation; DEALER B gets 404 (RLS filters row); DEALER A cannot spoof dealer_id on POST
        assertThat(get("/reservations/" + reservationId, dealerAToken).statusCode()).isEqualTo(200);
        assertProblemResponse(get("/reservations/" + reservationId, dealerBToken), 404, "NOT_FOUND");
        assertProblemResponse(postJson("/reservations", """
                {"dealer_id": "%s", "items": []}
                """.formatted(dealerBId), dealerAToken), 403, "FORBIDDEN");

        // 7. SUPPORT_READONLY can GET all dealers, lots, inventory, reservations; 403 on all writes
        assertThat(get("/dealers", supportToken).statusCode()).isEqualTo(200);
        assertThat(get("/dealers/" + dealerAId, supportToken).statusCode()).isEqualTo(200);
        assertThat(get("/lots", supportToken).statusCode()).isEqualTo(200);
        assertThat(get("/lots/" + lotId, supportToken).statusCode()).isEqualTo(200);
        assertThat(get("/inventory", supportToken).statusCode()).isEqualTo(200);
        assertThat(get("/inventory/" + skuId, supportToken).statusCode()).isEqualTo(200);
        assertThat(get("/reservations", supportToken).statusCode()).isEqualTo(200);
        assertThat(get("/reservations/" + reservationId, supportToken).statusCode()).isEqualTo(200);

        assertProblemResponse(postJson("/dealers", "{}", supportToken), 403, "FORBIDDEN");
        assertProblemResponse(postJson("/inventory", "{}", supportToken), 403, "FORBIDDEN");
        assertProblemResponse(postJson("/lots", "{}", supportToken), 403, "FORBIDDEN");
        assertProblemResponse(postJson("/reservations", "{}", supportToken), 403, "FORBIDDEN");

        // 8. ADMIN can read any reservation/dealer/inventory/lot
        assertThat(get("/reservations/" + reservationId, adminToken).statusCode()).isEqualTo(200);
        assertThat(get("/dealers/" + dealerAId, adminToken).statusCode()).isEqualTo(200);

        // 9. Access JWT expiration strictly honors MutableClock (valid at +14m59s, 401 at +15m01s)
        mutableClock.set(t0.plus(Duration.ofMinutes(15)).minusSeconds(1));
        assertThat(get("/lots", dealerAToken).statusCode()).isEqualTo(200);

        mutableClock.advance(Duration.ofSeconds(2));
        assertProblemResponse(get("/lots", dealerAToken), 401, "TOKEN_EXPIRED");
    }

    private static Instant toInstant(Object value) {
        if (value instanceof Timestamp ts) {
            return ts.toInstant();
        }
        if (value instanceof OffsetDateTime odt) {
            return odt.toInstant();
        }
        if (value instanceof Instant inst) {
            return inst;
        }
        throw new IllegalArgumentException("Unexpected timestamp value: " + value);
    }

    private UUID seedDealer(String email, String name, String rawPassword, String role, String status) {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        tenantTransactionTemplate.executeWithPrincipal(ADMIN_PRINCIPAL, false, () -> {
            jdbcClient.sql("""
                            INSERT INTO dealers (id, name, email, status, password_hash, role, created_at, updated_at)
                            VALUES (:id, :name, :email, :status, :passwordHash, :role, :createdAt, :updatedAt)
                            """)
                    .param("id", id)
                    .param("name", name)
                    .param("email", email)
                    .param("status", status)
                    .param("passwordHash", passwordHasher.hash(rawPassword))
                    .param("role", role)
                    .param("createdAt", now)
                    .param("updatedAt", now)
                    .update();
            return null;
        });
        return id;
    }

    private JsonNode login(String email, String password) throws IOException, InterruptedException {
        HttpResponse<String> resp = postJson("/auth/login", """
                {"email": "%s", "password": "%s"}
                """.formatted(email, password), null);
        assertThat(resp.statusCode()).isEqualTo(200);
        return jsonMapper.readTree(resp.body());
    }

    private void assertProblemResponse(HttpResponse<String> response, int expectedStatus, String expectedCode) {
        assertThat(response.statusCode()).isEqualTo(expectedStatus);
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        assertThat(contentType).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);

        String headerRequestId = response.headers().firstValue(RequestIdFilter.REQUEST_ID_HEADER).orElse("");
        assertThat(headerRequestId).isNotBlank();

        JsonNode json = jsonMapper.readTree(response.body());
        assertThat(json.path("code").asString()).isEqualTo(expectedCode);
        assertThat(json.path("message").asString()).isNotBlank();
        assertThat(json.has("details")).isTrue();
        assertThat(json.path("request_id").asString()).isEqualTo(headerRequestId);
    }

    private HttpResponse<String> postJson(String path, String jsonBody, String bearerToken)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String bearerToken)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
