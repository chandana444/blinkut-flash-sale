package com.blinkut.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class TokenCache {
    private final Cache<String, String> entries;
    private final Counter hits;
    private final Counter misses;
    private long generation;

    public TokenCache(@Value("${app.token-cache-ttl-ms}") long ttlMs,
            @Value("${app.token-cache-max-size}") long maxSize, MeterRegistry metrics) {
        if (ttlMs < 1 || maxSize < 1) {
            throw new IllegalArgumentException("Token cache limits must be positive");
        }
        entries = Caffeine.newBuilder().maximumSize(maxSize)
            .expireAfterWrite(Duration.ofMillis(ttlMs)).build();
        hits = metrics.counter("blinkut.auth.cache", "result", "hit");
        misses = metrics.counter("blinkut.auth.cache", "result", "miss");
    }

    public String get(String tokenHash) {
        String user = entries.getIfPresent(tokenHash);
        if (user == null) {
            misses.increment();
        } else {
            hits.increment();
        }
        return user;
    }

    public synchronized long generation() {
        return generation;
    }

    // A lookup begun before an invalidation must not repopulate the cache.
    public synchronized void putIfCurrent(String tokenHash, String user, long lookupGeneration) {
        if (generation == lookupGeneration) {
            entries.put(tokenHash, user);
        }
    }

    public synchronized void invalidate(String tokenHash) {
        generation++;
        entries.invalidate(tokenHash);
    }
}
