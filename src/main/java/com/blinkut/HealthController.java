package com.blinkut;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.Map;

@RestController
public class HealthController {
    private final String role;
    private final JdbcTemplate jdbc;
    private final RedisConnectionFactory redis;

    public HealthController(@Value("${app.role}") String role, JdbcTemplate jdbc,
                            RedisConnectionFactory redis) {
        this.role = role;
        this.jdbc = jdbc;
        this.redis = redis;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, String>> health() {
        return ResponseEntity.ok(Map.of("status", "UP", "role", role));
    }

    @GetMapping("/ready")
    public ResponseEntity<Map<String, String>> ready() {
        String database = checkDatabase();
        String keyValue = "catalog".equals(role) ? "NOT_REQUIRED" : checkRedis();
        boolean healthy = "UP".equals(database)
            && ("catalog".equals(role) || "UP".equals(keyValue));
        return ResponseEntity.status(healthy ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
            .body(Map.of("status", healthy ? "UP" : "DOWN", "role", role,
                "database", database, "redis", keyValue));
    }

    private String checkDatabase() {
        try {
            jdbc.queryForObject("SELECT 1", Integer.class);
            return "UP";
        } catch (RuntimeException exception) {
            return "DOWN";
        }
    }

    private String checkRedis() {
        try (var connection = redis.getConnection()) {
            return "PONG".equalsIgnoreCase(connection.ping()) ? "UP" : "DOWN";
        } catch (RuntimeException exception) {
            return "DOWN";
        }
    }
}
