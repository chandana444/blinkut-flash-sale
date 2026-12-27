package com.blinkut.inventory;

import com.blinkut.auth.RequireAuthentication;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequireAuthentication(RequireAuthentication.Mode.SERVICE)
@ConditionalOnProperty(name = "app.role", havingValue = "inventory")
public class InternalInventoryController {
    private final InventoryService inventory;

    private final JdbcTemplate jdbc;

    public InternalInventoryController(InventoryService inventory, JdbcTemplate jdbc) {
        this.inventory = inventory;
        this.jdbc = jdbc;
    }

    @GetMapping("/internal/reservations/{id}")
    public ResponseEntity<ReservationView> get(@PathVariable UUID id) {
        List<ReservationView> reservations = jdbc.query("""
            SELECT user_id, status, expires_at > clock_timestamp() AS valid
            FROM reservations WHERE id = ?
            """, (rs, row) -> new ReservationView(rs.getString("user_id"),
                rs.getString("status"), rs.getBoolean("valid")), id);
        return reservations.isEmpty() ? ResponseEntity.notFound().build()
            : ResponseEntity.ok(reservations.get(0));
    }

    private boolean hasStatus(UUID id, String status) {
        Integer count = jdbc.queryForObject(
            "SELECT count(*) FROM reservations WHERE id = ? AND status = ?", Integer.class, id, status);
        return count != null && count > 0;
    }

    public record ReservationView(String userId, String status, boolean valid) {}

    @PostMapping("/internal/reservations/{id}/confirm")
    public ResponseEntity<Map<String, String>> confirm(@PathVariable UUID id) {
        if (!inventory.confirm(id) && !hasStatus(id, "CONFIRMED")) {
            return ResponseEntity.status(409).body(Map.of("error", "Reservation cannot be confirmed"));
        }
        return ResponseEntity.ok(Map.of("status", "CONFIRMED"));
    }

    @PostMapping("/internal/reservations/{id}/extend")
    public ResponseEntity<ReservationView> extend(@PathVariable UUID id, @RequestParam String userId) {
        List<ReservationView> current = jdbc.query("""
            SELECT user_id, status, expires_at > clock_timestamp() AS valid
            FROM reservations WHERE id = ?
            """, (rs, row) -> new ReservationView(rs.getString("user_id"),
                rs.getString("status"), rs.getBoolean("valid")), id);
        if (current.isEmpty() || !userId.equals(current.get(0).userId())) {
            return ResponseEntity.notFound().build();
        }
        if (!"HELD".equals(current.get(0).status()) || !current.get(0).valid()
                || !inventory.extend(id, userId)) {
            return ResponseEntity.status(409).build();
        }
        List<ReservationView> reservations = jdbc.query("""
            SELECT user_id, status, expires_at > clock_timestamp() AS valid
            FROM reservations WHERE id = ?
            """, (rs, row) -> new ReservationView(rs.getString("user_id"),
                rs.getString("status"), rs.getBoolean("valid")), id);
        return reservations.isEmpty() ? ResponseEntity.notFound().build()
            : ResponseEntity.ok(reservations.get(0));
    }

    @PostMapping("/internal/reservations/{id}/release")
    public ResponseEntity<Map<String, String>> release(@PathVariable UUID id) {
        if (!inventory.release(id) && !hasStatus(id, "RELEASED")) {
            return ResponseEntity.status(409).body(Map.of("error", "Reservation cannot be released"));
        }
        return ResponseEntity.ok(Map.of("status", "RELEASED"));
    }
}
