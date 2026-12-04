package com.flashdrop.api;

import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.PasswordHasher;
import com.flashdrop.api.security.Role;
import com.flashdrop.api.security.TenantTransactionTemplate;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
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
class ConnectionPoolIsolationIntegrationTest {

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
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "1");
        registry.add("spring.datasource.hikari.minimum-idle", () -> "1");
        registry.add("spring.datasource.hikari.pool-name", () -> "rls-single-conn-pool");
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    private static final Instant PINNED_INSTANT = Instant.parse("2026-12-01T12:00:00Z");
    private static final AuthenticatedPrincipal SEED_ADMIN_PRINCIPAL =
            new AuthenticatedPrincipal(UUID.randomUUID(), Role.ADMIN);

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private TenantTransactionTemplate tenantTransactionTemplate;

    @Autowired
    private MutableClock mutableClock;

    @Autowired
    private PasswordHasher passwordHasher;

    private UUID dealerAId;
    private UUID dealerBId;
    private UUID resA1;
    private UUID resA2;
    private UUID resB1;
    private UUID resB2;

    @BeforeEach
    void setUp() throws SQLException {
        mutableClock.set(PINNED_INSTANT);
        HikariDataSource hikari = dataSource.unwrap(HikariDataSource.class);
        assertThat(hikari.getMaximumPoolSize()).isEqualTo(1);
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

        dealerAId = seedDealer("pool-dealer-a@example.com", "Pool Dealer A");
        dealerBId = seedDealer("pool-dealer-b@example.com", "Pool Dealer B");
        resA1 = seedReservation(dealerAId, "pool-a-1");
        resA2 = seedReservation(dealerAId, "pool-a-2");
        resB1 = seedReservation(dealerBId, "pool-b-1");
        resB2 = seedReservation(dealerBId, "pool-b-2");
    }

    @Test
    void singlePhysicalConnectionDoesNotLeakTenantContextAcrossTransactions() {
        AuthenticatedPrincipal dealerAPrincipal = new AuthenticatedPrincipal(dealerAId, Role.DEALER);
        AuthenticatedPrincipal dealerBPrincipal = new AuthenticatedPrincipal(dealerBId, Role.DEALER);
        TransactionTemplate plainTxTemplate = new TransactionTemplate(transactionManager);

        // Transaction 1: scoped as Dealer A
        int pid1 = tenantTransactionTemplate.executeWithPrincipal(dealerAPrincipal, true, () -> {
            int backendPid = jdbcClient.sql("SELECT pg_backend_pid()").query(Integer.class).single();
            List<UUID> visibleReservations = jdbcClient.sql("SELECT id FROM reservations")
                    .query(UUID.class)
                    .list();
            assertThat(visibleReservations)
                    .containsExactlyInAnyOrder(resA1, resA2)
                    .doesNotContain(resB1, resB2);

            List<UUID> visibleDealers = jdbcClient.sql("SELECT id FROM dealers")
                    .query(UUID.class)
                    .list();
            assertThat(visibleDealers).containsExactly(dealerAId);
            return backendPid;
        });

        // Transaction 2: immediately run with NO context set on the exact same physical connection
        int pid2 = plainTxTemplate.execute(status -> {
            int backendPid = jdbcClient.sql("SELECT pg_backend_pid()").query(Integer.class).single();
            String currentDealer = jdbcClient.sql("SELECT current_setting('app.current_dealer_id', true)")
                    .query(String.class)
                    .optional()
                    .orElse("");
            String currentRole = jdbcClient.sql("SELECT current_setting('app.current_role', true)")
                    .query(String.class)
                    .optional()
                    .orElse("");
            assertThat(currentDealer).isNullOrEmpty();
            assertThat(currentRole).isNullOrEmpty();

            assertThat(jdbcClient.sql("SELECT id FROM reservations").query(UUID.class).list()).isEmpty();
            assertThat(jdbcClient.sql("SELECT id FROM dealers").query(UUID.class).list()).isEmpty();
            return backendPid;
        });
        assertThat(pid2).isEqualTo(pid1);

        // Transaction 3: immediately run scoped as Dealer B on the exact same physical connection
        int pid3 = tenantTransactionTemplate.executeWithPrincipal(dealerBPrincipal, true, () -> {
            int backendPid = jdbcClient.sql("SELECT pg_backend_pid()").query(Integer.class).single();
            List<UUID> visibleReservations = jdbcClient.sql("SELECT id FROM reservations")
                    .query(UUID.class)
                    .list();
            assertThat(visibleReservations)
                    .containsExactlyInAnyOrder(resB1, resB2)
                    .doesNotContain(resA1, resA2);

            List<UUID> visibleDealers = jdbcClient.sql("SELECT id FROM dealers")
                    .query(UUID.class)
                    .list();
            assertThat(visibleDealers).containsExactly(dealerBId);
            return backendPid;
        });
        assertThat(pid3).isEqualTo(pid1);
    }

    @Test
    void rolledBackTransactionDoesNotLeakTenantContextOnSamePhysicalConnection() {
        AuthenticatedPrincipal dealerAPrincipal = new AuthenticatedPrincipal(dealerAId, Role.DEALER);
        AuthenticatedPrincipal dealerBPrincipal = new AuthenticatedPrincipal(dealerBId, Role.DEALER);
        TransactionTemplate plainTxTemplate = new TransactionTemplate(transactionManager);

        final int[] pidAfterRollback = new int[1];
        assertThatThrownBy(() -> tenantTransactionTemplate.executeWithPrincipal(dealerAPrincipal, false, () -> {
            pidAfterRollback[0] = jdbcClient.sql("SELECT pg_backend_pid()").query(Integer.class).single();
            List<UUID> visible = jdbcClient.sql("SELECT id FROM reservations").query(UUID.class).list();
            assertThat(visible).containsExactlyInAnyOrder(resA1, resA2);
            throw new IllegalStateException("Simulated rollback after setting tenant context");
        }))
                .isInstanceOf(IllegalStateException.class);

        int pid2 = plainTxTemplate.execute(status -> {
            int backendPid = jdbcClient.sql("SELECT pg_backend_pid()").query(Integer.class).single();
            assertThat(jdbcClient.sql("SELECT id FROM reservations").query(UUID.class).list()).isEmpty();
            return backendPid;
        });
        assertThat(pid2).isEqualTo(pidAfterRollback[0]);

        int pid3 = tenantTransactionTemplate.executeWithPrincipal(dealerBPrincipal, true, () -> {
            int backendPid = jdbcClient.sql("SELECT pg_backend_pid()").query(Integer.class).single();
            List<UUID> visible = jdbcClient.sql("SELECT id FROM reservations").query(UUID.class).list();
            assertThat(visible)
                    .containsExactlyInAnyOrder(resB1, resB2)
                    .doesNotContain(resA1, resA2);
            return backendPid;
        });
        assertThat(pid3).isEqualTo(pidAfterRollback[0]);
    }

    private UUID seedDealer(String email, String name) {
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
                    .param("passwordHash", passwordHasher.hash("pool-pass"))
                    .param("now", now)
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedReservation(UUID dealerId, String idempotencyKey) {
        UUID reservationId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(mutableClock.instant(), ZoneOffset.UTC);
        OffsetDateTime expiresAt = OffsetDateTime.ofInstant(
                mutableClock.instant().plus(Duration.ofMinutes(10)), ZoneOffset.UTC
        );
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
            return null;
        });
        return reservationId;
    }
}
