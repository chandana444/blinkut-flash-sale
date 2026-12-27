package com.blinkut;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;

class HealthControllerTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final RedisConnectionFactory redis = mock(RedisConnectionFactory.class);
    private final RedisConnection connection = mock(RedisConnection.class);

    @Test
    void livenessDoesNotDependOnPostgresOrRedis() {
        var response = new HealthController("inventory", jdbc, redis).health();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("status", "UP");
        verifyNoInteractions(jdbc, redis);
    }

    @Test
    void readinessReportsUpOnlyWhenRequiredDependenciesRespond() {
        when(jdbc.queryForObject("SELECT 1", Integer.class)).thenReturn(1);
        when(redis.getConnection()).thenReturn(connection);
        when(connection.ping()).thenReturn("PONG");

        var response = new HealthController("inventory", jdbc, redis).ready();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("database", "UP").containsEntry("redis", "UP");
    }

    @Test
    void reportsDownWhenRedisIsUnavailable() {
        when(jdbc.queryForObject("SELECT 1", Integer.class)).thenReturn(1);
        when(redis.getConnection()).thenThrow(new IllegalStateException("offline"));

        var response = new HealthController("inventory", jdbc, redis).ready();

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody()).containsEntry("database", "UP").containsEntry("redis", "DOWN");
    }

    @Test
    void reportsDownWhenDatabaseIsUnavailable() {
        when(jdbc.queryForObject("SELECT 1", Integer.class)).thenThrow(new IllegalStateException("offline"));
        when(redis.getConnection()).thenReturn(connection);
        when(connection.ping()).thenReturn("PONG");

        var response = new HealthController("inventory", jdbc, redis).ready();

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody()).containsEntry("database", "DOWN").containsEntry("redis", "UP");
    }

    @Test
    void catalogReadinessDoesNotDependOnRedis() {
        when(jdbc.queryForObject("SELECT 1", Integer.class)).thenReturn(1);

        var response = new HealthController("catalog", jdbc, redis).ready();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("redis", "NOT_REQUIRED");
        verifyNoInteractions(redis);
    }
}
