package com.blinkut.inventory;

import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "app.role", havingValue = "inventory")
public class InternalInventoryController {
    private final InventoryService inventory;

    public InternalInventoryController(InventoryService inventory) {
        this.inventory = inventory;
    }

    @PostMapping("/internal/reservations/{id}/confirm")
    public ResponseEntity<Map<String, String>> confirm(@PathVariable UUID id) {
        if (!inventory.confirm(id)) {
            return ResponseEntity.status(409).body(Map.of("error", "Reservation cannot be confirmed"));
        }
        return ResponseEntity.ok(Map.of("status", "CONFIRMED"));
    }

    @PostMapping("/internal/reservations/{id}/release")
    public ResponseEntity<Map<String, String>> release(@PathVariable UUID id) {
        if (!inventory.release(id)) {
            return ResponseEntity.status(409).body(Map.of("error", "Reservation cannot be released"));
        }
        return ResponseEntity.ok(Map.of("status", "RELEASED"));
    }
}
