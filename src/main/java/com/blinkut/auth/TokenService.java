package com.blinkut.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class TokenService {
    private static final Logger log = LoggerFactory.getLogger(TokenService.class);
    private final JdbcTemplate jdbc;
    private final TokenCache cache;
    private final StringRedisTemplate redis;
    private final boolean publishInvalidations;
    private final SecureRandom random = new SecureRandom();

    public TokenService(JdbcTemplate jdbc, TokenCache cache, StringRedisTemplate redis,
            @Value("${app.token-invalidation-enabled}") boolean publishInvalidations) {
        this.jdbc = jdbc;
        this.cache = cache;
        this.redis = redis;
        this.publishInvalidations = publishInvalidations;
    }

    public TestUser createUser() {
        String id = UUID.randomUUID().toString();
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        jdbc.update("INSERT INTO auth_tokens (token_hash, user_id) VALUES (?, ?)", hash(token), id);
        return new TestUser(id, token);
    }

    public String findUser(String token) {
        if (token == null || token.isBlank() || token.length() > 256) {
            return null;
        }
        String tokenHash = hash(token);
        String cached = cache.get(tokenHash);
        if (cached != null) {
            return cached;
        }
        long generation = cache.generation();
        List<String> users = jdbc.queryForList(
            "SELECT user_id FROM auth_tokens WHERE token_hash = ?", String.class, tokenHash);
        if (users.isEmpty()) {
            return null;
        }
        String user = users.get(0);
        cache.putIfCurrent(tokenHash, user, generation);
        return user;
    }

    @Transactional
    public void revokeToken(String token) {
        if (token == null || token.isBlank() || token.length() > 256) {
            return;
        }
        String tokenHash = hash(token);
        jdbc.update("DELETE FROM auth_tokens WHERE token_hash = ?", tokenHash);
        Runnable invalidate = () -> {
            cache.invalidate(tokenHash);
            if (publishInvalidations) {
                try {
                    redis.convertAndSend(TokenInvalidation.CHANNEL, tokenHash);
                } catch (DataAccessException exception) {
                    log.warn("Token cache invalidation could not be published; entries expire by TTL", exception);
                }
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { invalidate.run(); }
            });
        } else {
            invalidate.run();
        }
    }

    private String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    public record TestUser(String id, String token) {}
}
