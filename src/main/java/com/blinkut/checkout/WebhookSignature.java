package com.blinkut.checkout;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class WebhookSignature {
    private final String secret;

    public WebhookSignature(@Value("${app.webhook-secret}") String secret) {
        this.secret = secret;
    }

    private byte[] digest(String timestamp, byte[] body) {
        if (secret.isBlank()) {
            throw new IllegalStateException("Webhook secret is not configured");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(body);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException(exception);
        }
    }

    public String sign(byte[] body) {
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(digest(timestamp, body));
    }

    public boolean valid(String header, byte[] body) {
        if (header == null || !header.matches("t=[0-9]{1,12},v1=[a-fA-F0-9]{64}") || secret.isBlank()) {
            return false;
        }
        String[] parts = header.split(",");
        String timestamp = parts[0].substring(2);
        long age = Instant.now().getEpochSecond() - Long.parseLong(timestamp);
        if (age < -300 || age > 300) {
            return false;
        }
        byte[] supplied = HexFormat.of().parseHex(parts[1].substring(3));
        return MessageDigest.isEqual(digest(timestamp, body), supplied);
    }
}
