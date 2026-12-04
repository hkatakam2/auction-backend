package com.flashdrop.api;

import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.Role;
import com.flashdrop.api.security.TenantTransactionTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class Lab2RoleSeparationAndAuthSchemaTest {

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

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private TenantTransactionTemplate tenantTransactionTemplate;

    private static final AuthenticatedPrincipal ADMIN_PRINCIPAL =
            new AuthenticatedPrincipal(UUID.randomUUID(), Role.ADMIN);

    @BeforeEach
    void cleanTables() {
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
    void runtimeDataSourceUsesLeastPrivilegeAppRuntimeRoleAndNotTableOwner() {
        String currentUser = jdbcClient.sql("SELECT current_user")
                .query(String.class)
                .single();
        assertThat(currentUser).isEqualTo("app_runtime");

        Map<String, Object> roleFlags = jdbcClient.sql("""
                        SELECT rolcanlogin, rolsuper, rolbypassrls, rolcreatedb, rolcreaterole
                        FROM pg_roles
                        WHERE rolname = 'app_runtime'
                        """)
                .query()
                .singleRow();
        assertThat(roleFlags.get("rolcanlogin")).isEqualTo(true);
        assertThat(roleFlags.get("rolsuper")).isEqualTo(false);
        assertThat(roleFlags.get("rolbypassrls")).isEqualTo(false);
        assertThat(roleFlags.get("rolcreatedb")).isEqualTo(false);
        assertThat(roleFlags.get("rolcreaterole")).isEqualTo(false);

        List<Map<String, Object>> owners = jdbcClient.sql("""
                        SELECT tablename, tableowner
                        FROM pg_tables
                        WHERE schemaname = 'public'
                          AND tablename IN (
                              'dealers', 'inventory_items', 'lots',
                              'reservations', 'reservation_items', 'bids', 'refresh_tokens'
                          )
                        """)
                .query()
                .listOfRows();
        assertThat(owners).hasSize(7);
        assertThat(owners).allSatisfy(row -> {
            assertThat(row.get("tableowner")).isEqualTo("app");
            assertThat(row.get("tableowner")).isNotEqualTo("app_runtime");
        });
    }

    @Test
    void appRuntimeCannotExecuteDdlTruncateOrReadFlywayHistory() {
        assertSqlState42501(() -> jdbcClient.sql("CREATE TABLE unauthorized_table (id INT)").update());
        assertSqlState42501(() -> jdbcClient.sql("ALTER TABLE dealers ADD COLUMN unauthorized_col TEXT").update());
        assertSqlState42501(() -> jdbcClient.sql("DROP TABLE refresh_tokens").update());
        assertSqlState42501(() -> jdbcClient.sql("TRUNCATE TABLE dealers CASCADE").update());
        assertSqlState42501(() -> jdbcClient.sql("SELECT count(*) FROM flyway_schema_history").query(Long.class).single());
    }

    @Test
    void dealersAuthColumnsDefaultAndEnforceAllowedRoles() {
        Instant now = Instant.parse("2026-12-01T12:00:00Z");
        UUID defaultDealerId = UUID.randomUUID();

        tenantTransactionTemplate.executeWithPrincipal(ADMIN_PRINCIPAL, false, () -> {
            jdbcClient.sql("""
                            INSERT INTO dealers (id, name, email, status, created_at, updated_at)
                            VALUES (:id, 'Default Dealer', 'default@example.com', 'ACTIVE', :now, :now)
                            """)
                    .param("id", defaultDealerId)
                    .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                    .update();

            Map<String, Object> defaults = jdbcClient.sql("""
                            SELECT password_hash, role
                            FROM dealers
                            WHERE id = :id
                            """)
                    .param("id", defaultDealerId)
                    .query()
                    .singleRow();
            assertThat(defaults.get("password_hash")).isEqualTo("");
            assertThat(defaults.get("role")).isEqualTo("DEALER");

            for (String allowedRole : List.of("DEALER", "SUPPORT_READONLY", "ADMIN")) {
                jdbcClient.sql("""
                                INSERT INTO dealers (id, name, email, status, password_hash, role, created_at, updated_at)
                                VALUES (:id, :name, :email, 'ACTIVE', 'hash', :role, :now, :now)
                                """)
                        .param("id", UUID.randomUUID())
                        .param("name", "Dealer " + allowedRole)
                        .param("email", allowedRole.toLowerCase() + "@example.com")
                        .param("role", allowedRole)
                        .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                        .update();
            }
            return null;
        });

        assertSqlState("23514", () -> tenantTransactionTemplate.executeWithPrincipal(ADMIN_PRINCIPAL, false, () -> {
            jdbcClient.sql("""
                            INSERT INTO dealers (id, name, email, status, role, created_at, updated_at)
                            VALUES (:id, 'Bad Role', 'badrole@example.com', 'ACTIVE', 'SUPERADMIN', :now, :now)
                            """)
                    .param("id", UUID.randomUUID())
                    .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                    .update();
            return null;
        }));
    }

    @Test
    void refreshTokensSchemaSupportsLifecycleIndexesNoTimestampDefaultsAndCascadeDelete() {
        // Verify no DB defaults on timestamp columns
        List<Map<String, Object>> columnDefaults = jdbcClient.sql("""
                        SELECT column_name, column_default
                        FROM information_schema.columns
                        WHERE table_schema = 'public'
                          AND table_name = 'refresh_tokens'
                          AND column_name IN ('id', 'expires_at', 'revoked_at', 'created_at')
                        """)
                .query()
                .listOfRows();
        assertThat(columnDefaults).hasSize(4);
        for (Map<String, Object> col : columnDefaults) {
            String name = (String) col.get("column_name");
            if ("id".equals(name)) {
                assertThat(String.valueOf(col.get("column_default"))).contains("gen_random_uuid()");
            } else {
                assertThat(col.get("column_default"))
                        .as("Timestamp column %s must not have a DB default", name)
                        .isNull();
            }
        }

        // Verify indexes on token_family_id and dealer_id
        List<String> indexDefs = jdbcClient.sql("""
                        SELECT indexdef
                        FROM pg_indexes
                        WHERE schemaname = 'public'
                          AND tablename = 'refresh_tokens'
                        """)
                .query(String.class)
                .list();
        assertThat(indexDefs).anySatisfy(def -> assertThat(def).contains("(token_family_id)"));
        assertThat(indexDefs).anySatisfy(def -> assertThat(def).contains("(dealer_id)"));

        // Verify DML lifecycle via app_runtime
        Instant now = Instant.parse("2026-12-01T12:00:00Z");
        OffsetDateTime createdAt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        OffsetDateTime expiresAt = OffsetDateTime.ofInstant(now.plusSeconds(86400), ZoneOffset.UTC);
        OffsetDateTime revokedAt = OffsetDateTime.ofInstant(now.plusSeconds(300), ZoneOffset.UTC);

        UUID dealerId = UUID.randomUUID();
        tenantTransactionTemplate.executeWithPrincipal(ADMIN_PRINCIPAL, false, () -> {
            jdbcClient.sql("""
                            INSERT INTO dealers (id, name, email, status, password_hash, role, created_at, updated_at)
                            VALUES (:id, 'Token Dealer', 'tokens@example.com', 'ACTIVE', 'argon2id-hash', 'DEALER', :now, :now)
                            """)
                    .param("id", dealerId)
                    .param("now", createdAt)
                    .update();
            return null;
        });

        UUID familyId = UUID.randomUUID();

        // Insert omitting id -> generated by gen_random_uuid()
        UUID token1Id = jdbcClient.sql("""
                        INSERT INTO refresh_tokens (dealer_id, token_family_id, token_hash, expires_at, created_at)
                        VALUES (:dealerId, :familyId, 'hash-1', :expiresAt, :createdAt)
                        RETURNING id
                        """)
                .param("dealerId", dealerId)
                .param("familyId", familyId)
                .param("expiresAt", expiresAt)
                .param("createdAt", createdAt)
                .query(UUID.class)
                .single();
        assertThat(token1Id).isNotNull();

        UUID token2Id = jdbcClient.sql("""
                        INSERT INTO refresh_tokens (dealer_id, token_family_id, token_hash, expires_at, created_at)
                        VALUES (:dealerId, :familyId, 'hash-2', :expiresAt, :createdAt)
                        RETURNING id
                        """)
                .param("dealerId", dealerId)
                .param("familyId", familyId)
                .param("expiresAt", expiresAt)
                .param("createdAt", createdAt)
                .query(UUID.class)
                .single();

        // Rotate token1 -> token2 via UPDATE
        int updated = jdbcClient.sql("""
                        UPDATE refresh_tokens
                        SET revoked_at = :revokedAt, replaced_by_id = :replacedById
                        WHERE id = :id
                        """)
                .param("revokedAt", revokedAt)
                .param("replacedById", token2Id)
                .param("id", token1Id)
                .update();
        assertThat(updated).isEqualTo(1);

        // Unique constraint on token_hash -> 23505
        assertSqlState("23505", () -> jdbcClient.sql("""
                        INSERT INTO refresh_tokens (dealer_id, token_family_id, token_hash, expires_at, created_at)
                        VALUES (:dealerId, :familyId, 'hash-2', :expiresAt, :createdAt)
                        """)
                .param("dealerId", dealerId)
                .param("familyId", familyId)
                .param("expiresAt", expiresAt)
                .param("createdAt", createdAt)
                .update());

        // Missing created_at or expires_at -> 23502 NOT NULL violation (no DB default)
        assertSqlState("23502", () -> jdbcClient.sql("""
                        INSERT INTO refresh_tokens (dealer_id, token_family_id, token_hash, expires_at)
                        VALUES (:dealerId, :familyId, 'hash-no-created', :expiresAt)
                        """)
                .param("dealerId", dealerId)
                .param("familyId", familyId)
                .param("expiresAt", expiresAt)
                .update());

        assertSqlState("23502", () -> jdbcClient.sql("""
                        INSERT INTO refresh_tokens (dealer_id, token_family_id, token_hash, created_at)
                        VALUES (:dealerId, :familyId, 'hash-no-expires', :createdAt)
                        """)
                .param("dealerId", dealerId)
                .param("familyId", familyId)
                .param("createdAt", createdAt)
                .update());

        // ON DELETE CASCADE from dealers
        tenantTransactionTemplate.executeWithPrincipal(ADMIN_PRINCIPAL, false, () -> {
            jdbcClient.sql("DELETE FROM dealers WHERE id = :id").param("id", dealerId).update();
            return null;
        });
        Long remainingTokens = jdbcClient.sql("SELECT count(*) FROM refresh_tokens WHERE dealer_id = :dealerId")
                .param("dealerId", dealerId)
                .query(Long.class)
                .single();
        assertThat(remainingTokens).isZero();
    }

    @Test
    void futureTablesCreatedByAppGrantDmlAutomaticallyToAppRuntime() throws SQLException {
        try (Connection migratorConn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement stmt = migratorConn.createStatement()) {
            stmt.execute("CREATE TABLE _lab2_default_priv_probe (id INT PRIMARY KEY, label TEXT NOT NULL)");
            try {
                jdbcClient.sql("INSERT INTO _lab2_default_priv_probe (id, label) VALUES (1, 'ok')").update();
                String label = jdbcClient.sql("SELECT label FROM _lab2_default_priv_probe WHERE id = 1")
                        .query(String.class)
                        .single();
                assertThat(label).isEqualTo("ok");
                jdbcClient.sql("UPDATE _lab2_default_priv_probe SET label = 'updated' WHERE id = 1").update();
                jdbcClient.sql("DELETE FROM _lab2_default_priv_probe WHERE id = 1").update();
            } finally {
                stmt.execute("DROP TABLE IF EXISTS _lab2_default_priv_probe");
            }
        }
    }

    private static void assertSqlState42501(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        assertSqlState("42501", callable);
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
