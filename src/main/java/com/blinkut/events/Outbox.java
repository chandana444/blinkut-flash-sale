package com.blinkut.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Outbox {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public Outbox(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void inventoryChanged(String store, String product) {
        Map<String, Object> stock = jdbc.queryForMap("""
            UPDATE inventory SET version = version + 1
            WHERE store_id = ? AND product_id = ?
            RETURNING available, version
            """, store, product);
        String aggregate = "inventory:" + store.length() + ":" + store + ":" + product;
        append("InventoryChanged", aggregate, ((Number) stock.get("version")).longValue(),
            Map.of("store_id", store, "product_id", product, "available", stock.get("available")));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void orderCompleted(UUID order, String user, String status) {
        append("OrderCompleted", "order:" + order, 1,
            Map.of("order_id", order, "user_id", user, "status", status));
    }

    private void append(String type, String aggregate, long sequence, Map<String, ?> data) {
        UUID id = UUID.randomUUID();
        String correlation = MDC.get("correlation_id");
        if (correlation == null) {
            correlation = id.toString();
        }
        DomainEvent event = new DomainEvent(id, type, aggregate, sequence, Instant.now(),
            correlation, mapper.valueToTree(data));
        try {
            jdbc.update("""
                INSERT INTO outbox (event_id, aggregate_id, sequence, event)
                VALUES (?, ?, ?, ?::jsonb)
                """, id, aggregate, sequence, mapper.writeValueAsString(event));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot serialize event", exception);
        }
    }
}
