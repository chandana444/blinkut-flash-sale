package com.blinkut.notification;

import com.blinkut.auth.RequireAuthentication;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequireAuthentication(RequireAuthentication.Mode.CUSTOMER)
@ConditionalOnProperty(name = "app.role", havingValue = "notification")
public class NotificationController {
    private final JdbcTemplate jdbc;

    public NotificationController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Notification(java.util.UUID order_id, String message) {}

    @GetMapping("/api/notifications")
    public List<Notification> list(HttpServletRequest request) {
        return jdbc.query("""
            SELECT order_id, message FROM notifications WHERE user_id = ? ORDER BY created_at DESC
            """, (rs, row) -> new Notification(rs.getObject("order_id", java.util.UUID.class),
                rs.getString("message")), request.getAttribute("userId"));
    }
}
