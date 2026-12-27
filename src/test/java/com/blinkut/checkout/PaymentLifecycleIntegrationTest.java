package com.blinkut.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "app.role=checkout", "app.events-enabled=false", "app.webhook-secret=test-webhook-secret"
})
class PaymentLifecycleIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired OrderService orders;
    @Autowired OrderCompletion completion;
    @Autowired WebhookSignature signatures;
    @Autowired ObjectMapper mapper;
    @MockitoBean InventoryClient inventory;
    // Drive the real worker explicitly so deadlines and retries are deterministic.
    @MockitoBean PaymentWorker scheduledWorker;
    PaymentWorker worker;

    @BeforeEach
    void createWorker() {
        jdbc.execute("TRUNCATE payment_webhook_events, purchase_orders, outbox");
        worker = new PaymentWorker(jdbc, inventory, signatures, mapper, completion, "http://localhost:" + port);
    }

    private record Fixture(UUID order, UUID reservation, String user) {}

    private Fixture order(String result) {
        UUID reservation = UUID.randomUUID();
        String user = UUID.randomUUID().toString();
        when(inventory.extend(reservation, user)).thenReturn(new InventoryClient.Reservation(user, "HELD", true));
        UUID order = orders.checkout(user, "key", reservation).id();
        jdbc.update("""
            UPDATE purchase_orders SET mock_result = ?, payment_due_at = clock_timestamp() - interval '1 second',
              deadline = clock_timestamp() + interval '5 minutes' WHERE id = ?
            """, result, order);
        return new Fixture(order, reservation, user);
    }

    private Map<String, Object> state(UUID order) {
        return jdbc.queryForMap("SELECT status, payment_state FROM purchase_orders WHERE id = ?", order);
    }

    private int completedEvents(UUID order) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id = ?",
            Integer.class, "order:" + order);
    }

    private int webhooks(UUID order) {
        return jdbc.queryForObject("SELECT count(*) FROM payment_webhook_events WHERE order_id = ?",
            Integer.class, order);
    }

    @Test
    void failedPaymentReleasesAndRetriesWithoutDuplicateCompletion() {
        Fixture f = order("FAILED");
        when(inventory.transition(f.reservation(), "release")).thenReturn(false, true);

        worker.tick();
        assertThat(state(f.order())).containsEntry("status", "PENDING").containsEntry("payment_state", "FAILED");
        assertThat(webhooks(f.order())).isEqualTo(1);
        assertThat(completedEvents(f.order())).isZero();

        worker.tick();
        worker.tick();
        assertThat(state(f.order())).containsEntry("status", "CANCELLED").containsEntry("payment_state", "FAILED");
        assertThat(completedEvents(f.order())).isEqualTo(1);
        verify(inventory, times(2)).transition(f.reservation(), "release");
        verify(inventory, never()).transition(f.reservation(), "confirm");
    }

    @Test
    void timeoutWaitsForDeadlineThenReleasesWithoutWebhook() {
        Fixture f = order("TIMEOUT");
        when(inventory.transition(f.reservation(), "release")).thenReturn(true);
        worker.tick();
        assertThat(state(f.order())).containsEntry("status", "PENDING").containsEntry("payment_state", "WAITING");
        assertThat(webhooks(f.order())).isZero();
        verify(inventory, never()).transition(f.reservation(), "release");

        jdbc.update("UPDATE purchase_orders SET deadline = clock_timestamp() - interval '1 second' WHERE id = ?", f.order());
        worker.tick();
        worker.tick();
        assertThat(state(f.order())).containsEntry("status", "CANCELLED").containsEntry("payment_state", "FAILED");
        assertThat(webhooks(f.order())).isZero();
        assertThat(completedEvents(f.order())).isEqualTo(1);
        verify(inventory, times(1)).transition(f.reservation(), "release");
    }

    @Test
    void successfulPaymentIsRefundedWhenReservationCannotBeConfirmed() {
        Fixture f = order("SUCCEEDED");
        when(inventory.transition(f.reservation(), "confirm")).thenReturn(false);
        when(inventory.transition(f.reservation(), "release")).thenReturn(true);
        worker.tick();
        worker.tick();
        assertThat(state(f.order())).containsEntry("status", "CANCELLED").containsEntry("payment_state", "REFUNDED");
        assertThat(webhooks(f.order())).isEqualTo(1);
        assertThat(completedEvents(f.order())).isEqualTo(1);
        verify(inventory, times(1)).transition(f.reservation(), "confirm");
        verify(inventory, times(1)).transition(f.reservation(), "release");
    }

    @Test
    void lateSignedSuccessAfterTimeoutRefundsWithoutSecondCompletion() throws Exception {
        Fixture f = order("TIMEOUT");
        when(inventory.transition(f.reservation(), "release")).thenReturn(true);
        jdbc.update("UPDATE purchase_orders SET deadline = clock_timestamp() - interval '1 second' WHERE id = ?", f.order());
        worker.tick();
        assertThat(state(f.order())).containsEntry("status", "CANCELLED").containsEntry("payment_state", "FAILED");

        byte[] body = mapper.writeValueAsBytes(Map.of("event_id", UUID.randomUUID(),
            "order_id", f.order(), "status", "SUCCEEDED"));
        String signature = signatures.sign(body);
        RestClient client = RestClient.create("http://localhost:" + port);
        for (int i = 0; i < 2; i++) {
            client.post().uri("/api/payments/webhook").contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .header("X-Signature", signature).body(body).retrieve().toBodilessEntity();
        }
        worker.tick();
        assertThat(state(f.order())).containsEntry("status", "CANCELLED").containsEntry("payment_state", "REFUNDED");
        assertThat(webhooks(f.order())).isEqualTo(1);
        assertThat(completedEvents(f.order())).isEqualTo(1);
        verify(inventory, never()).transition(f.reservation(), "confirm");
    }

    @Test
    void processesManyDueOrdersConcurrentlyWhenInventoryRespondsSlowly() throws Exception {
        int count = 24;
        List<UUID> reservations = new ArrayList<>();
        String user = UUID.randomUUID().toString();
        for (int i = 0; i < count; i++) {
            UUID reservation = UUID.randomUUID();
            reservations.add(reservation);
            when(inventory.extend(reservation, user)).thenReturn(new InventoryClient.Reservation(user, "HELD", true));
            UUID order = orders.checkout(user, "bulk-key-" + i, reservation).id();
            jdbc.update("""
                UPDATE purchase_orders SET mock_result = 'SUCCEEDED',
                  payment_due_at = clock_timestamp() - interval '1 second',
                  deadline = clock_timestamp() + interval '5 minutes'
                WHERE id = ?
                """, order);
        }

        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        when(inventory.transition(org.mockito.ArgumentMatchers.any(UUID.class), org.mockito.ArgumentMatchers.eq("confirm")))
            .thenAnswer(invocation -> {
                int active = inFlight.incrementAndGet();
                maxInFlight.accumulateAndGet(active, Math::max);
                try {
                    Thread.sleep(150);
                    return true;
                } finally {
                    inFlight.decrementAndGet();
                }
            });

        worker.tick();

        assertThat(maxInFlight.get()).isGreaterThan(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM purchase_orders WHERE status = 'CONFIRMED'", Integer.class))
            .isEqualTo(count);
        for (UUID reservation : reservations) {
            verify(inventory, times(1)).transition(reservation, "confirm");
        }
    }
}
