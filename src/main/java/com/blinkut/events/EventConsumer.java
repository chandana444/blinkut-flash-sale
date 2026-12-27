package com.blinkut.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.blinkut.catalog.CatalogCache;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.UUID;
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
    private final Counter deadLetters;

    public EventConsumer(JdbcTemplate jdbc, StringRedisTemplate redis, ObjectMapper mapper,
                         CatalogCache cache, @Value("${app.role}") String role, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.mapper = mapper;
        this.role = role;
        this.cache = cache;
        this.deadLetters = metrics.counter("blinkut.events.dead_letter", "consumer", role);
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
            String payload = (String) entry.getValue().get("event");
            DomainEvent event;
            try {
                event = decodeAndValidate(payload);
            } catch (JsonProcessingException | InvalidStreamEvent exception) {
                deadLetter(entry.getId().getValue(), extractEventId(payload), payload, exception);
                advance(entry.getId().getValue());
                continue;
            }

            Integer alreadyConsumed = jdbc.queryForObject("""
                SELECT count(*) FROM consumed_events WHERE consumer = ? AND event_id = ?
                """, Integer.class, role, event.event_id());
            if (alreadyConsumed == null || alreadyConsumed == 0) {
                apply(event);
                jdbc.update("""
                    INSERT INTO consumed_events (consumer, event_id) VALUES (?, ?) ON CONFLICT DO NOTHING
                    """, role, event.event_id());
            }
            advance(entry.getId().getValue());
        }
    }

    private DomainEvent decodeAndValidate(String payload) throws JsonProcessingException {
        DomainEvent event;
        try {
            event = mapper.readValue(payload, DomainEvent.class);
        } catch (IllegalArgumentException exception) {
            throw new InvalidStreamEvent("Missing event payload", exception);
        }
        if (event == null || event.event_id() == null || blank(event.event_type())
                || blank(event.aggregate_id()) || event.sequence() < 1 || event.occurred_at() == null
                || blank(event.correlation_id()) || event.data() == null || !event.data().isObject()) {
            throw new InvalidStreamEvent("Event envelope is incomplete");
        }
        JsonNode data = event.data();
        if ("InventoryChanged".equals(event.event_type())) {
            if (blank(data.path("store_id").asText(null)) || blank(data.path("product_id").asText(null))
                    || !data.path("available").isIntegralNumber() || data.path("available").asInt() < 0) {
                throw new InvalidStreamEvent("InventoryChanged data is invalid");
            }
        } else if ("OrderCompleted".equals(event.event_type())) {
            try {
                UUID.fromString(data.path("order_id").asText(""));
            } catch (IllegalArgumentException exception) {
                throw new InvalidStreamEvent("OrderCompleted order_id is invalid", exception);
            }
            String status = data.path("status").asText("");
            if (blank(data.path("user_id").asText(null))
                    || !("CONFIRMED".equals(status) || "CANCELLED".equals(status))) {
                throw new InvalidStreamEvent("OrderCompleted data is invalid");
            }
        } else {
            throw new InvalidStreamEvent("Unsupported event type " + event.event_type());
        }
        return event;
    }

    private void deadLetter(String streamId, UUID eventId, String payload, Exception exception) {
        String message = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
        jdbc.update("""
            INSERT INTO dead_letter_events (consumer, stream_id, event_id, event_payload, error)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (consumer, stream_id) DO NOTHING
            """, role, streamId, eventId, payload == null ? "" : payload,
            message.substring(0, Math.min(message.length(), 1000)));
        deadLetters.increment();
    }

    private UUID extractEventId(String payload) {
        try {
            String id = mapper.readTree(payload).path("event_id").asText("");
            return id.isBlank() ? null : UUID.fromString(id);
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            return null;
        }
    }

    private void advance(String streamId) {
        jdbc.update("UPDATE stream_cursors SET stream_id = ? WHERE consumer = ?", streamId, role);
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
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

    private static final class InvalidStreamEvent extends RuntimeException {
        InvalidStreamEvent(String message) { super(message); }
        InvalidStreamEvent(String message, Throwable cause) { super(message, cause); }
    }
}
