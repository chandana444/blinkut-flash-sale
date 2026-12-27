package com.blinkut.inventory;

import com.blinkut.events.Outbox;
import java.util.List;
import java.util.UUID;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(name = "app.role", havingValue = "inventory")
public class InventoryService {
    private static final int MAX_RESERVATION_QTY = 5;
    private final JdbcTemplate jdbc;
    private final Outbox outbox;

    public InventoryService(JdbcTemplate jdbc, Outbox outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    @Transactional
    public UUID reserve(String storeId, String productId, int qty, String userId) {
        return reserve(storeId, productId, qty, userId, null);
    }

    @Transactional
    public UUID reserve(String storeId, String productId, int qty, String userId, String idempotencyKey) {
        if (qty <= 0) {
            throw new IllegalArgumentException("Quantity must be positive");
        }
        if (qty > MAX_RESERVATION_QTY) {
            throw new PurchaseLimitException();
        }
        if (idempotencyKey != null && idempotencyKey.length() > 200) {
            throw new IllegalArgumentException("Idempotency-Key must be at most 200 characters");
        }
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class,
                "idempotency:" + userId + ":" + idempotencyKey);
        }
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class,
            "purchase:" + userId + ":" + storeId + ":" + productId);
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            List<ExistingReservation> existing = jdbc.query("""
                SELECT id, store_id, product_id, qty FROM reservations
                WHERE user_id = ? AND idempotency_key = ?
                """, (rs, row) -> new ExistingReservation(rs.getObject("id", UUID.class),
                    rs.getString("store_id"), rs.getString("product_id"), rs.getInt("qty")),
                userId, idempotencyKey);
            if (!existing.isEmpty()) {
                ExistingReservation prior = existing.get(0);
                if (!prior.storeId().equals(storeId) || !prior.productId().equals(productId) || prior.qty() != qty) {
                    throw new IdempotencyConflictException();
                }
                return prior.id();
            }
        }
        Integer reservedByUser = jdbc.queryForObject("""
            SELECT COALESCE(SUM(qty), 0)::integer FROM reservations
            WHERE user_id = ? AND store_id = ? AND product_id = ?
              AND (status = 'CONFIRMED' OR (status = 'HELD' AND expires_at > clock_timestamp()))
            """, Integer.class, userId, storeId, productId);
        if (reservedByUser != null && reservedByUser + qty > MAX_RESERVATION_QTY) {
            throw new PurchaseLimitException();
        }
        int updated = jdbc.update("""
            UPDATE inventory SET available = available - ?
            WHERE store_id = ? AND product_id = ? AND available >= ?
            """, qty, storeId, productId, qty);
        if (updated == 0) {
            throw new SoldOutException();
        }
        UUID id = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO reservations (id, store_id, product_id, qty, status, expires_at, user_id, idempotency_key)
            VALUES (?, ?, ?, ?, 'HELD', now() + interval '1 minute', ?, ?)
            """, id, storeId, productId, qty, userId,
            idempotencyKey == null || idempotencyKey.isBlank() ? null : idempotencyKey);
        outbox.inventoryChanged(storeId, productId);
        return id;
    }

    @Transactional
    public boolean confirm(UUID reservationId) {
        return jdbc.update("""
            UPDATE reservations SET status = 'CONFIRMED', confirmed_at = clock_timestamp()
            WHERE id = ? AND status = 'HELD' AND expires_at > clock_timestamp()
            """, reservationId) == 1;
    }

    @Transactional
    public boolean extend(UUID reservationId, String userId) {
        return jdbc.update("""
            UPDATE reservations SET expires_at = clock_timestamp() + interval '60 seconds'
            WHERE id = ? AND user_id = ? AND status = 'HELD' AND expires_at > clock_timestamp()
            """, reservationId, userId) == 1;
    }

    @Transactional
    public boolean release(UUID reservationId) {
        List<HeldStock> released = jdbc.query("""
            UPDATE reservations SET status = 'RELEASED'
            WHERE id = ? AND status = 'HELD'
            RETURNING store_id, product_id, qty
            """, (rs, row) -> new HeldStock(rs.getString("store_id"),
                rs.getString("product_id"), rs.getInt("qty")), reservationId);
        if (released.isEmpty()) {
            return false;
        }
        HeldStock stock = released.get(0);
        jdbc.update("""
            UPDATE inventory SET available = available + ?
            WHERE store_id = ? AND product_id = ?
            """, stock.qty(), stock.storeId(), stock.productId());
        outbox.inventoryChanged(stock.storeId(), stock.productId());
        return true;
    }

    @Scheduled(fixedDelayString = "${app.expiry-interval-ms:5000}")
    @Transactional
    public void expireReservations() {
        List<HeldStock> expired = jdbc.query("""
            UPDATE reservations SET status = 'RELEASED'
            WHERE id IN (
                SELECT id FROM reservations
                WHERE status = 'HELD' AND expires_at <= clock_timestamp()
                ORDER BY expires_at
                LIMIT 100
                FOR UPDATE SKIP LOCKED
            )
            RETURNING store_id, product_id, qty
            """, (rs, row) -> new HeldStock(rs.getString("store_id"),
                rs.getString("product_id"), rs.getInt("qty")));
        for (HeldStock stock : expired) {
            jdbc.update("""
                UPDATE inventory SET available = available + ?
                WHERE store_id = ? AND product_id = ?
                """, stock.qty(), stock.storeId(), stock.productId());
            outbox.inventoryChanged(stock.storeId(), stock.productId());
        }
    }

    private record HeldStock(String storeId, String productId, int qty) {}
    private record ExistingReservation(UUID id, String storeId, String productId, int qty) {}

    public static class SoldOutException extends RuntimeException {}
    public static class PurchaseLimitException extends RuntimeException {}
    public static class IdempotencyConflictException extends RuntimeException {}
}
