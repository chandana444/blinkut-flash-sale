package com.blinkut.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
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

    public RequestAuthentication(TokenService tokens, @Value("${app.service-key}") String serviceKey) {
        this.tokens = tokens;
        this.serviceKey = serviceKey;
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
        } else {
            String authorization = request.getHeader("Authorization");
            if (authorization == null || !authorization.startsWith("Bearer ")) {
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                return false;
            }
            String user = tokens.findUser(authorization.substring(7));
            if (user == null) {
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                return false;
            }
            request.setAttribute("userId", user);
        }
        return true;
    }
}
