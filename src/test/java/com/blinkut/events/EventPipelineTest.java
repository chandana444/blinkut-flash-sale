package com.blinkut.events;

import static org.assertj.core.api.Assertions.assertThat;

import com.blinkut.inventory.InventoryService;
import com.blinkut.catalog.CatalogCache;
import com.blinkut.auth.TokenCache;
import com.blinkut.auth.TokenInvalidation;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
    "app.events-enabled=false", "app.token-invalidation-enabled=true"
})
class EventPipelineTest {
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
        registry.add("app.role", () -> "inventory");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate streams;
    @Autowired ObjectMapper mapper;
    @Autowired InventoryService inventory;
    @Autowired TransactionTemplate transaction;
    @Autowired com.blinkut.traffic.RejectionMetrics rejections;
    @Autowired TokenCache tokenCache;

    @Test
    void redisInvalidationClearsLocalTokenCache() throws Exception {
        String hash = "a".repeat(64);
        tokenCache.putIfCurrent(hash, "user", tokenCache.generation());
        streams.convertAndSend(TokenInvalidation.CHANNEL, hash);
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (tokenCache.get(hash) != null && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        assertThat(tokenCache.get(hash)).isNull();
    }
    @Autowired CatalogCache cache;

    @Test
    void duplicateDeliveryAndReplayPreserveLatestStock() {
        String store = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO inventory (store_id, product_id, available) VALUES (?, 'milk', 5)", store);
        assertThat(cache.products(store)).isEmpty();
        UUID reservation = inventory.reserve(store, "milk", 2, "customer");
        assertThat(inventory.release(reservation)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox", Integer.class)).isEqualTo(2);

        OutboxPublisher publisher = new OutboxPublisher(jdbc, streams);
        EventConsumer catalog = new EventConsumer(jdbc, streams, mapper, cache, "catalog");
        transaction.executeWithoutResult(status -> publisher.publish());
        transaction.executeWithoutResult(status -> catalog.consume());
        assertThat(catalogStock(store)).isEqualTo(5);
        assertThat(cache.products(store)).containsExactly(new CatalogCache.Product("milk", 5));

        jdbc.update("UPDATE outbox SET published_at = NULL");
        transaction.executeWithoutResult(status -> publisher.publish());
        transaction.executeWithoutResult(status -> catalog.consume());
        assertThat(catalogStock(store)).isEqualTo(5);
        assertThat(jdbc.queryForObject(
            "SELECT count(*) FROM consumed_events WHERE consumer = 'catalog'", Integer.class)).isEqualTo(2);

        transaction.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM catalog_stock WHERE store_id = ?", store);
            jdbc.update("DELETE FROM consumed_events WHERE consumer = 'catalog'");
            jdbc.update("DELETE FROM stream_cursors WHERE consumer = 'catalog'");
        });
        transaction.executeWithoutResult(status -> catalog.consume());
        assertThat(catalogStock(store)).isEqualTo(5);
    }

    @Test
    void waitingRoomAdmitsInArrivalOrder() throws Exception {
        var gate = new com.blinkut.traffic.TrafficProtection(streams, true, 1, 100, 10, rejections);
        String store = UUID.randomUUID().toString();
        try (var permit = gate.enter("first", "reserve", store, "milk")) {
            assertThat(permit).isNotNull();
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> gate.enter("second", "reserve", store, "milk"))
            .isInstanceOfSatisfying(com.blinkut.traffic.TrafficProtection.Limited.class,
                error -> assertThat(error.reason()).isEqualTo(com.blinkut.traffic.RejectionMetrics.Reason.WAITING_ROOM));
        Thread.sleep(1100);
        try (var permit = gate.enter("second", "reserve", store, "milk")) {
            assertThat(permit).isNotNull();
        }
    }

    private int catalogStock(String store) {
        return jdbc.queryForObject(
            "SELECT available FROM catalog_stock WHERE store_id = ? AND product_id = 'milk'", Integer.class, store);
    }
}
