package com.blinkut.events;

import com.blinkut.auth.RequireAuthentication;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequireAuthentication(RequireAuthentication.Mode.SERVICE)
@ConditionalOnProperty(name = "app.role", havingValue = "inventory")
public class InternalEventReplayController {
    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;

    public InternalEventReplayController(JdbcTemplate jdbc, StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.redis = redis;
    }

    public record ReplayRequest(String action, String consumer, String stream_id, String payload_base64) {}
    public record DeadLetter(String consumer, String stream_id, UUID event_id, String error, java.time.Instant failed_at) {}

    @GetMapping("/internal/events/dead-letters")
    public List<DeadLetter> deadLetters() {
        return jdbc.query("""
            SELECT consumer, stream_id, event_id, error, failed_at
            FROM dead_letter_events ORDER BY failed_at
            """, (rs, row) -> new DeadLetter(rs.getString("consumer"), rs.getString("stream_id"),
                rs.getObject("event_id", UUID.class), rs.getString("error"), rs.getTimestamp("failed_at").toInstant()));
    }

    @PostMapping("/internal/events/replay")
    @Transactional
    public Map<String, Object> replay(@RequestBody ReplayRequest request) {
        if (request == null || request.action() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Replay action is required");
        }
        return switch (request.action()) {
            case "republish" -> Map.of("action", "republish", "events", jdbc.update(
                "UPDATE outbox SET published_at = NULL"));
            case "reset-cursors" -> Map.of("action", "reset-cursors", "cursors", jdbc.update(
                "DELETE FROM stream_cursors"));
            case "rebuild-catalog" -> rebuildCatalog();
            case "replay-dead-letter" -> replayDeadLetter(request);
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown replay action");
        };
    }

    private Map<String, Object> rebuildCatalog() {
        int projectionRows = jdbc.update("DELETE FROM catalog_stock");
        jdbc.update("DELETE FROM consumed_events WHERE consumer = 'catalog'");
        jdbc.update("DELETE FROM stream_cursors WHERE consumer = 'catalog'");
        int events = jdbc.update("UPDATE outbox SET published_at = NULL");
        return Map.of("action", "rebuild-catalog", "projection_rows", projectionRows, "events", events);
    }

    private Map<String, Object> replayDeadLetter(ReplayRequest request) {
        if (!("catalog".equals(request.consumer()) || "notification".equals(request.consumer()))
                || request.stream_id() == null || !request.stream_id().matches("[0-9]+-[0-9]+")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid consumer or stream ID");
        }
        String payload = jdbc.query("""
            SELECT event_payload FROM dead_letter_events
            WHERE consumer = ? AND stream_id = ?
            """, rs -> rs.next() ? rs.getString("event_payload") : null,
            request.consumer(), request.stream_id());
        if (request.payload_base64() != null && !request.payload_base64().isBlank()) {
            try {
                payload = new String(Base64.getDecoder().decode(request.payload_base64()), java.nio.charset.StandardCharsets.UTF_8);
            } catch (IllegalArgumentException exception) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid base64 event payload");
            }
        }
        if (payload == null || payload.isBlank()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Dead-letter event or payload not found");
        }
        redis.opsForStream().add(OutboxPublisher.STREAM, Map.of("event", payload));
        int deleted = jdbc.update("DELETE FROM dead_letter_events WHERE consumer = ? AND stream_id = ?",
            request.consumer(), request.stream_id());
        if (deleted == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Dead-letter event not found");
        }
        return Map.of("action", "replay-dead-letter", "consumer", request.consumer(), "stream_id", request.stream_id());
    }
}
