package com.flashdrop.api.repository;

import com.flashdrop.api.security.TenantTransactionTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class DealerRepository {

    private static final RowMapper<Dealer> ROW_MAPPER = (rs, rowNum) -> new Dealer(
            rs.getObject("id", UUID.class),
            rs.getString("name"),
            rs.getString("email"),
            rs.getString("status"),
            rs.getString("password_hash"),
            rs.getString("role"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
            rs.getObject("updated_at", OffsetDateTime.class).toInstant()
    );

    private static final RowMapper<DealerAuthRecord> AUTH_ROW_MAPPER = (rs, rowNum) -> new DealerAuthRecord(
            rs.getObject("id", UUID.class),
            rs.getString("email"),
            rs.getString("password_hash"),
            rs.getString("role")
    );

    private final JdbcClient jdbcClient;
    private final TenantTransactionTemplate tenantTransactionTemplate;

    public DealerRepository(JdbcClient jdbcClient, TenantTransactionTemplate tenantTransactionTemplate) {
        this.jdbcClient = jdbcClient;
        this.tenantTransactionTemplate = tenantTransactionTemplate;
    }

    public void insert(Dealer dealer) {
        tenantTransactionTemplate.executeWithoutResult(() -> jdbcClient.sql("""
                        INSERT INTO dealers (id, name, email, status, password_hash, role, created_at, updated_at)
                        VALUES (:id, :name, :email, :status, :passwordHash, :role, :createdAt, :updatedAt)
                        """)
                .param("id", dealer.id())
                .param("name", dealer.name())
                .param("email", dealer.email())
                .param("status", dealer.status())
                .param("passwordHash", dealer.passwordHash())
                .param("role", dealer.role())
                .param("createdAt", OffsetDateTime.ofInstant(dealer.createdAt(), ZoneOffset.UTC))
                .param("updatedAt", OffsetDateTime.ofInstant(dealer.updatedAt(), ZoneOffset.UTC))
                .update());
    }

    public Optional<Dealer> findById(UUID id) {
        return tenantTransactionTemplate.executeReadOnly(() -> jdbcClient.sql("""
                        SELECT id, name, email, status, password_hash, role, created_at, updated_at
                        FROM dealers
                        WHERE id = :id
                        """)
                .param("id", id)
                .query(ROW_MAPPER)
                .optional());
    }

    public Optional<DealerAuthRecord> findAuthByEmail(String email) {
        return jdbcClient.sql("""
                        SELECT id, email, password_hash, role
                        FROM public.auth_lookup_dealer_by_email(:email)
                        """)
                .param("email", email)
                .query(AUTH_ROW_MAPPER)
                .optional();
    }

    public List<Dealer> findAll() {
        return tenantTransactionTemplate.executeReadOnly(() -> jdbcClient.sql("""
                        SELECT id, name, email, status, password_hash, role, created_at, updated_at
                        FROM dealers
                        ORDER BY created_at DESC, id ASC
                        """)
                .query(ROW_MAPPER)
                .list());
    }
}
