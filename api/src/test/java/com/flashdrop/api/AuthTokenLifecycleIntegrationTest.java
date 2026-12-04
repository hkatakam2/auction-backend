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
class AuthTokenLifecycleIntegrationTest {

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

    private static final Instant PINNED_START = Instant.parse("2026-12-01T12:00:00Z");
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
    private RefreshTokenCodec refreshTokenCodec;

    @Autowired
    private TenantTransactionTemplate tenantTransactionTemplate;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @BeforeEach
    void setUp() {
        mutableClock.set(PINNED_START);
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
    }

    @Test
    void loginJwtSucceedsThenFailsImmediatelyWith401AfterAdvancingClockBy16Minutes() throws Exception {
        mutableClock.set(PINNED_START);
        UUID dealerId = seedActiveDealer("lifecycle-jwt@example.com", "Lifecycle Dealer", "jwt-secret-pass");

        HttpResponse<String> loginResp = postJson("/auth/login", """
                {
                  "email": "lifecycle-jwt@example.com",
                  "password": "jwt-secret-pass"
                }
                """, null);
        assertThat(loginResp.statusCode()).isEqualTo(200);

        JsonNode loginJson = jsonMapper.readTree(loginResp.body());
        String accessJwt = loginJson.path("access_token").asString();
        assertThat(accessJwt).isNotBlank();
        assertThat(loginJson.path("expires_in_seconds").asLong()).isEqualTo(900L);

        // Immediately valid at 2026-12-01T12:00:00Z
        assertThat(get("/dealers/" + dealerId, accessJwt).statusCode()).isEqualTo(200);
        assertThat(get("/lots", accessJwt).statusCode()).isEqualTo(200);

        // Advance deterministic MutableClock by 16 minutes (past 15-minute access JWT TTL)
        mutableClock.advance(Duration.ofMinutes(16));

        // Same JWT immediately fails with 401 TOKEN_EXPIRED
        HttpResponse<String> expiredDealerResp = get("/dealers/" + dealerId, accessJwt);
        assertProblemResponse(expiredDealerResp, 401, "TOKEN_EXPIRED");

        HttpResponse<String> expiredLotsResp = get("/lots", accessJwt);
        assertProblemResponse(expiredLotsResp, 401, "TOKEN_EXPIRED");
    }

    @Test
    void refreshRotationAndReplayRevokesEntireTokenFamily() throws Exception {
        mutableClock.set(PINNED_START);
        seedActiveDealer("lifecycle-rot@example.com", "Rotation Dealer", "rot-secret-pass");

        HttpResponse<String> loginResp = postJson("/auth/login", """
                {
                  "email": "lifecycle-rot@example.com",
                  "password": "rot-secret-pass"
                }
                """, null);
        assertThat(loginResp.statusCode()).isEqualTo(200);
        String token1 = jsonMapper.readTree(loginResp.body()).path("refresh_token").asString();
        assertThat(token1).isNotBlank();
        String token1Hash = refreshTokenCodec.sha256Hex(token1);

        // Advance clock by 5 minutes and rotate Token #1 -> Token #2
        mutableClock.advance(Duration.ofMinutes(5));
        HttpResponse<String> rotateResp = postJson("/auth/refresh", """
                {"refresh_token": "%s"}
                """.formatted(token1), null);
        assertThat(rotateResp.statusCode()).isEqualTo(200);

        JsonNode rotateJson = jsonMapper.readTree(rotateResp.body());
        String token2 = rotateJson.path("refresh_token").asString();
        String rotatedAccessJwt = rotateJson.path("access_token").asString();
        assertThat(token2).isNotBlank().isNotEqualTo(token1);
        assertThat(get("/lots", rotatedAccessJwt).statusCode()).isEqualTo(200);

        String token2Hash = refreshTokenCodec.sha256Hex(token2);
        Map<String, Object> token1Row = jdbcClient.sql("""
                        SELECT id, token_family_id, revoked_at, replaced_by_id
                        FROM refresh_tokens
                        WHERE token_hash = :hash
                        """)
                .param("hash", token1Hash)
                .query()
                .singleRow();
        Map<String, Object> token2Row = jdbcClient.sql("""
                        SELECT id, token_family_id, revoked_at, replaced_by_id
                        FROM refresh_tokens
                        WHERE token_hash = :hash
                        """)
                .param("hash", token2Hash)
                .query()
                .singleRow();

        UUID familyId = (UUID) token1Row.get("token_family_id");
        assertThat(token2Row.get("token_family_id")).isEqualTo(familyId);
        assertThat(token1Row.get("revoked_at")).isNotNull();
        assertThat(token1Row.get("replaced_by_id")).isEqualTo(token2Row.get("id"));
        assertThat(token2Row.get("revoked_at")).isNull();

        // Replay Token #1 -> returns 401 and revokes entire token_family_id
        mutableClock.advance(Duration.ofMinutes(1));
        HttpResponse<String> replayResp = postJson("/auth/refresh", """
                {"refresh_token": "%s"}
                """.formatted(token1), null);
        assertProblemResponse(replayResp, 401, "REFRESH_TOKEN_REUSED");

        // Immediately trying legitimate Token #2 also returns 401
        HttpResponse<String> token2AfterReplayResp = postJson("/auth/refresh", """
                {"refresh_token": "%s"}
                """.formatted(token2), null);
        assertProblemResponse(token2AfterReplayResp, 401, "REFRESH_TOKEN_REUSED");

        // Verify all rows in token_family_id are revoked in PostgreSQL
        List<Map<String, Object>> familyRows = jdbcClient.sql("""
                        SELECT id, revoked_at
                        FROM refresh_tokens
                        WHERE token_family_id = :familyId
                        """)
                .param("familyId", familyId)
                .query()
                .listOfRows();
        assertThat(familyRows).hasSize(2);
        assertThat(familyRows).allSatisfy(row -> assertThat(row.get("revoked_at")).isNotNull());
    }

    private UUID seedActiveDealer(String email, String name, String rawPassword) {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        tenantTransactionTemplate.executeWithPrincipal(SEED_ADMIN_PRINCIPAL, false, () -> {
            jdbcClient.sql("""
                            INSERT INTO dealers (id, name, email, status, password_hash, role, created_at, updated_at)
                            VALUES (:id, :name, :email, 'ACTIVE', :passwordHash, 'DEALER', :now, :now)
                            """)
                    .param("id", id)
                    .param("name", name)
                    .param("email", email)
                    .param("passwordHash", passwordHasher.hash(rawPassword))
                    .param("now", now)
                    .update();
            return null;
        });
        return id;
    }

    private void assertProblemResponse(HttpResponse<String> response, int expectedStatus, String expectedCode) {
        assertThat(response.statusCode()).isEqualTo(expectedStatus);
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        assertThat(contentType).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);

        String headerRequestId = response.headers().firstValue(RequestIdFilter.REQUEST_ID_HEADER).orElse("");
        assertThat(headerRequestId).isNotBlank();

        JsonNode json = jsonMapper.readTree(response.body());
        assertThat(json.path("code").asString()).isEqualTo(expectedCode);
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
