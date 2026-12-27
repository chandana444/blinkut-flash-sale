package com.blinkut.checkout;

import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

@Component
public class InventoryClient {
    private final RestClient client;

    public InventoryClient(@Value("${app.inventory-url}") String url,
                           @Value("${app.service-key}") String key) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(3000);
        client = RestClient.builder().baseUrl(url).requestFactory(factory)
            .defaultHeader("X-Service-Key", key)
            .requestInterceptor((request, body, execution) -> {
                String correlation = MDC.get("correlation_id");
                if (correlation != null) {
                    request.getHeaders().set("X-Correlation-ID", correlation);
                }
                return execution.execute(request, body);
            }).build();
    }

    public record Reservation(String userId, String status, boolean valid) {}

    public Reservation find(UUID id) {
        try {
            return client.get().uri("/internal/reservations/{id}", id)
                .retrieve().body(Reservation.class);
        } catch (HttpClientErrorException.NotFound exception) {
            return null;
        }
    }

    public Reservation extend(UUID id, String userId) {
        try {
            return client.post().uri(uri -> uri.path("/internal/reservations/{id}/extend")
                    .queryParam("userId", userId).build(id))
                .retrieve().body(Reservation.class);
        } catch (HttpClientErrorException.NotFound exception) {
            return null;
        } catch (HttpClientErrorException.Conflict exception) {
            return new Reservation(userId, "RELEASED", false);
        }
    }

    public boolean transition(UUID id, String action) {
        try {
            client.post().uri("/internal/reservations/{id}/{action}", id, action)
                .retrieve().toBodilessEntity();
            return true;
        } catch (HttpClientErrorException.Conflict exception) {
            return false;
        }
    }
}
