package com.blinkut.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class RequestAuthentication extends OncePerRequestFilter {
    private final TokenService tokens;
    private final String serviceKey;

    public RequestAuthentication(TokenService tokens, @Value("${app.service-key}") String serviceKey) {
        this.tokens = tokens;
        this.serviceKey = serviceKey;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        if (path.startsWith("/internal/")) {
            String supplied = request.getHeader("X-Service-Key");
            if (serviceKey.isBlank() || supplied == null || !MessageDigest.isEqual(
                    serviceKey.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))) {
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                return;
            }
        } else if (path.equals("/api/cart/reserve") || path.equals("/api/checkout")
                || path.startsWith("/api/orders/")) {
            String authorization = request.getHeader("Authorization");
            if (authorization == null || !authorization.startsWith("Bearer ")) {
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                return;
            }
            String user = tokens.findUser(authorization.substring(7));
            if (user == null) {
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                return;
            }
            request.setAttribute("userId", user);
        }
        chain.doFilter(request, response);
    }
}
