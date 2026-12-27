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
    private static final org.springframework.data.redis.core.script.DefaultRedisScript<Long> TRIM_BEFORE =
        new org.springframework.data.redis.core.script.DefaultRedisScript<>(
            "return redis.call('XTRIM', KEYS[1], 'MINID', ARGV[1])", Long.class);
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
            ORDER BY created_at, aggregate_id, sequence LIMIT 100
            """, (rs, row) -> new Pending(rs.getObject("event_id", java.util.UUID.class),
                rs.getString("event")));
        for (Pending item : pending) {
            redis.opsForStream().add(STREAM, Map.of("event", item.event()));
            jdbc.update("UPDATE outbox SET published_at = now() WHERE event_id = ?", item.id());
        }
        trimAcknowledgedEntries();
    }

    private void trimAcknowledgedEntries() {
        List<String> cursors = jdbc.query("SELECT stream_id FROM stream_cursors ORDER BY consumer",
            (rs, row) -> rs.getString("stream_id"));
        if (cursors.size() < 2) {
            return;
        }
        String slowest = cursors.stream().min(OutboxPublisher::compareStreamIds).orElse(null);
        if (slowest != null && !"0-0".equals(slowest)) {
            redis.execute(TRIM_BEFORE, List.of(STREAM), slowest);
        }
    }

    private static int compareStreamIds(String left, String right) {
        String[] a = left.split("-", 2);
        String[] b = right.split("-", 2);
        int milliseconds = Long.compare(Long.parseLong(a[0]), Long.parseLong(b[0]));
        return milliseconds != 0 ? milliseconds : Long.compare(Long.parseLong(a[1]), Long.parseLong(b[1]));
    }

    private record Pending(java.util.UUID id, String event) {}
}
