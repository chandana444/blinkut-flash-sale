package com.blinkut.inventory;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class InventoryService {
    private final JdbcTemplate jdbc;

    public InventoryService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public UUID reserve(String storeId, String productId, int qty) {
        if (qty <= 0) {
            throw new IllegalArgumentException("Quantity must be positive");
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
            INSERT INTO reservations (id, store_id, product_id, qty, status, expires_at)
            VALUES (?, ?, ?, ?, 'HELD', now() + interval '5 minutes')
            """, id, storeId, productId, qty);
        return id;
    }

    public static class SoldOutException extends RuntimeException {}
}
