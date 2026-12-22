package com.blinkut.checkout;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
@ConditionalOnProperty(name = "app.role", havingValue = "checkout")
public class PaymentWorker {
    private static final Logger log = LoggerFactory.getLogger(PaymentWorker.class);
    private final JdbcTemplate jdbc;
    private final InventoryClient inventory;
    private final WebhookSignature signatures;
    private final ObjectMapper mapper;
    private final RestClient paymentClient;
    private final OrderCompletion completion;

    public PaymentWorker(JdbcTemplate jdbc, InventoryClient inventory, WebhookSignature signatures,
                         ObjectMapper mapper, OrderCompletion completion, @Value("${app.checkout-url}") String checkoutUrl) {
        this.jdbc = jdbc;
        this.inventory = inventory;
        this.signatures = signatures;
        this.mapper = mapper;
        this.completion = completion;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(3000);
        paymentClient = RestClient.builder().baseUrl(checkoutUrl).requestFactory(factory).build();
    }

    private record Payment(UUID orderId, String result, String correlation) {}
    private record Pending(UUID orderId, UUID reservationId, String paymentState, String correlation) {}

    @Scheduled(fixedDelay = 1000)
    public void tick() {
        List<Payment> due = jdbc.query("""
            SELECT id, mock_result, correlation_id FROM purchase_orders
            WHERE status = 'PENDING' AND payment_state = 'WAITING'
              AND payment_due_at <= clock_timestamp() AND deadline > clock_timestamp()
              AND mock_result <> 'TIMEOUT'
            ORDER BY payment_due_at LIMIT 100
            """, (rs, row) -> new Payment(rs.getObject("id", UUID.class), rs.getString("mock_result"), rs.getString("correlation_id")));
        for (Payment payment : due) {
            try (MDC.MDCCloseable ignored = MDC.putCloseable("correlation_id", correlation(payment.correlation(), payment.orderId()))) {
                sendWebhook(payment);
            } catch (Exception exception) {
                log.warn("Mock webhook delivery failed for order {}", payment.orderId(), exception);
            }
        }
        jdbc.update("""
            UPDATE purchase_orders SET payment_state = 'FAILED', updated_at = now()
            WHERE status = 'PENDING' AND payment_state = 'WAITING' AND deadline <= clock_timestamp()
            """);
        List<Pending> pending = jdbc.query("""
            SELECT id, reservation_id, payment_state, correlation_id FROM purchase_orders
            WHERE status = 'PENDING' AND payment_state IN ('SUCCEEDED', 'FAILED', 'REFUNDED')
            ORDER BY created_at LIMIT 100
            """, (rs, row) -> new Pending(rs.getObject("id", UUID.class),
                rs.getObject("reservation_id", UUID.class), rs.getString("payment_state"), rs.getString("correlation_id")));
        for (Pending order : pending) {
            try (MDC.MDCCloseable ignored = MDC.putCloseable("correlation_id", correlation(order.correlation(), order.orderId()))) {
                reconcile(order);
            } catch (RuntimeException exception) {
                log.warn("Inventory reconciliation failed for order {}", order.orderId(), exception);
            }
        }
    }

    private String correlation(String correlation, UUID order) {
        return correlation == null ? order.toString() : correlation;
    }

    private void sendWebhook(Payment payment) throws Exception {
        UUID eventId = UUID.nameUUIDFromBytes(("mock-payment:" + payment.orderId()).getBytes(StandardCharsets.UTF_8));
        byte[] body = mapper.writeValueAsBytes(Map.of(
            "event_id", eventId.toString(), "order_id", payment.orderId().toString(), "status", payment.result()));
        paymentClient.post().uri("/api/payments/webhook")
            .contentType(MediaType.APPLICATION_JSON).header("X-Signature", signatures.sign(body))
            .header("X-Correlation-ID", MDC.get("correlation_id"))
            .body(body).retrieve().toBodilessEntity();
    }

    private void reconcile(Pending order) {
        if ("SUCCEEDED".equals(order.paymentState())) {
            if (inventory.transition(order.reservationId(), "confirm")) {
                completion.complete(order.orderId(), "CONFIRMED", "SUCCEEDED");
                return;
            }
            if (!inventory.transition(order.reservationId(), "release")) {
                return;
            }
            completion.complete(order.orderId(), "CANCELLED", "REFUNDED");
            return;
        }
        if (inventory.transition(order.reservationId(), "release")) {
            completion.complete(order.orderId(), "CANCELLED", order.paymentState());
        }
    }
}
