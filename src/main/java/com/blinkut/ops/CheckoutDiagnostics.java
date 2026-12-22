package com.blinkut.ops;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class CheckoutDiagnostics {
    private final JdbcTemplate jdbc;

    public CheckoutDiagnostics(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> analyze(Instant start, Instant end) {
        if (!end.isAfter(start) || Duration.between(start, end).compareTo(Duration.ofHours(24)) > 0) {
            throw new IllegalArgumentException("Use an increasing time window of at most 24 hours");
        }
        Timestamp from = Timestamp.from(start);
        Timestamp to = Timestamp.from(end);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("start", start.toString());
        result.put("end", end.toString());
        result.put("request_metrics", jdbc.queryForMap("""
            SELECT count(*) AS requests,
              count(*) FILTER (WHERE status >= 400) AS errors,
              coalesce(percentile_cont(0.95) WITHIN GROUP (ORDER BY duration_ms), 0) AS p95_ms
            FROM request_observations
            WHERE service = 'checkout' AND observed_at >= ? AND observed_at < ?
              AND route LIKE '/api/%'
            """, from, to));
        result.put("error_breakdown", jdbc.queryForList("""
            SELECT route, status, detail, count(*) AS count
            FROM request_observations
            WHERE service = 'checkout' AND observed_at >= ? AND observed_at < ?
              AND status >= 400
            GROUP BY route, status, detail ORDER BY count DESC LIMIT 20
            """, from, to));
        result.put("error_examples", jdbc.queryForList("""
            SELECT observed_at, route, status, detail, correlation_id
            FROM request_observations
            WHERE service = 'checkout' AND observed_at >= ? AND observed_at < ? AND status >= 400
            ORDER BY observed_at DESC LIMIT 10
            """, from, to));
        result.put("recent_order_states", jdbc.queryForList("""
            SELECT status, payment_state, mock_result, count(*) AS count
            FROM purchase_orders
            WHERE updated_at >= ? AND updated_at < ?
            GROUP BY status, payment_state, mock_result ORDER BY count DESC
            """, from, to));
        result.put("interpretation", "Counts describe recorded requests and current states of orders last updated in the window. "
            + "Compare with an earlier window to establish a spike. Telemetry may be incomplete if the bounded log queue dropped records.");
        return result;
    }
}
