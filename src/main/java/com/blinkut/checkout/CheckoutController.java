package com.blinkut.checkout;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnProperty(name = "app.role", havingValue = "checkout")
public class CheckoutController {
    private final OrderService orders;

    public CheckoutController(OrderService orders) {
        this.orders = orders;
    }

    public record CheckoutRequest(@NotNull UUID reservation_id) {}

    @PostMapping("/api/checkout")
    public OrderService.Order checkout(@Valid @RequestBody CheckoutRequest request,
            @RequestHeader("Idempotency-Key") String key, HttpServletRequest http) {
        if (key.isBlank() || key.length() > 200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid idempotency key");
        }
        return orders.checkout((String) http.getAttribute("userId"), key, request.reservation_id());
    }

    @GetMapping("/api/orders/{id}")
    public OrderService.Order get(@PathVariable UUID id, HttpServletRequest http) {
        return orders.get(id, (String) http.getAttribute("userId"));
    }

    @ExceptionHandler(RestClientException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public void inventoryUnavailable() {}
}
