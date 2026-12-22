package com.blinkut.events;

import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(name = "app.events-enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnExpression("'${app.role}' == 'inventory' || '${app.role}' == 'checkout'")
public class OutboxPublisher {
    public static final String STREAM = "blinkut:events";
    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;

    public OutboxPublisher(JdbcTemplate jdbc, StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.redis = redis;
    }

    @Scheduled(fixedDelay = 1000)
    @Transactional
    public void publish() {
        Boolean locked = jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(4827191)", Boolean.class);
        if (!Boolean.TRUE.equals(locked)) {
            return;
        }
        List<Pending> pending = jdbc.query("""
            SELECT event_id, event::text AS event FROM outbox
            WHERE published_at IS NULL
            ORDER BY aggregate_id, sequence LIMIT 100
            """, (rs, row) -> new Pending(rs.getObject("event_id", java.util.UUID.class),
                rs.getString("event")));
        for (Pending item : pending) {
            redis.opsForStream().add(STREAM, Map.of("event", item.event()));
            jdbc.update("UPDATE outbox SET published_at = now() WHERE event_id = ?", item.id());
        }
    }

    private record Pending(java.util.UUID id, String event) {}
}
