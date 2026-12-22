package com.blinkut.checkout;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class OrderService {
    private final JdbcTemplate jdbc;
    private final InventoryClient inventory;
    private final String mockMode;

    public OrderService(JdbcTemplate jdbc, InventoryClient inventory,
                        @Value("${app.mock-payment-mode}") String mockMode) {
        this.jdbc = jdbc;
        this.inventory = inventory;
        this.mockMode = mockMode;
    }

    public record Order(UUID id, String status) {}
    private record ExistingOrder(UUID id, UUID reservationId, String status) {}

    private ExistingOrder findByKey(String user, String key) {
        List<ExistingOrder> orders = jdbc.query("""
            SELECT id, reservation_id, status FROM purchase_orders
            WHERE user_id = ? AND idempotency_key = ?
            """, (rs, row) -> new ExistingOrder(rs.getObject("id", UUID.class),
                rs.getObject("reservation_id", UUID.class), rs.getString("status")), user, key);
        return orders.isEmpty() ? null : orders.get(0);
    }

    private Order existingResult(ExistingOrder existing, UUID reservation) {
        if (!existing.reservationId().equals(reservation)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Key used for another reservation");
        }
        return new Order(existing.id(), existing.status());
    }

    @Transactional
    public Order checkout(String user, String key, UUID reservation) {
        ExistingOrder existing = findByKey(user, key);
        if (existing != null) {
            return existingResult(existing, reservation);
        }
        InventoryClient.Reservation hold = inventory.find(reservation);
        if (hold == null || !user.equals(hold.userId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Reservation not found");
        }
        if (!hold.valid() || !"HELD".equals(hold.status())) {
            existing = findByKey(user, key);
            if (existing != null) {
                return existingResult(existing, reservation);
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Reservation is unavailable");
        }
        UUID id = UUID.randomUUID();
        String outcome = switch (mockMode) {
            case "success" -> "SUCCEEDED";
            case "failure" -> "FAILED";
            case "timeout" -> "TIMEOUT";
            case "mixed" -> switch (ThreadLocalRandom.current().nextInt(10)) {
                case 0 -> "TIMEOUT";
                case 1, 2 -> "FAILED";
                default -> "SUCCEEDED";
            };
            default -> throw new IllegalStateException("Unknown mock payment mode");
        };
        String correlation = MDC.get("correlation_id");
        if (correlation == null) {
            correlation = id.toString();
        }
        int inserted = jdbc.update("""
            INSERT INTO purchase_orders
              (id, user_id, reservation_id, idempotency_key, status, payment_state,
               mock_result, correlation_id, payment_due_at, deadline)
            VALUES (?, ?, ?, ?, 'PENDING', 'WAITING', ?, ?,
                    clock_timestamp() + interval '2 seconds', clock_timestamp() + interval '30 seconds')
            ON CONFLICT DO NOTHING
            """, id, user, reservation, key, outcome, correlation);
        if (inserted == 0) {
            existing = findByKey(user, key);
            if (existing != null) {
                return existingResult(existing, reservation);
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Reservation already has an order");
        }
        return new Order(id, "PENDING");
    }

    public Order get(UUID id, String user) {
        List<Order> orders = jdbc.query("SELECT id, status FROM purchase_orders WHERE id = ? AND user_id = ?",
            (rs, row) -> new Order(rs.getObject("id", UUID.class), rs.getString("status")), id, user);
        if (orders.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        }
        return orders.get(0);
    }

    public record PaymentResult(UUID eventId, UUID orderId, String status) {}

    @Transactional
    public void recordPayment(PaymentResult result) {
        Integer exists = jdbc.queryForObject(
            "SELECT count(*) FROM purchase_orders WHERE id = ?", Integer.class, result.orderId());
        if (exists == null || exists == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        }
        int inserted = jdbc.update("""
            INSERT INTO payment_webhook_events (event_id, order_id) VALUES (?, ?)
            ON CONFLICT DO NOTHING
            """, result.eventId(), result.orderId());
        if (inserted == 0) {
            return;
        }
        jdbc.update("""
            UPDATE purchase_orders
            SET payment_state = CASE
                WHEN deadline <= clock_timestamp() AND ? = 'SUCCEEDED' THEN 'REFUNDED'
                WHEN deadline <= clock_timestamp() THEN 'FAILED'
                ELSE ? END, updated_at = now()
            WHERE id = ? AND payment_state = 'WAITING' AND status = 'PENDING'
            """, result.status(), result.status(), result.orderId());
        if ("SUCCEEDED".equals(result.status())) {
            jdbc.update("""
                UPDATE purchase_orders SET payment_state = 'REFUNDED', updated_at = now()
                WHERE id = ? AND payment_state = 'FAILED'
                """, result.orderId());
        }
    }
}
