package com.flashdrop.api.repository;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

@Repository
public class DealerRepository {

    private static final RowMapper<Dealer> ROW_MAPPER = (rs, rowNum) -> new Dealer(
            rs.getObject("id", UUID.class),
            rs.getString("name"),
            rs.getString("email"),
            rs.getString("status"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
            rs.getObject("updated_at", OffsetDateTime.class).toInstant()
    );

    private final JdbcClient jdbcClient;

    public DealerRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public void insert(Dealer dealer) {
        jdbcClient.sql("""
                        INSERT INTO dealers (id, name, email, status, created_at, updated_at)
                        VALUES (:id, :name, :email, :status, :createdAt, :updatedAt)
                        """)
                .param("id", dealer.id())
                .param("name", dealer.name())
                .param("email", dealer.email())
                .param("status", dealer.status())
                .param("createdAt", OffsetDateTime.ofInstant(dealer.createdAt(), ZoneOffset.UTC))
                .param("updatedAt", OffsetDateTime.ofInstant(dealer.updatedAt(), ZoneOffset.UTC))
                .update();
    }

    public Optional<Dealer> findById(UUID id) {
        return jdbcClient.sql("""
                        SELECT id, name, email, status, created_at, updated_at
                        FROM dealers
                        WHERE id = :id
                        """)
                .param("id", id)
                .query(ROW_MAPPER)
                .optional();
    }
}
