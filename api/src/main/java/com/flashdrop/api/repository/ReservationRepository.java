package com.flashdrop.api.repository;

import com.flashdrop.api.security.TenantTransactionTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class ReservationRepository {

    private static final RowMapper<Reservation> RESERVATION_ROW_MAPPER = (rs, rowNum) -> new Reservation(
            rs.getObject("id", UUID.class),
            rs.getObject("dealer_id", UUID.class),
            rs.getString("idempotency_key"),
            rs.getString("status"),
            rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
            rs.getObject("updated_at", OffsetDateTime.class).toInstant()
    );

    private static final RowMapper<ReservationItem> ITEM_ROW_MAPPER = (rs, rowNum) -> new ReservationItem(
            rs.getObject("reservation_id", UUID.class),
            rs.getObject("sku_id", UUID.class),
            rs.getInt("quantity"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant()
    );

    private final JdbcClient jdbcClient;
    private final TenantTransactionTemplate tenantTransactionTemplate;

    public ReservationRepository(JdbcClient jdbcClient, TenantTransactionTemplate tenantTransactionTemplate) {
        this.jdbcClient = jdbcClient;
        this.tenantTransactionTemplate = tenantTransactionTemplate;
    }

    public void insertReservation(Reservation reservation) {
        tenantTransactionTemplate.executeWithoutResult(() -> jdbcClient.sql("""
                        INSERT INTO reservations (
                            id, dealer_id, idempotency_key, status, expires_at, created_at, updated_at
                        )
                        VALUES (
                            :id, :dealerId, :idempotencyKey, :status, :expiresAt, :createdAt, :updatedAt
                        )
                        """)
                .param("id", reservation.id())
                .param("dealerId", reservation.dealerId())
                .param("idempotencyKey", reservation.idempotencyKey(), Types.VARCHAR)
                .param("status", reservation.status())
                .param("expiresAt", OffsetDateTime.ofInstant(reservation.expiresAt(), ZoneOffset.UTC))
                .param("createdAt", OffsetDateTime.ofInstant(reservation.createdAt(), ZoneOffset.UTC))
                .param("updatedAt", OffsetDateTime.ofInstant(reservation.updatedAt(), ZoneOffset.UTC))
                .update());
    }

    public void insertItem(ReservationItem item) {
        tenantTransactionTemplate.executeWithoutResult(() -> jdbcClient.sql("""
                        INSERT INTO reservation_items (reservation_id, sku_id, quantity, created_at)
                        VALUES (:reservationId, :skuId, :quantity, :createdAt)
                        """)
                .param("reservationId", item.reservationId())
                .param("skuId", item.skuId())
                .param("quantity", item.quantity())
                .param("createdAt", OffsetDateTime.ofInstant(item.createdAt(), ZoneOffset.UTC))
                .update());
    }

    public Optional<Reservation> findById(UUID id) {
        return tenantTransactionTemplate.executeReadOnly(() -> jdbcClient.sql("""
                        SELECT id, dealer_id, idempotency_key, status, expires_at, created_at, updated_at
                        FROM reservations
                        WHERE id = :id
                        """)
                .param("id", id)
                .query(RESERVATION_ROW_MAPPER)
                .optional());
    }

    public List<ReservationItem> findItemsByReservationId(UUID reservationId) {
        return tenantTransactionTemplate.executeReadOnly(() -> jdbcClient.sql("""
                        SELECT reservation_id, sku_id, quantity, created_at
                        FROM reservation_items
                        WHERE reservation_id = :reservationId
                        ORDER BY sku_id ASC
                        """)
                .param("reservationId", reservationId)
                .query(ITEM_ROW_MAPPER)
                .list());
    }

    public List<Reservation> findAll() {
        return tenantTransactionTemplate.executeReadOnly(() -> jdbcClient.sql("""
                        SELECT id, dealer_id, idempotency_key, status, expires_at, created_at, updated_at
                        FROM reservations
                        ORDER BY created_at DESC, id ASC
                        """)
                .query(RESERVATION_ROW_MAPPER)
                .list());
    }
}
