package com.blinkut.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.blinkut.auth.TokenService;
import com.blinkut.events.EventConsumer;
import com.blinkut.events.Outbox;
import com.blinkut.events.OutboxPublisher;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "app.role=notification")
class NotificationDeliveryIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");
    @Container
    static final GenericContainer<?> redis = new GenericContainer<>("redis:7").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @Autowired TokenService tokens;
    @Autowired Outbox outbox;
    @Autowired EventConsumer consumer;
    @Autowired StringRedisTemplate streams;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transaction;
    @Autowired TestRestTemplate http;

    private JsonNode notifications(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        var response = http.exchange("/api/notifications", HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody();
    }

    @Test
    void completedOrdersDeliverOnceAndOnlyToTheirOwnersAfterReplay() {
        var alice = tokens.createUser();
        var bob = tokens.createUser();
        UUID confirmed = UUID.randomUUID();
        UUID cancelled = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        transaction.executeWithoutResult(status -> {
            outbox.orderCompleted(confirmed, alice.id(), "CONFIRMED");
            outbox.orderCompleted(cancelled, alice.id(), "CANCELLED");
            outbox.orderCompleted(other, bob.id(), "CONFIRMED");
        });

        OutboxPublisher publisher = new OutboxPublisher(jdbc, streams);
        transaction.executeWithoutResult(status -> publisher.publish());
        consumer.consume();
        assertThat(http.getForEntity("/api/notifications", String.class).getStatusCode().value()).isEqualTo(401);
        JsonNode aliceMessages = notifications(alice.token());
        assertThat(aliceMessages.size()).isEqualTo(2);
        assertThat(aliceMessages.toString()).contains(confirmed.toString(), cancelled.toString(),
            "Your order has been confirmed.", "Your order was cancelled.").doesNotContain(other.toString());
        assertThat(notifications(bob.token()).toString()).contains(other.toString()).doesNotContain(confirmed.toString());

        jdbc.update("UPDATE outbox SET published_at = NULL");
        transaction.executeWithoutResult(status -> publisher.publish());
        consumer.consume();
        assertThat(notifications(alice.token()).size()).isEqualTo(2);
        assertThat(notifications(bob.token()).size()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications", Integer.class)).isEqualTo(3);
    }
}
