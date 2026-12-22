package com.blinkut.checkout;

import com.blinkut.events.Outbox;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderCompletion {
    private final JdbcTemplate jdbc;
    private final Outbox outbox;

    public OrderCompletion(JdbcTemplate jdbc, Outbox outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    @Transactional
    public void complete(UUID id, String status, String paymentState) {
        List<String> users = jdbc.query("""
            UPDATE purchase_orders SET status = ?, payment_state = ?, updated_at = now()
            WHERE id = ? AND status = 'PENDING'
              AND (payment_state = ? OR (payment_state = 'SUCCEEDED' AND ? = 'REFUNDED'))
            RETURNING user_id
            """, (rs, row) -> rs.getString("user_id"), status, paymentState, id, paymentState, paymentState);
        if (!users.isEmpty()) {
            outbox.orderCompleted(id, users.get(0), status);
        }
    }
}
