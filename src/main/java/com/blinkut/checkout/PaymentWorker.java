package com.blinkut.checkout;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    public PaymentWorker(JdbcTemplate jdbc, InventoryClient inventory, WebhookSignature signatures,
                         ObjectMapper mapper, @Value("${app.checkout-url}") String checkoutUrl) {
        this.jdbc = jdbc;
        this.inventory = inventory;
        this.signatures = signatures;
        this.mapper = mapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(3000);
        paymentClient = RestClient.builder().baseUrl(checkoutUrl).requestFactory(factory).build();
    }

    private record Payment(UUID orderId, String result) {}
    private record Pending(UUID orderId, UUID reservationId, String paymentState) {}

    @Scheduled(fixedDelay = 1000)
    public void tick() {
        List<Payment> due = jdbc.query("""
            SELECT id, mock_result FROM purchase_orders
            WHERE status = 'PENDING' AND payment_state = 'WAITING'
              AND payment_due_at <= clock_timestamp() AND deadline > clock_timestamp()
              AND mock_result <> 'TIMEOUT'
            ORDER BY payment_due_at LIMIT 100
            """, (rs, row) -> new Payment(rs.getObject("id", UUID.class), rs.getString("mock_result")));
        for (Payment payment : due) {
            try {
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
            SELECT id, reservation_id, payment_state FROM purchase_orders
            WHERE status = 'PENDING' AND payment_state IN ('SUCCEEDED', 'FAILED', 'REFUNDED')
            ORDER BY created_at LIMIT 100
            """, (rs, row) -> new Pending(rs.getObject("id", UUID.class),
                rs.getObject("reservation_id", UUID.class), rs.getString("payment_state")));
        for (Pending order : pending) {
            try {
                reconcile(order);
            } catch (RuntimeException exception) {
                log.warn("Inventory reconciliation failed for order {}", order.orderId(), exception);
            }
        }
    }

    private void sendWebhook(Payment payment) throws Exception {
        UUID eventId = UUID.nameUUIDFromBytes(("mock-payment:" + payment.orderId()).getBytes(StandardCharsets.UTF_8));
        byte[] body = mapper.writeValueAsBytes(Map.of(
            "event_id", eventId.toString(), "order_id", payment.orderId().toString(), "status", payment.result()));
        paymentClient.post().uri("/api/payments/webhook")
            .contentType(MediaType.APPLICATION_JSON).header("X-Signature", signatures.sign(body))
            .body(body).retrieve().toBodilessEntity();
    }

    private void reconcile(Pending order) {
        if ("SUCCEEDED".equals(order.paymentState())) {
            if (inventory.transition(order.reservationId(), "confirm")) {
                jdbc.update("""
                    UPDATE purchase_orders SET status = 'CONFIRMED', updated_at = now()
                    WHERE id = ? AND status = 'PENDING' AND payment_state = 'SUCCEEDED'
                    """, order.orderId());
                return;
            }
            if (!inventory.transition(order.reservationId(), "release")) {
                return;
            }
            jdbc.update("""
                UPDATE purchase_orders SET status = 'CANCELLED', payment_state = 'REFUNDED', updated_at = now()
                WHERE id = ? AND status = 'PENDING' AND payment_state = 'SUCCEEDED'
                """, order.orderId());
            return;
        }
        if (inventory.transition(order.reservationId(), "release")) {
            jdbc.update("""
                UPDATE purchase_orders SET status = 'CANCELLED', updated_at = now()
                WHERE id = ? AND status = 'PENDING' AND payment_state IN ('FAILED', 'REFUNDED')
                """, order.orderId());
        }
    }
}
