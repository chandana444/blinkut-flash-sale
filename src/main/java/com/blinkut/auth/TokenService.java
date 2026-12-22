package com.blinkut.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class TokenService {
    private final JdbcTemplate jdbc;
    private final SecureRandom random = new SecureRandom();

    public TokenService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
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
        List<String> users = jdbc.queryForList(
            "SELECT user_id FROM auth_tokens WHERE token_hash = ?", String.class, hash(token));
        return users.isEmpty() ? null : users.get(0);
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
