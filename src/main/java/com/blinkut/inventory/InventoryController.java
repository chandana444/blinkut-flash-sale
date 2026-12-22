package com.blinkut.inventory;

import com.blinkut.auth.RequireAuthentication;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.blinkut.traffic.TrafficProtection;
import jakarta.validation.Valid;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequireAuthentication(RequireAuthentication.Mode.CUSTOMER)
@ConditionalOnProperty(name = "app.role", havingValue = "inventory")
public class InventoryController {
    private final InventoryService inventory;
    private final TrafficProtection traffic;

    public InventoryController(InventoryService inventory, TrafficProtection traffic) {
        this.inventory = inventory;
        this.traffic = traffic;
    }

    public record ReserveRequest(
        @JsonProperty("store_id") @NotBlank String storeId,
        @JsonProperty("product_id") @NotBlank String productId,
        @Positive int qty
    ) {}

    @PostMapping("/api/cart/reserve")
    public Map<String, String> reserve(@Valid @RequestBody ReserveRequest request, HttpServletRequest httpRequest) {
        String user = (String) httpRequest.getAttribute("userId");
        try (var permit = traffic.enter(user, "reserve", request.storeId(), request.productId())) {
            return Map.of("reservation_id", inventory.reserve(
                request.storeId(), request.productId(), request.qty(), user).toString());
        }
    }

    @ExceptionHandler(InventoryService.SoldOutException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> soldOut() {
        return Map.of("error", "Insufficient stock");
    }
}
