package com.blinkut.checkout;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnProperty(name = "app.role", havingValue = "checkout")
public class PaymentWebhookController {
    private final WebhookSignature signatures;
    private final ObjectMapper mapper;
    private final OrderService orders;

    public PaymentWebhookController(WebhookSignature signatures, ObjectMapper mapper, OrderService orders) {
        this.signatures = signatures;
        this.mapper = mapper;
        this.orders = orders;
    }

    public record Payload(@JsonProperty("event_id") UUID eventId,
                          @JsonProperty("order_id") UUID orderId, String status) {}

    @PostMapping("/api/payments/webhook")
    public void receive(@RequestHeader(value = "X-Signature", required = false) String signature,
                        @RequestBody byte[] body) {
        if (!signatures.valid(signature, body)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid signature");
        }
        Payload payload;
        try {
            payload = mapper.readValue(body, Payload.class);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid payment payload");
        }
        if (payload == null || payload.eventId() == null || payload.orderId() == null
                || !("SUCCEEDED".equals(payload.status()) || "FAILED".equals(payload.status()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid payment payload");
        }
        orders.recordPayment(new OrderService.PaymentResult(payload.eventId(), payload.orderId(), payload.status()));
    }
}
