package com.flashdrop.api.repository;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

@Repository
public class RefreshTokenRepository {

    private static final RowMapper<RefreshToken> ROW_MAPPER = (rs, rowNum) -> {
        OffsetDateTime revokedAtOdt = rs.getObject("revoked_at", OffsetDateTime.class);
        return new RefreshToken(
                rs.getObject("id", UUID.class),
                rs.getObject("dealer_id", UUID.class),
                rs.getObject("token_family_id", UUID.class),
                rs.getString("token_hash"),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                revokedAtOdt != null ? revokedAtOdt.toInstant() : null,
                rs.getObject("replaced_by_id", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class).toInstant()
        );
    };

    private final JdbcClient jdbcClient;

    public RefreshTokenRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public void insert(RefreshToken token) {
        OffsetDateTime revokedAt = token.revokedAt() != null
                ? OffsetDateTime.ofInstant(token.revokedAt(), ZoneOffset.UTC)
                : null;
        jdbcClient.sql("""
                        INSERT INTO refresh_tokens (
                            id, dealer_id, token_family_id, token_hash, expires_at,
                            revoked_at, replaced_by_id, created_at
                        )
                        VALUES (
                            :id, :dealerId, :tokenFamilyId, :tokenHash, :expiresAt,
                            :revokedAt, :replacedById, :createdAt
                        )
                        """)
                .param("id", token.id())
                .param("dealerId", token.dealerId())
                .param("tokenFamilyId", token.tokenFamilyId())
                .param("tokenHash", token.tokenHash())
                .param("expiresAt", OffsetDateTime.ofInstant(token.expiresAt(), ZoneOffset.UTC))
                .param("revokedAt", revokedAt, Types.TIMESTAMP_WITH_TIMEZONE)
                .param("replacedById", token.replacedById(), Types.OTHER)
                .param("createdAt", OffsetDateTime.ofInstant(token.createdAt(), ZoneOffset.UTC))
                .update();
    }

    public Optional<RefreshToken> findByTokenHashForUpdate(String tokenHash) {
        return jdbcClient.sql("""
                        SELECT id, dealer_id, token_family_id, token_hash, expires_at,
                               revoked_at, replaced_by_id, created_at
                        FROM refresh_tokens
                        WHERE token_hash = :tokenHash
                        FOR UPDATE
                        """)
                .param("tokenHash", tokenHash)
                .query(ROW_MAPPER)
                .optional();
    }

    public Optional<RefreshToken> findByTokenHash(String tokenHash) {
        return jdbcClient.sql("""
                        SELECT id, dealer_id, token_family_id, token_hash, expires_at,
                               revoked_at, replaced_by_id, created_at
                        FROM refresh_tokens
                        WHERE token_hash = :tokenHash
                        """)
                .param("tokenHash", tokenHash)
                .query(ROW_MAPPER)
                .optional();
    }

    public int markRotated(UUID id, Instant revokedAt, UUID replacedById) {
        return jdbcClient.sql("""
                        UPDATE refresh_tokens
                        SET revoked_at = :revokedAt,
                            replaced_by_id = :replacedById
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("revokedAt", OffsetDateTime.ofInstant(revokedAt, ZoneOffset.UTC))
                .param("replacedById", replacedById)
                .update();
    }

    public int revokeFamily(UUID tokenFamilyId, Instant revokedAt) {
        return jdbcClient.sql("""
                        UPDATE refresh_tokens
                        SET revoked_at = :revokedAt
                        WHERE token_family_id = :tokenFamilyId
                          AND revoked_at IS NULL
                        """)
                .param("tokenFamilyId", tokenFamilyId)
                .param("revokedAt", OffsetDateTime.ofInstant(revokedAt, ZoneOffset.UTC))
                .update();
    }
}
