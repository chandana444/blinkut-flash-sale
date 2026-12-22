package com.blinkut.ops;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.ArrayBlockingQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class RequestTelemetry {
    private static final Logger log = LoggerFactory.getLogger(RequestTelemetry.class);
    private final ArrayBlockingQueue<Observation> queue = new ArrayBlockingQueue<>(10000);
    private final JdbcTemplate jdbc;
    private final Counter dropped;
    private final String role;

    public record Observation(Instant time, String route, int status, double durationMs,
                              String correlation, String detail) {}

    public RequestTelemetry(JdbcTemplate jdbc, MeterRegistry metrics, @Value("${app.role}") String role) {
        this.jdbc = jdbc;
        this.role = role;
        this.dropped = metrics.counter("ops.observations.dropped", "service", role);
    }

    public void record(Observation observation) {
        if (!queue.offer(observation)) {
            dropped.increment();
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void flush() {
        ArrayList<Observation> batch = new ArrayList<>();
        queue.drainTo(batch, 500);
        if (batch.isEmpty()) {
            return;
        }
        try {
            jdbc.batchUpdate("""
                INSERT INTO request_observations
                (observed_at, service, route, status, duration_ms, correlation_id, detail)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, batch, batch.size(), (statement, item) -> {
                statement.setTimestamp(1, Timestamp.from(item.time()));
                statement.setString(2, role);
                statement.setString(3, item.route());
                statement.setInt(4, item.status());
                statement.setDouble(5, item.durationMs());
                statement.setString(6, item.correlation());
                statement.setString(7, item.detail());
            });
        } catch (RuntimeException exception) {
            dropped.increment(batch.size());
            log.warn("Could not persist {} operations observations", batch.size(), exception);
        }
    }

    @Scheduled(cron = "0 20 3 * * *")
    public void expire() {
        jdbc.update("DELETE FROM request_observations WHERE observed_at < now() - interval '7 days'");
    }
}
