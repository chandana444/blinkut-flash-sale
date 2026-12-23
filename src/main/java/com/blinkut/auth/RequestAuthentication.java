package com.blinkut.auth;

import com.blinkut.traffic.RejectionMetrics;
import com.blinkut.traffic.RejectionMetrics.Reason;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Authorizes the matched controller method so security uses the same routing
 * decision as Spring MVC, including path parameters and encoded segments.
 */
@Component
public class RequestAuthentication implements HandlerInterceptor, WebMvcConfigurer {
    private final TokenService tokens;
    private final String serviceKey;
    private final String evaluationKeyHash;
    private final Semaphore customerDatabaseSlots;
    private final int customerDatabaseWaitMs;
    private final RejectionMetrics rejections;
    private static final String SLOT_HELD = RequestAuthentication.class.getName() + ".slotHeld";

    public RequestAuthentication(TokenService tokens, @Value("${app.service-key}") String serviceKey,
            @Value("${app.eval-access-key-hash}") String evaluationKeyHash,
            @Value("${app.customer-db-max-inflight}") int maxCustomerRequests,
            @Value("${app.customer-db-wait-ms}") int customerDatabaseWaitMs, RejectionMetrics rejections) {
        if (maxCustomerRequests < 1 || customerDatabaseWaitMs < 0) {
            throw new IllegalArgumentException("Invalid customer database admission limits");
        }
        this.tokens = tokens;
        this.serviceKey = serviceKey;
        this.evaluationKeyHash = evaluationKeyHash;
        this.customerDatabaseSlots = new Semaphore(maxCustomerRequests, true);
        this.customerDatabaseWaitMs = customerDatabaseWaitMs;
        this.rejections = rejections;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        if (!(handler instanceof HandlerMethod method)) {
            return true;
        }
        RequireAuthentication requirement = AnnotatedElementUtils.findMergedAnnotation(
            method.getMethod(), RequireAuthentication.class);
        if (requirement == null) {
            requirement = AnnotatedElementUtils.findMergedAnnotation(
                method.getBeanType(), RequireAuthentication.class);
        }
        if (requirement == null) {
            return true;
        }
        if (requirement.value() == RequireAuthentication.Mode.SERVICE) {
            String supplied = request.getHeader("X-Service-Key");
            if (serviceKey.isBlank() || supplied == null || !MessageDigest.isEqual(
                    serviceKey.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))) {
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                return false;
            }
        } else if (requirement.value() == RequireAuthentication.Mode.EVALUATION) {
            String supplied = request.getHeader("X-Eval-Key");
            if (evaluationKeyHash.isBlank() || supplied == null || supplied.length() > 256
                    || !MessageDigest.isEqual(evaluationKeyHash.getBytes(StandardCharsets.UTF_8),
                        sha256(supplied).getBytes(StandardCharsets.UTF_8))) {
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                return false;
            }
        } else {
            String authorization = request.getHeader("Authorization");
            if (authorization == null || !authorization.startsWith("Bearer ")) {
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                return false;
            }
            // Acquire before looking up the token so bursts cannot queue in the
            // database pool. Keep the slot through the controller's database work.
            if (!acquireCustomerDatabaseSlot()) {
                rejections.record(Reason.DATABASE_ADMISSION);
                response.setStatus(429);
                response.setHeader("Retry-After", "1");
                response.setContentType("application/json");
                response.getWriter().write("{\"error\":\"Service is busy\",\"reason\":\"database_admission\"}");
                return false;
            }
            boolean authenticated = false;
            try {
                String user = tokens.findUser(authorization.substring(7));
                if (user == null) {
                    response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                    return false;
                }
                request.setAttribute("userId", user);
                request.setAttribute(SLOT_HELD, true);
                authenticated = true;
            } finally {
                if (!authenticated) {
                    customerDatabaseSlots.release();
                }
            }
        }
        return true;
    }

    private boolean acquireCustomerDatabaseSlot() {
        try {
            return customerDatabaseSlots.tryAcquire(customerDatabaseWaitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception exception) {
        if (Boolean.TRUE.equals(request.getAttribute(SLOT_HELD))) {
            request.removeAttribute(SLOT_HELD);
            customerDatabaseSlots.release();
        }
    }

    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
