package com.blinkut.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.blinkut.inventory.InventoryService;
import com.blinkut.catalog.CatalogCache;
import com.blinkut.auth.TokenCache;
import com.blinkut.auth.TokenInvalidation;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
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
    @Autowired MeterRegistry metrics;
    @Autowired InternalEventReplayController replayController;

    @BeforeEach
    void resetPipelineState() {
        streams.delete(OutboxPublisher.STREAM);
        jdbc.update("DELETE FROM stream_cursors");
        jdbc.update("DELETE FROM consumed_events");
        jdbc.update("DELETE FROM dead_letter_events");
        jdbc.update("DELETE FROM outbox");
        jdbc.update("DELETE FROM catalog_stock");
    }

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
        EventConsumer catalog = new EventConsumer(jdbc, streams, mapper, cache, "catalog", metrics);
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
    void consumerCrashBeforeCommitReplaysTheUncommittedEvent() {
        String store = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO inventory (store_id, product_id, available) VALUES (?, 'milk', 5)", store);
        inventory.reserve(store, "milk", 2, "customer");
        OutboxPublisher publisher = new OutboxPublisher(jdbc, streams);
        EventConsumer catalog = new EventConsumer(jdbc, streams, mapper, cache, "catalog", metrics);
        transaction.executeWithoutResult(status -> publisher.publish());

        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
            catalog.consume();
            throw new SimulatedConsumerCrash();
        })).isInstanceOf(SimulatedConsumerCrash.class);
        assertThat(jdbc.queryForObject(
            "SELECT count(*) FROM catalog_stock WHERE store_id = ?", Integer.class, store)).isZero();
        assertThat(jdbc.queryForObject(
            "SELECT count(*) FROM consumed_events WHERE consumer = 'catalog'", Integer.class)).isZero();

        transaction.executeWithoutResult(status -> catalog.consume());
        assertThat(catalogStock(store)).isEqualTo(3);
        assertThat(jdbc.queryForObject(
            "SELECT count(*) FROM consumed_events WHERE consumer = 'catalog'", Integer.class)).isEqualTo(1);
    }

    @Test
    void poisonEventIsDeadLetteredAndDoesNotBlockLaterEvents() {
        streams.opsForStream().add(OutboxPublisher.STREAM, java.util.Map.of("event", "{broken-json"));
        String store = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO inventory (store_id, product_id, available) VALUES (?, 'milk', 4)", store);
        inventory.reserve(store, "milk", 1, "customer");
        OutboxPublisher publisher = new OutboxPublisher(jdbc, streams);
        EventConsumer catalog = new EventConsumer(jdbc, streams, mapper, cache, "catalog", metrics);
        transaction.executeWithoutResult(status -> publisher.publish());

        transaction.executeWithoutResult(status -> catalog.consume());

        assertThat(catalogStock(store)).isEqualTo(3);
        assertThat(jdbc.queryForObject(
            "SELECT count(*) FROM dead_letter_events WHERE consumer = 'catalog'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
            "SELECT count(*) FROM consumed_events WHERE consumer = 'catalog'", Integer.class)).isEqualTo(1);
    }

    @Test
    void waitingRoomExpiresAbandonedLeadersAndAdmitsActiveUsers() throws Exception {
        var gate = new com.blinkut.traffic.TrafficProtection(streams, true, 50, 100, 100, rejections);
        String store = UUID.randomUUID().toString();
        for (int i = 0; i < 50; i++) {
            try (var permit = gate.enter("initial-" + i, "reserve", store, "milk")) {
                assertThat(permit).isNotNull();
            }
        }
        for (int i = 0; i < 50; i++) {
            String user = "abandoned-" + i;
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> gate.enter(user, "reserve", store, "milk"))
                .isInstanceOfSatisfying(com.blinkut.traffic.TrafficProtection.Limited.class,
                    error -> assertThat(error.reason()).isEqualTo(com.blinkut.traffic.RejectionMetrics.Reason.WAITING_ROOM));
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> gate.enter("active", "reserve", store, "milk"))
            .isInstanceOf(com.blinkut.traffic.TrafficProtection.Limited.class);
        Thread.sleep(1100);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> gate.enter("active", "reserve", store, "milk"))
            .isInstanceOf(com.blinkut.traffic.TrafficProtection.Limited.class);
        Thread.sleep(1100);
        try (var permit = gate.enter("active", "reserve", store, "milk")) {
            assertThat(permit).isNotNull();
        }
    }

    @Test
    void streamTrimmingPreservesEverythingAfterTheSlowestConsumerCursor() {
        var first = streams.opsForStream().add(OutboxPublisher.STREAM, java.util.Map.of("event", "one"));
        var second = streams.opsForStream().add(OutboxPublisher.STREAM, java.util.Map.of("event", "two"));
        var third = streams.opsForStream().add(OutboxPublisher.STREAM, java.util.Map.of("event", "three"));
        jdbc.update("INSERT INTO stream_cursors (consumer, stream_id) VALUES ('catalog', ?), ('notification', ?)",
            second.getValue(), third.getValue());

        new OutboxPublisher(jdbc, streams).publish();

        var retained = streams.opsForStream().range(OutboxPublisher.STREAM,
            org.springframework.data.domain.Range.unbounded());
        assertThat(retained).hasSize(2);
        assertThat(retained.get(0).getId().getValue()).isEqualTo(second.getValue());
        assertThat(retained.get(1).getId().getValue()).isEqualTo(third.getValue());
        assertThat(first.getValue()).isLessThan(second.getValue());
    }

    @Test
    void rebuildCatalogRepublishesEventsThatMayHaveBeenTrimmedFromRedis() {
        String store = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO inventory (store_id, product_id, available) VALUES (?, 'milk', 4)", store);
        inventory.reserve(store, "milk", 1, "customer");
        jdbc.update("UPDATE outbox SET published_at = clock_timestamp()");
        jdbc.update("INSERT INTO catalog_stock (store_id, product_id, available, version) VALUES (?, 'milk', 3, 1)", store);
        jdbc.update("INSERT INTO stream_cursors (consumer, stream_id) VALUES ('catalog', '123-0')");
        jdbc.update("INSERT INTO consumed_events (consumer, event_id) SELECT 'catalog', event_id FROM outbox");

        replayController.replay(new InternalEventReplayController.ReplayRequest("rebuild-catalog", null, null, null));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM catalog_stock WHERE store_id = ?", Integer.class, store))
            .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM stream_cursors WHERE consumer = 'catalog'", Integer.class))
            .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM consumed_events WHERE consumer = 'catalog'", Integer.class))
            .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE published_at IS NULL", Integer.class))
            .isEqualTo(1);

        new OutboxPublisher(jdbc, streams).publish();

        assertThat(streams.opsForStream().size(OutboxPublisher.STREAM)).isEqualTo(1L);
    }

    @Test
    void replayControllerReplaysDeadLetterPayloadAndThenRemovesItsRow() {
        jdbc.update("""
            INSERT INTO dead_letter_events (consumer, stream_id, event_payload, error)
            VALUES ('catalog', '123-0', '{\"bad\":true}', 'invalid envelope')
            """);
        String replacement = "{\"event_id\":\"corrected\"}";
        String encoded = java.util.Base64.getEncoder().encodeToString(
            replacement.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        replayController.replay(new InternalEventReplayController.ReplayRequest(
            "replay-dead-letter", "catalog", "123-0", encoded));

        var entries = streams.opsForStream().range(OutboxPublisher.STREAM,
            org.springframework.data.domain.Range.unbounded());
        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).getValue().get("event")).isEqualTo(replacement);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dead_letter_events", Integer.class)).isZero();
    }

    private int catalogStock(String store) {
        return jdbc.queryForObject(
            "SELECT available FROM catalog_stock WHERE store_id = ? AND product_id = 'milk'", Integer.class, store);
    }

    private static final class SimulatedConsumerCrash extends RuntimeException {}
}
