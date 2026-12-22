package com.blinkut.events;

import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(name = "app.role", havingValue = "inventory")
public class InventoryBootstrap {
    private final JdbcTemplate jdbc;
    private final Outbox outbox;

    public InventoryBootstrap(JdbcTemplate jdbc, Outbox outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    private record Product(String store, String product) {}

    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void publishExistingStock() {
        List<Product> products = jdbc.query("""
            SELECT store_id, product_id FROM inventory WHERE version = 0
            """, (rs, row) -> new Product(rs.getString("store_id"), rs.getString("product_id")));
        for (Product product : products) {
            outbox.inventoryChanged(product.store(), product.product());
        }
    }
}
