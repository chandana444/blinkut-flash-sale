package com.blinkut.checkout;

import com.blinkut.auth.RequireAuthentication;
import jakarta.servlet.http.HttpServletRequest;
import com.blinkut.traffic.TrafficProtection;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequireAuthentication(RequireAuthentication.Mode.CUSTOMER)
@ConditionalOnProperty(name = "app.role", havingValue = "checkout")
public class CheckoutController {
    private final OrderService orders;
    private final TrafficProtection traffic;

    public CheckoutController(OrderService orders, TrafficProtection traffic) {
        this.orders = orders;
        this.traffic = traffic;
    }

    public record CheckoutRequest(@NotNull UUID reservation_id) {}

    @PostMapping("/api/checkout")
    public OrderService.Order checkout(@Valid @RequestBody CheckoutRequest request,
            @RequestHeader("Idempotency-Key") String key, HttpServletRequest http) {
        if (key.isBlank() || key.length() > 200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid idempotency key");
        }
        String user = (String) http.getAttribute("userId");
        try (var permit = traffic.enter(user, "checkout", null, null)) {
            return orders.checkout(user, key, request.reservation_id());
        }
    }

    @GetMapping("/api/orders/{id}")
    public OrderService.Order get(@PathVariable UUID id, HttpServletRequest http) {
        return orders.get(id, (String) http.getAttribute("userId"));
    }

    @ExceptionHandler(RestClientException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public void inventoryUnavailable(HttpServletRequest request) {
        request.setAttribute("ops.detail", "inventory_dependency_unavailable");
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<java.util.Map<String, String>> rejected(ResponseStatusException exception,
                                                                 HttpServletRequest request) {
        String reason = exception.getReason() == null ? "checkout_rejected" : exception.getReason();
        request.setAttribute("ops.detail", reason);
        return ResponseEntity.status(exception.getStatusCode()).body(java.util.Map.of("error", reason));
    }
}
