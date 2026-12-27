package com.blinkut.inventory;

import com.blinkut.auth.RequireAuthentication;
import com.blinkut.traffic.TrafficProtection;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnProperty(name = "app.role", havingValue = "inventory")
public class FulfillmentController {
    private final FulfillmentService fulfillment;
    private final InventoryService inventory;
    private final TrafficProtection traffic;

    public FulfillmentController(FulfillmentService fulfillment, InventoryService inventory, TrafficProtection traffic) {
        this.fulfillment = fulfillment;
        this.inventory = inventory;
        this.traffic = traffic;
    }

    public record Request(@com.fasterxml.jackson.annotation.JsonProperty("product_id") @NotBlank String product,
                          @Positive @Max(5) int qty, @NotNull @DecimalMin("-90") @DecimalMax("90") Double latitude,
                          @NotNull @DecimalMin("-180") @DecimalMax("180") Double longitude) {}

    @RequireAuthentication(RequireAuthentication.Mode.CUSTOMER)
    @PostMapping("/api/cart/reserve/nearest")
    public FulfillmentService.Fulfillment reserve(@Valid @RequestBody Request request, HttpServletRequest http) {
        String user = (String) http.getAttribute("userId");
        for (FulfillmentService.Candidate candidate : fulfillment.candidates(
                request.product(), request.qty(), request.latitude(), request.longitude())) {
            try (var permit = traffic.enter(user, "nearest", candidate.storeId(), request.product())) {
                try {
                    var id = inventory.reserve(candidate.storeId(), request.product(), request.qty(), user);
                    return new FulfillmentService.Fulfillment(id, candidate.storeId(), candidate.distanceKm());
                } catch (InventoryService.SoldOutException ignored) {
                    // Another customer took the stock. Try the next closest store.
                }
            }
        }
        throw new ResponseStatusException(HttpStatus.CONFLICT, "No nearby store has enough stock");
    }

    @ExceptionHandler(InventoryService.PurchaseLimitException.class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    public java.util.Map<String, String> purchaseLimit() {
        return java.util.Map.of("error", "A customer can reserve at most 5 items per store and product");
    }

    @RequireAuthentication(RequireAuthentication.Mode.SERVICE)
    @GetMapping("/internal/restock/suggestions")
    public java.util.List<FulfillmentService.Restock> restock(
            @RequestParam(defaultValue = "60") int windowMinutes,
            @RequestParam(defaultValue = "120") int horizonMinutes) {
        if (windowMinutes < 1 || windowMinutes > 1440 || horizonMinutes < 1 || horizonMinutes > 10080) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid time window");
        }
        return fulfillment.suggestions(windowMinutes, horizonMinutes);
    }
}
