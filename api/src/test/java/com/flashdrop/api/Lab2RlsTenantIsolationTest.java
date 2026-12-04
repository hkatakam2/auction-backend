package com.flashdrop.api;

import com.flashdrop.api.repository.DealerAuthRecord;
import com.flashdrop.api.repository.DealerRepository;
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
import org.springframework.dao.DataAccessException;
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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestClockConfig.class)
class Lab2RlsTenantIsolationTest {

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

    private static final AuthenticatedPrincipal ADMIN_PRINCIPAL =
            new AuthenticatedPrincipal(UUID.randomUUID(), Role.ADMIN);
    private static final AuthenticatedPrincipal SUPPORT_PRINCIPAL =
            new AuthenticatedPrincipal(UUID.randomUUID(), Role.SUPPORT_READONLY);

    @LocalServerPort
    private int port;

    @Autowired
    private MutableClock mutableClock;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private TenantTransactionTemplate tenantTransactionTemplate;

    @Autowired
    private DealerRepository dealerRepository;

    @Autowired
    private PasswordHasher passwordHasher;

    @Autowired
    private JsonMapper jsonMapper;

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
    void rlsIsEnabledAndForcedWithExpectedPoliciesAndSecurityDefinerAuthFunction() {
        List<Map<String, Object>> tableFlags = jdbcClient.sql("""
                        SELECT relname, relrowsecurity, relforcerowsecurity
                        FROM pg_class
                        WHERE relnamespace = 'public'::regnamespace
                          AND relname IN ('dealers', 'reservations', 'reservation_items')
                        ORDER BY relname
                        """)
                .query()
                .listOfRows();
        assertThat(tableFlags).hasSize(3);
        assertThat(tableFlags).allSatisfy(row -> {
            assertThat(row.get("relrowsecurity")).isEqualTo(true);
            assertThat(row.get("relforcerowsecurity")).isEqualTo(true);
        });

        List<Map<String, Object>> policies = jdbcClient.sql("""
                        SELECT tablename, policyname, cmd
                        FROM pg_policies
                        WHERE schemaname = 'public'
                          AND tablename IN ('dealers', 'reservations', 'reservation_items')
                        ORDER BY tablename
                        """)
                .query()
                .listOfRows();
        assertThat(policies)
                .extracting(row -> row.get("tablename") + ":" + row.get("policyname"))
                .containsExactlyInAnyOrder(
                        "dealers:dealers_tenant_isolation",
                        "reservations:reservations_tenant_isolation",
                        "reservation_items:reservation_items_tenant_isolation"
                );

        Map<String, Object> fnMeta = jdbcClient.sql("""
                        SELECT p.prosecdef,
                               pg_get_userbyid(p.proowner) AS owner,
                               p.proconfig,
                               pg_get_function_result(p.oid) AS result_type,
                               has_function_privilege('app_runtime', p.oid, 'EXECUTE') AS runtime_can_exec,
                               has_function_privilege('public', p.oid, 'EXECUTE') AS public_can_exec
                        FROM pg_proc p
                        JOIN pg_namespace n ON n.oid = p.pronamespace
                        WHERE n.nspname = 'public'
                          AND p.proname = 'auth_lookup_dealer_by_email'
                        """)
                .query()
                .singleRow();
        assertThat(fnMeta.get("prosecdef")).isEqualTo(true);
        assertThat(fnMeta.get("owner")).isEqualTo("app");
        assertThat(String.valueOf(fnMeta.get("proconfig"))).contains("search_path=public");
        assertThat(String.valueOf(fnMeta.get("result_type")))
                .isEqualTo("TABLE(id uuid, email text, password_hash text, role text)");
        assertThat(fnMeta.get("runtime_can_exec")).isEqualTo(true);
        assertThat(fnMeta.get("public_can_exec")).isEqualTo(false);
    }

    @Test
    void failClosedWithoutTenantContextReturnsZeroRowsAndRejectsInserts() {
        UUID dealerA = seedDealer("failclosed-a@example.com", "Dealer A", "pass", "DEALER", "ACTIVE");
        UUID skuId = seedInventory("SKU-FC-1");
        seedReservationWithItem(dealerA, skuId, 2);

        // No transaction-local GUCs set -> fail-closed: 0 rows visible on RLS-protected tables
        assertThat(jdbcClient.sql("SELECT count(*) FROM dealers").query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM reservations").query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM reservation_items").query(Long.class).single()).isZero();

        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        assertSqlState("42501", () -> jdbcClient.sql("""
                        INSERT INTO dealers (id, name, email, status, password_hash, role, created_at, updated_at)
                        VALUES (:id, 'No Context', 'nocontext@example.com', 'ACTIVE', 'hash', 'DEALER', :now, :now)
                        """)
                .param("id", UUID.randomUUID())
                .param("now", now)
                .update());

        assertSqlState("42501", () -> jdbcClient.sql("""
                        INSERT INTO reservations (id, dealer_id, status, expires_at, created_at, updated_at)
                        VALUES (:id, :dealerId, 'HELD', :expiresAt, :now, :now)
                        """)
                .param("id", UUID.randomUUID())
                .param("dealerId", dealerA)
                .param("expiresAt", now.plusMinutes(10))
                .param("now", now)
                .update());
    }

    @Test
    void dealerIsolationEnforcedAtDatabaseLayerForSelectAndWrite() {
        UUID dealerA = seedDealer("iso-a@example.com", "Dealer A", "pass-a", "DEALER", "ACTIVE");
        UUID dealerB = seedDealer("iso-b@example.com", "Dealer B", "pass-b", "DEALER", "ACTIVE");
        UUID skuId = seedInventory("SKU-ISO-1");
        UUID resA = seedReservationWithItem(dealerA, skuId, 3);
        UUID resB = seedReservationWithItem(dealerB, skuId, 5);

        AuthenticatedPrincipal principalA = new AuthenticatedPrincipal(dealerA, Role.DEALER);
        AuthenticatedPrincipal principalB = new AuthenticatedPrincipal(dealerB, Role.DEALER);

        tenantTransactionTemplate.executeWithPrincipal(principalA, true, () -> {
            List<UUID> visibleDealers = jdbcClient.sql("SELECT id FROM dealers").query(UUID.class).list();
            assertThat(visibleDealers).containsExactly(dealerA);

            List<UUID> visibleReservations = jdbcClient.sql("SELECT id FROM reservations").query(UUID.class).list();
            assertThat(visibleReservations).containsExactly(resA);

            List<UUID> visibleItems = jdbcClient.sql("SELECT reservation_id FROM reservation_items")
                    .query(UUID.class).list();
            assertThat(visibleItems).containsExactly(resA);
            return null;
        });

        tenantTransactionTemplate.executeWithPrincipal(principalB, true, () -> {
            assertThat(jdbcClient.sql("SELECT id FROM dealers").query(UUID.class).list()).containsExactly(dealerB);
            assertThat(jdbcClient.sql("SELECT id FROM reservations").query(UUID.class).list()).containsExactly(resB);
            assertThat(jdbcClient.sql("SELECT reservation_id FROM reservation_items").query(UUID.class).list())
                    .containsExactly(resB);
            return null;
        });

        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);

        // Dealer A cannot insert reservation for Dealer B
        assertSqlState("42501", () -> tenantTransactionTemplate.executeWithPrincipal(principalA, false, () -> {
            jdbcClient.sql("""
                            INSERT INTO reservations (id, dealer_id, status, expires_at, created_at, updated_at)
                            VALUES (:id, :dealerId, 'HELD', :expiresAt, :now, :now)
                            """)
                    .param("id", UUID.randomUUID())
                    .param("dealerId", dealerB)
                    .param("expiresAt", now.plusMinutes(10))
                    .param("now", now)
                    .update();
            return null;
        }));

        // Dealer A cannot insert reservation_item referencing Dealer B's reservation
        assertSqlState("42501", () -> tenantTransactionTemplate.executeWithPrincipal(principalA, false, () -> {
            jdbcClient.sql("""
                            INSERT INTO reservation_items (reservation_id, sku_id, quantity, created_at)
                            VALUES (:resId, :skuId, 1, :now)
                            """)
                    .param("resId", resB)
                    .param("skuId", skuId)
                    .param("now", now)
                    .update();
            return null;
        }));

        // Dealer A cannot insert a dealer record with Dealer B's ID
        assertSqlState("42501", () -> tenantTransactionTemplate.executeWithPrincipal(principalA, false, () -> {
            jdbcClient.sql("""
                            INSERT INTO dealers (id, name, email, status, password_hash, role, created_at, updated_at)
                            VALUES (:id, 'Spoof Dealer', 'spoof@example.com', 'ACTIVE', 'hash', 'DEALER', :now, :now)
                            """)
                    .param("id", UUID.randomUUID())
                    .param("now", now)
                    .update();
            return null;
        }));
    }

    @Test
    void adminReadsAndWritesAllWhileSupportReadonlyReadsAllAndCannotWrite() {
        UUID dealerA = seedDealer("role-a@example.com", "Dealer A", "pass-a", "DEALER", "ACTIVE");
        UUID dealerB = seedDealer("role-b@example.com", "Dealer B", "pass-b", "DEALER", "ACTIVE");
        UUID skuId = seedInventory("SKU-ROLE-1");
        seedReservationWithItem(dealerA, skuId, 1);
        seedReservationWithItem(dealerB, skuId, 2);

        tenantTransactionTemplate.executeWithPrincipal(ADMIN_PRINCIPAL, true, () -> {
            assertThat(jdbcClient.sql("SELECT count(*) FROM dealers").query(Long.class).single()).isEqualTo(2L);
            assertThat(jdbcClient.sql("SELECT count(*) FROM reservations").query(Long.class).single()).isEqualTo(2L);
            assertThat(jdbcClient.sql("SELECT count(*) FROM reservation_items").query(Long.class).single()).isEqualTo(2L);
            return null;
        });

        tenantTransactionTemplate.executeWithPrincipal(SUPPORT_PRINCIPAL, true, () -> {
            assertThat(jdbcClient.sql("SELECT count(*) FROM dealers").query(Long.class).single()).isEqualTo(2L);
            assertThat(jdbcClient.sql("SELECT count(*) FROM reservations").query(Long.class).single()).isEqualTo(2L);
            assertThat(jdbcClient.sql("SELECT count(*) FROM reservation_items").query(Long.class).single()).isEqualTo(2L);
            return null;
        });

        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);

        assertSqlState("42501", () -> tenantTransactionTemplate.executeWithPrincipal(SUPPORT_PRINCIPAL, false, () -> {
            jdbcClient.sql("""
                            INSERT INTO dealers (id, name, email, status, password_hash, role, created_at, updated_at)
                            VALUES (:id, 'Support Write', 'supportwrite@example.com', 'ACTIVE', 'hash', 'DEALER', :now, :now)
                            """)
                    .param("id", UUID.randomUUID())
                    .param("now", now)
                    .update();
            return null;
        }));

        assertSqlState("42501", () -> tenantTransactionTemplate.executeWithPrincipal(SUPPORT_PRINCIPAL, false, () -> {
            jdbcClient.sql("""
                            INSERT INTO reservations (id, dealer_id, status, expires_at, created_at, updated_at)
                            VALUES (:id, :dealerId, 'HELD', :expiresAt, :now, :now)
                            """)
                    .param("id", UUID.randomUUID())
                    .param("dealerId", dealerA)
                    .param("expiresAt", now.plusMinutes(10))
                    .param("now", now)
                    .update();
            return null;
        }));
    }

    @Test
    void transactionLocalSetConfigDoesNotLeakAcrossPooledConnections() {
        UUID dealerA = seedDealer("leak-a@example.com", "Leak A", "pass", "DEALER", "ACTIVE");
        UUID skuId = seedInventory("SKU-LEAK-1");
        seedReservationWithItem(dealerA, skuId, 4);

        tenantTransactionTemplate.executeWithPrincipal(ADMIN_PRINCIPAL, true, () -> {
            assertThat(jdbcClient.sql("SELECT count(*) FROM dealers").query(Long.class).single()).isEqualTo(1L);
            assertThat(jdbcClient.sql("SELECT current_setting('app.current_role', true)").query(String.class).single())
                    .isEqualTo("ADMIN");
            return null;
        });

        // Immediately outside the transaction on the same connection pool: GUCs must be empty/unset and 0 rows visible
        String leakedRole = jdbcClient.sql("SELECT current_setting('app.current_role', true)")
                .query(String.class)
                .optional()
                .orElse("");
        String leakedDealerId = jdbcClient.sql("SELECT current_setting('app.current_dealer_id', true)")
                .query(String.class)
                .optional()
                .orElse("");
        assertThat(leakedRole).isNullOrEmpty();
        assertThat(leakedDealerId).isNullOrEmpty();

        assertThat(jdbcClient.sql("SELECT count(*) FROM dealers").query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM reservations").query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM reservation_items").query(Long.class).single()).isZero();
    }

    @Test
    void authLookupFunctionAndHttpLoginRefreshAndCrossTenantGetWorkUnderRls() throws Exception {
        UUID dealerA = seedDealer("auth-a@example.com", "Auth A", "pass-a", "DEALER", "ACTIVE");
        UUID dealerB = seedDealer("auth-b@example.com", "Auth B", "pass-b", "DEALER", "ACTIVE");
        seedDealer("auth-suspended@example.com", "Suspended", "pass-s", "DEALER", "SUSPENDED");
        UUID skuId = seedInventory("SKU-AUTH-RLS-1");

        // Unauthenticated lookup via SECURITY DEFINER function without RLS GUCs
        Optional<DealerAuthRecord> activeLookup = dealerRepository.findAuthByEmail("auth-a@example.com");
        assertThat(activeLookup).isPresent();
        assertThat(activeLookup.get().id()).isEqualTo(dealerA);
        assertThat(activeLookup.get().email()).isEqualTo("auth-a@example.com");
        assertThat(activeLookup.get().role()).isEqualTo("DEALER");
        assertThat(passwordHasher.verify("pass-a", activeLookup.get().passwordHash())).isTrue();

        assertThat(dealerRepository.findAuthByEmail("auth-suspended@example.com")).isEmpty();
        assertThat(dealerRepository.findAuthByEmail("unknown@example.com")).isEmpty();

        // HTTP login and refresh succeed under RLS
        HttpResponse<String> loginAResp = postJson("/auth/login", """
                {"email": "auth-a@example.com", "password": "pass-a"}
                """, null);
        assertThat(loginAResp.statusCode()).isEqualTo(200);
        JsonNode loginA = jsonMapper.readTree(loginAResp.body());
        String tokenA = loginA.path("access_token").asString();
        String refreshA = loginA.path("refresh_token").asString();

        HttpResponse<String> refreshResp = postJson("/auth/refresh", """
                {"refresh_token": "%s"}
                """.formatted(refreshA), null);
        assertThat(refreshResp.statusCode()).isEqualTo(200);

        String tokenB = jsonMapper.readTree(postJson("/auth/login", """
                {"email": "auth-b@example.com", "password": "pass-b"}
                """, null).body()).path("access_token").asString();

        // Dealer A creates reservation via HTTP
        HttpResponse<String> createResResp = postJson("/reservations", """
                {
                  "idempotency_key": "rls-http-1",
                  "items": [{"sku_id": "%s", "quantity": 2}]
                }
                """.formatted(skuId), tokenA);
        assertThat(createResResp.statusCode()).isEqualTo(201);
        UUID resAId = UUID.fromString(jsonMapper.readTree(createResResp.body()).path("id").asString());

        // Dealer A reads own reservation (200); Dealer B gets 404 (RLS hides Dealer A's row)
        assertThat(get("/reservations/" + resAId, tokenA).statusCode()).isEqualTo(200);
        HttpResponse<String> crossTenantGet = get("/reservations/" + resAId, tokenB);
        assertThat(crossTenantGet.statusCode()).isEqualTo(404);
        assertThat(jsonMapper.readTree(crossTenantGet.body()).path("code").asString()).isEqualTo("NOT_FOUND");
        assertThat(dealerB).isNotEqualTo(dealerA);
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

    private UUID seedInventory(String skuCode) {
        UUID skuId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        jdbcClient.sql("""
                        INSERT INTO inventory_items (
                            sku_id, sku_code, name, unit_price_cents, total_qty,
                            available_qty, status, version, created_at, updated_at
                        )
                        VALUES (:skuId, :skuCode, 'Test SKU', 10000, 100, 100, 'ACTIVE', 0, :now, :now)
                        """)
                .param("skuId", skuId)
                .param("skuCode", skuCode)
                .param("now", now)
                .update();
        return skuId;
    }

    private UUID seedReservationWithItem(UUID dealerId, UUID skuId, int quantity) {
        UUID reservationId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        OffsetDateTime expiresAt = OffsetDateTime.ofInstant(mutableClock.instant().plus(Duration.ofMinutes(10)), ZoneOffset.UTC);
        tenantTransactionTemplate.executeWithPrincipal(ADMIN_PRINCIPAL, false, () -> {
            jdbcClient.sql("""
                            INSERT INTO reservations (id, dealer_id, status, expires_at, created_at, updated_at)
                            VALUES (:id, :dealerId, 'HELD', :expiresAt, :now, :now)
                            """)
                    .param("id", reservationId)
                    .param("dealerId", dealerId)
                    .param("expiresAt", expiresAt)
                    .param("now", now)
                    .update();
            jdbcClient.sql("""
                            INSERT INTO reservation_items (reservation_id, sku_id, quantity, created_at)
                            VALUES (:reservationId, :skuId, :quantity, :now)
                            """)
                    .param("reservationId", reservationId)
                    .param("skuId", skuId)
                    .param("quantity", quantity)
                    .param("now", now)
                    .update();
            return null;
        });
        return reservationId;
    }

    private HttpResponse<String> postJson(String path, String jsonBody, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertSqlState(
            String expectedSqlState,
            org.assertj.core.api.ThrowableAssert.ThrowingCallable callable
    ) {
        assertThatThrownBy(callable)
                .isInstanceOf(DataAccessException.class)
                .satisfies(ex -> {
                    Throwable cur = ex;
                    SQLException sqlEx = null;
                    while (cur != null) {
                        if (cur instanceof SQLException s) {
                            sqlEx = s;
                            break;
                        }
                        cur = cur.getCause();
                    }
                    assertThat((Throwable) sqlEx).isNotNull();
                    assertThat(sqlEx.getSQLState()).isEqualTo(expectedSqlState);
                });
    }
}
