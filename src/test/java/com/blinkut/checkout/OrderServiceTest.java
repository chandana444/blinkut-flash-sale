package com.blinkut.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = {"app.role=inventory", "app.mock-payment-mode=success", "app.events-enabled=false"})
class OrderServiceTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired OrderService orders;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean InventoryClient inventory;

    @Test
    void concurrentRetriesCreateOneOrder() throws Exception {
        UUID reservation = UUID.randomUUID();
        String user = UUID.randomUUID().toString();
        when(inventory.extend(reservation, user)).thenReturn(new InventoryClient.Reservation(user, "HELD", true));
        ExecutorService executor = Executors.newFixedThreadPool(10);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<OrderService.Order>> results = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                results.add(executor.submit(() -> {
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Start signal timed out");
                    }
                    return orders.checkout(user, "retry-key", reservation);
                }));
            }
            start.countDown();
            List<UUID> ids = new ArrayList<>();
            for (Future<OrderService.Order> result : results) {
                ids.add(result.get(20, TimeUnit.SECONDS).id());
            }
            assertThat(ids).containsOnly(ids.get(0));
            assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM purchase_orders WHERE reservation_id = ?", Integer.class, reservation)).isEqualTo(1);
            assertThatThrownBy(() -> orders.checkout(user, "retry-key", UUID.randomUUID()))
                .isInstanceOf(ResponseStatusException.class);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void rejectsOtherUsersAndExpiredReservations() {
        UUID reservation = UUID.randomUUID();
        when(inventory.extend(reservation, "other")).thenReturn(null);
        assertThatThrownBy(() -> orders.checkout("other", "key", reservation))
            .isInstanceOf(ResponseStatusException.class);
        when(inventory.extend(reservation, "owner")).thenReturn(new InventoryClient.Reservation("owner", "HELD", false));
        assertThatThrownBy(() -> orders.checkout("owner", "key", reservation))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void duplicatePaymentAndLateSuccessAreSafe() {
        UUID reservation = UUID.randomUUID();
        String user = UUID.randomUUID().toString();
        when(inventory.extend(reservation, user)).thenReturn(new InventoryClient.Reservation(user, "HELD", true));
        UUID order = orders.checkout(user, "key", reservation).id();
        OrderService.PaymentResult result = new OrderService.PaymentResult(UUID.randomUUID(), order, "SUCCEEDED");
        orders.recordPayment(result);
        orders.recordPayment(result);
        assertThat(paymentState(order)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject(
            "SELECT count(*) FROM payment_webhook_events WHERE order_id = ?", Integer.class, order)).isEqualTo(1);

        UUID lateReservation = UUID.randomUUID();
        when(inventory.extend(lateReservation, user)).thenReturn(new InventoryClient.Reservation(user, "HELD", true));
        UUID lateOrder = orders.checkout(user, "late-key", lateReservation).id();
        jdbc.update("UPDATE purchase_orders SET deadline = clock_timestamp() - interval '1 second' WHERE id = ?", lateOrder);
        orders.recordPayment(new OrderService.PaymentResult(UUID.randomUUID(), lateOrder, "SUCCEEDED"));
        assertThat(paymentState(lateOrder)).isEqualTo("REFUNDED");
    }

    private String paymentState(UUID order) {
        return jdbc.queryForObject("SELECT payment_state FROM purchase_orders WHERE id = ?", String.class, order);
    }
}
