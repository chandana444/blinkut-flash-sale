package com.blinkut.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.blinkut.catalog.CatalogCache;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(name = "app.events-enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnExpression("'${app.role}' == 'catalog' || '${app.role}' == 'notification'")
public class EventConsumer {
    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final String role;
    private final CatalogCache cache;

    public EventConsumer(JdbcTemplate jdbc, StringRedisTemplate redis, ObjectMapper mapper,
                         CatalogCache cache, @Value("${app.role}") String role) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.mapper = mapper;
        this.role = role;
        this.cache = cache;
    }

    @Scheduled(fixedDelay = 1000)
    @Transactional
    public void consume() {
        jdbc.update("INSERT INTO stream_cursors (consumer, stream_id) VALUES (?, '0-0') ON CONFLICT DO NOTHING", role);
        String cursor = jdbc.queryForObject(
            "SELECT stream_id FROM stream_cursors WHERE consumer = ? FOR UPDATE", String.class, role);
        List<MapRecord<String, Object, Object>> entries = redis.opsForStream().read(
            StreamReadOptions.empty().count(100),
            StreamOffset.create(OutboxPublisher.STREAM, ReadOffset.from(cursor)));
        if (entries == null) {
            return;
        }
        for (MapRecord<String, Object, Object> entry : entries) {
            DomainEvent event;
            try {
                event = mapper.readValue((String) entry.getValue().get("event"), DomainEvent.class);
            } catch (JsonProcessingException exception) {
                throw new IllegalStateException("Invalid stream event " + entry.getId(), exception);
            }
            int inserted = jdbc.update("""
                INSERT INTO consumed_events (consumer, event_id) VALUES (?, ?) ON CONFLICT DO NOTHING
                """, role, event.event_id());
            if (inserted == 1) {
                apply(event);
            }
            jdbc.update("UPDATE stream_cursors SET stream_id = ? WHERE consumer = ?", entry.getId().getValue(), role);
        }
    }

    private void apply(DomainEvent event) {
        if ("catalog".equals(role) && "InventoryChanged".equals(event.event_type())) {
            var data = event.data();
            int changed = jdbc.update("""
                INSERT INTO catalog_stock (store_id, product_id, available, version) VALUES (?, ?, ?, ?)
                ON CONFLICT (store_id, product_id) DO UPDATE
                SET available = EXCLUDED.available, version = EXCLUDED.version
                WHERE catalog_stock.version < EXCLUDED.version
                """, data.get("store_id").asText(), data.get("product_id").asText(),
                data.get("available").asInt(), event.sequence());
            if (changed > 0) {
                cache.invalidateAfterCommit(data.get("store_id").asText());
            }
        }
        if ("notification".equals(role) && "OrderCompleted".equals(event.event_type())) {
            var data = event.data();
            String status = data.get("status").asText();
            String message = "CONFIRMED".equals(status) ? "Your order has been confirmed." : "Your order was cancelled.";
            jdbc.update("""
                INSERT INTO notifications (event_id, user_id, order_id, message)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, event.event_id(), data.get("user_id").asText(),
                java.util.UUID.fromString(data.get("order_id").asText()), message);
        }
    }
}
