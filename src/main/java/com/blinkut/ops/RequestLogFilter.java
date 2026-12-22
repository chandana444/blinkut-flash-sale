package com.blinkut.ops;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RequestLogFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(RequestLogFilter.class);
    private final RequestTelemetry telemetry;

    public RequestLogFilter(RequestTelemetry telemetry) {
        this.telemetry = telemetry;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/actuator/") || path.equals("/health") || path.startsWith("/internal/ops/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        long start = System.nanoTime();
        boolean completed = false;
        try {
            chain.doFilter(request, response);
            completed = true;
        } finally {
            int status = completed ? response.getStatus() : 500;
            Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            String route = pattern == null ? "unmatched" : pattern.toString();
            double duration = (System.nanoTime() - start) / 1_000_000.0;
            Object suppliedDetail = request.getAttribute("ops.detail");
            String detail = suppliedDetail == null ? defaultDetail(status) : suppliedDetail.toString();
            String correlation = MDC.get("correlation_id");
            if (correlation == null) {
                correlation = "unknown";
            }
            telemetry.record(new RequestTelemetry.Observation(
                Instant.now(), route, status, duration, correlation, detail));
            log.info("http_request route={} status={} duration_ms={} detail={}", route, status, duration, detail);
        }
    }

    private String defaultDetail(int status) {
        return switch (status) {
            case 400 -> "invalid_request";
            case 401 -> "unauthorized";
            case 404 -> "not_found";
            case 409 -> "conflict";
            case 429 -> "traffic_limited";
            case 503 -> "dependency_unavailable";
            default -> status >= 500 ? "server_error" : null;
        };
    }
}
