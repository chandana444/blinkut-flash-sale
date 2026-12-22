package com.blinkut;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.Map;

@RestController
public class HealthController {
    private final String role;

    public HealthController(@Value("${app.role}") String role) {
        this.role = role;
    }

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "UP", "role", role);
    }
}
