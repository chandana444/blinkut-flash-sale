package com.blinkut.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "app.events-enabled=false")
class InventoryServiceTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("app.role", () -> "inventory");
    }

    @Autowired InventoryService inventory;
    @Autowired JdbcTemplate jdbc;
    @Autowired FulfillmentService fulfillment;
    private String store;

    @BeforeEach
    void seedStock() {
        store = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO inventory (store_id, product_id, available) VALUES (?, 'milk', 5)", store);
    }

    @Test
    void concurrentReservationsNeverOversell() throws Exception {
        int customers = 20;
        CountDownLatch ready = new CountDownLatch(customers);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(customers);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < customers; i++) {
                String user = "customer-" + i;
                results.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Start signal timed out");
                    }
                    try {
                        inventory.reserve(store, "milk", 1, user);
                        return true;
                    } catch (InventoryService.SoldOutException exception) {
                        return false;
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            int successes = 0;
            for (Future<Boolean> result : results) {
                if (result.get(20, TimeUnit.SECONDS)) {
                    successes++;
                }
            }
            assertThat(successes).isEqualTo(5);
            assertThat(available()).isZero();
            assertThat(jdbc.queryForObject(
                "SELECT COALESCE(SUM(qty), 0) FROM reservations WHERE store_id = ? AND status = 'HELD'",
                Integer.class, store)).isEqualTo(5);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void rejectsInvalidAndExcessiveQuantitiesWithoutChangingStock() {
        assertThatThrownBy(() -> inventory.reserve(store, "milk", 0, "customer"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inventory.reserve(store, "milk", -1, "customer"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inventory.reserve(store, "milk", 6, "customer"))
            .isInstanceOf(InventoryService.PurchaseLimitException.class);
        assertThat(available()).isEqualTo(5);
    }

    @Test
    void reservationRetriesWithSameIdempotencyKeyReturnOriginalHold() {
        String customer = "idempotent-" + UUID.randomUUID();
        UUID first = inventory.reserve(store, "milk", 2, customer, "reserve-123");
        UUID retry = inventory.reserve(store, "milk", 2, customer, "reserve-123");
        assertThat(retry).isEqualTo(first);
        assertThat(available()).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations WHERE user_id = ?", Integer.class, customer))
            .isEqualTo(1);
        assertThatThrownBy(() -> inventory.reserve(store, "milk", 1, customer, "reserve-123"))
            .isInstanceOf(InventoryService.IdempotencyConflictException.class);
        assertThat(available()).isEqualTo(3);
        assertThat(jdbc.queryForObject("""
            SELECT expires_at < clock_timestamp() + interval '2 minutes'
            FROM reservations WHERE id = ?
            """, Boolean.class, first)).isTrue();
    }

    @Test
    void purchaseLimitAppliesAcrossMultipleReservationsByTheSameCustomer() {
        String customer = "limited-" + UUID.randomUUID();
        inventory.reserve(store, "milk", 5, customer);
        assertThatThrownBy(() -> inventory.reserve(store, "milk", 1, customer))
            .isInstanceOf(InventoryService.PurchaseLimitException.class);
        assertThat(available()).isZero();
        assertThat(jdbc.queryForObject("""
            SELECT COALESCE(SUM(qty), 0)::integer FROM reservations
            WHERE user_id = ? AND store_id = ? AND product_id = 'milk' AND status = 'HELD'
            """, Integer.class, customer, store)).isEqualTo(5);
    }

    @Test
    void confirmedUnitsDoNotPermanentlyConsumeTheActiveHoldLimit() {
        String product = "bulk-" + UUID.randomUUID();
        String customer = "repeat-" + UUID.randomUUID();
        jdbc.update("INSERT INTO inventory (store_id, product_id, available) VALUES (?, ?, 10)", store, product);
        UUID first = inventory.reserve(store, product, 5, customer);
        assertThat(inventory.confirm(first)).isTrue();

        UUID next = inventory.reserve(store, product, 1, customer);

        assertThat(next).isNotEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT available FROM inventory WHERE store_id = ? AND product_id = ?",
            Integer.class, store, product)).isEqualTo(4);
    }

    @Test
    void confirmedReservationCannotBeReleased() {
        UUID id = inventory.reserve(store, "milk", 2, "customer");
        assertThat(inventory.confirm(id)).isTrue();
        assertThat(inventory.confirm(id)).isFalse();
        assertThat(inventory.release(id)).isFalse();
        assertThat(available()).isEqualTo(3);
        assertThat(status(id)).isEqualTo("CONFIRMED");
    }

    @Test
    void releaseReturnsStockOnlyOnce() {
        UUID id = inventory.reserve(store, "milk", 2, "customer");
        assertThat(inventory.release(id)).isTrue();
        assertThat(inventory.release(id)).isFalse();
        assertThat(inventory.confirm(id)).isFalse();
        assertThat(available()).isEqualTo(5);
        assertThat(status(id)).isEqualTo("RELEASED");
    }

    @Test
    void expiredReservationCannotBeConfirmedAndReturnsStockOnce() {
        UUID id = inventory.reserve(store, "milk", 3, "customer");
        jdbc.update("UPDATE reservations SET expires_at = clock_timestamp() - interval '1 second' WHERE id = ?", id);
        assertThat(inventory.confirm(id)).isFalse();
        inventory.expireReservations();
        inventory.expireReservations();
        assertThat(status(id)).isEqualTo("RELEASED");
        assertThat(available()).isEqualTo(5);
    }

    @Test
    void checkoutCanExtendOnlyItsOwnersActiveHold() {
        UUID id = inventory.reserve(store, "milk", 1, "customer");
        jdbc.update("UPDATE reservations SET expires_at = clock_timestamp() + interval '1 second' WHERE id = ?", id);
        assertThat(inventory.extend(id, "other-user")).isFalse();
        assertThat(inventory.extend(id, "customer")).isTrue();
        assertThat(jdbc.queryForObject("""
            SELECT expires_at > clock_timestamp() + interval '55 seconds'
            FROM reservations WHERE id = ?
            """, Boolean.class, id)).isTrue();
        assertThat(inventory.confirm(id)).isTrue();
    }

    @Test
    void selectsNearbyStockAndSuggestsRestockingFromConfirmedSales() {
        String nearby = UUID.randomUUID().toString();
        String empty = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO store_locations VALUES (?, 0, 0), (?, 0.01, 0), (?, 0.02, 0)",
            empty, nearby, store);
        jdbc.update("INSERT INTO inventory (store_id, product_id, available) VALUES (?, 'milk', 0)", empty);
        jdbc.update("INSERT INTO inventory (store_id, product_id, available) VALUES (?, 'milk', 5)", nearby);
        var candidates = fulfillment.candidates("milk", 2, 0, 0);
        assertThat(candidates.stream().filter(c -> c.storeId().equals(nearby) || c.storeId().equals(store))
            .map(FulfillmentService.Candidate::storeId).toList()).containsExactly(nearby, store);
        UUID reservation = inventory.reserve(nearby, "milk", 4, "customer");
        assertThat(inventory.confirm(reservation)).isTrue();
        var suggestion = fulfillment.suggestions(60, 120).stream()
            .filter(item -> item.store_id().equals(nearby) && item.product_id().equals("milk"))
            .findFirst().orElseThrow();
        assertThat(suggestion.units_sold()).isEqualTo(4);
        assertThat(suggestion.suggested_units()).isEqualTo(9);
    }

    private int available() {
        return jdbc.queryForObject(
            "SELECT available FROM inventory WHERE store_id = ? AND product_id = 'milk'", Integer.class, store);
    }

    private String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?", String.class, id);
    }
}
