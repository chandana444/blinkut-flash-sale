package com.blinkut.traffic;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class TrafficErrors {
    @ExceptionHandler(TrafficProtection.Limited.class)
    public ResponseEntity<Map<String, Object>> limited(TrafficProtection.Limited exception) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", exception.getMessage());
        body.put("reason", exception.reason().label());
        if (exception.position() != null) {
            body.put("queue_position", exception.position());
        }
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .header(HttpHeaders.RETRY_AFTER, "1").body(body);
    }

    @ExceptionHandler(TrafficProtection.Unavailable.class)
    public ResponseEntity<Map<String, String>> unavailable(TrafficProtection.Unavailable exception) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .header(HttpHeaders.RETRY_AFTER, "1").body(Map.of("error", exception.getMessage()));
    }
}
