package com.flashdrop.api;

import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.PasswordHasher;
import com.flashdrop.api.security.Role;
import com.flashdrop.api.security.TenantTransactionTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestClockConfig.class)
class RowLevelSecurityIntegrationTest {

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

    @Autowired
    private MutableClock mutableClock;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private TenantTransactionTemplate tenantTransactionTemplate;

    @Autowired
    private PasswordHasher passwordHasher;

    private UUID dealerAId;
    private UUID dealerBId;
    private UUID supportId;
    private UUID resA1;
    private UUID resA2;
    private UUID resB1;
    private UUID resB2;

    @BeforeEach
    void setUp() {
        mutableClock.set(PINNED_INSTANT);
        assertThat(jdbcClient.sql("SELECT current_user").query(String.class).single())
                .isEqualTo("app_runtime");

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

        dealerAId = seedDealer("rls-dealer-a@example.com", "Dealer A", "DEALER");
        dealerBId = seedDealer("rls-dealer-b@example.com", "Dealer B", "DEALER");
        supportId = seedDealer("rls-support@example.com", "Support User", "SUPPORT_READONLY");

        resA1 = seedReservationScopedAsDealer(dealerAId, "rls-a-1");
        resA2 = seedReservationScopedAsDealer(dealerAId, "rls-a-2");
        resB1 = seedReservationScopedAsDealer(dealerBId, "rls-b-1");
        resB2 = seedReservationScopedAsDealer(dealerBId, "rls-b-2");
    }

    @Test
    void dealerASelectWithoutWhereReturnsOnlyDealerAReservations() {
        AuthenticatedPrincipal dealerAPrincipal = new AuthenticatedPrincipal(dealerAId, Role.DEALER);

        List<UUID> visibleReservationIds = tenantTransactionTemplate.executeWithPrincipal(
                dealerAPrincipal,
                true,
                () -> jdbcClient.sql("SELECT id FROM reservations")
                        .query(UUID.class)
                        .list()
        );

        assertThat(visibleReservationIds)
                .containsExactlyInAnyOrder(resA1, resA2)
                .doesNotContain(resB1, resB2);
    }

    @Test
    void dealerAInsertForDealerBRejectedWithSqlState42501() {
        AuthenticatedPrincipal dealerAPrincipal = new AuthenticatedPrincipal(dealerAId, Role.DEALER);
        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        OffsetDateTime expiresAt = OffsetDateTime.ofInstant(
                mutableClock.instant().plus(Duration.ofMinutes(10)), ZoneOffset.UTC
        );

        assertSqlState("42501", () -> tenantTransactionTemplate.executeWithPrincipal(
                dealerAPrincipal,
                false,
                () -> {
                    jdbcClient.sql("""
                                    INSERT INTO reservations (id, dealer_id, status, expires_at, created_at, updated_at)
                                    VALUES (:id, :dealerId, 'HELD', :expiresAt, :now, :now)
                                    """)
                            .param("id", UUID.randomUUID())
                            .param("dealerId", dealerBId)
                            .param("expiresAt", expiresAt)
                            .param("now", now)
                            .update();
                    return null;
                }
        ));
    }

    @Test
    void supportReadonlySeesBothDealersButInsertAndUpdateFailWithSqlState42501() {
        AuthenticatedPrincipal supportPrincipal = new AuthenticatedPrincipal(supportId, Role.SUPPORT_READONLY);

        List<UUID> visibleReservationIds = tenantTransactionTemplate.executeWithPrincipal(
                supportPrincipal,
                true,
                () -> jdbcClient.sql("SELECT id FROM reservations")
                        .query(UUID.class)
                        .list()
        );
        assertThat(visibleReservationIds).containsExactlyInAnyOrder(resA1, resA2, resB1, resB2);

        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        OffsetDateTime expiresAt = OffsetDateTime.ofInstant(
                mutableClock.instant().plus(Duration.ofMinutes(10)), ZoneOffset.UTC
        );

        assertSqlState("42501", () -> tenantTransactionTemplate.executeWithPrincipal(
                supportPrincipal,
                false,
                () -> {
                    jdbcClient.sql("""
                                    INSERT INTO reservations (id, dealer_id, status, expires_at, created_at, updated_at)
                                    VALUES (:id, :dealerId, 'HELD', :expiresAt, :now, :now)
                                    """)
                            .param("id", UUID.randomUUID())
                            .param("dealerId", dealerAId)
                            .param("expiresAt", expiresAt)
                            .param("now", now)
                            .update();
                    return null;
                }
        ));

        assertSqlState("42501", () -> tenantTransactionTemplate.executeWithPrincipal(
                supportPrincipal,
                false,
                () -> {
                    jdbcClient.sql("""
                                    UPDATE reservations
                                    SET status = 'CANCELLED', updated_at = :now
                                    WHERE id = :id
                                    """)
                            .param("now", now)
                            .param("id", resA1)
                            .update();
                    return null;
                }
        ));
    }

    @Test
    void noTenantContextReturnsZeroRowsFailClosed() {
        List<UUID> visibleReservationIds = jdbcClient.sql("SELECT id FROM reservations")
                .query(UUID.class)
                .list();
        assertThat(visibleReservationIds).isEmpty();
    }

    private UUID seedDealer(String email, String name, String role) {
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
                    .param("passwordHash", passwordHasher.hash("seed-password"))
                    .param("role", role)
                    .param("createdAt", now)
                    .param("updatedAt", now)
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedReservationScopedAsDealer(UUID dealerId, String idempotencyKey) {
        UUID reservationId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        OffsetDateTime expiresAt = OffsetDateTime.ofInstant(
                mutableClock.instant().plus(Duration.ofMinutes(10)), ZoneOffset.UTC
        );
        AuthenticatedPrincipal dealerPrincipal = new AuthenticatedPrincipal(dealerId, Role.DEALER);
        tenantTransactionTemplate.executeWithPrincipal(dealerPrincipal, false, () -> {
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
            return null;
        });
        return reservationId;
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
