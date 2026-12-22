package com.blinkut.catalog;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class CatalogCache {
    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final Duration ttl;

    public record Product(String product_id, int available) {}

    public CatalogCache(JdbcTemplate jdbc, StringRedisTemplate redis, ObjectMapper mapper,
                        @Value("${app.catalog-cache-seconds}") long seconds) {
        if (seconds < 1) {
            throw new IllegalArgumentException("Cache TTL must be positive");
        }
        this.jdbc = jdbc;
        this.redis = redis;
        this.mapper = mapper;
        this.ttl = Duration.ofSeconds(seconds);
    }

    private String key(String store) {
        return "catalog:" + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(store.getBytes(StandardCharsets.UTF_8));
    }

    public List<Product> products(String store) {
        try {
            String prefix = key(store);
            String generation = redis.opsForValue().get(prefix + ":generation");
            String cacheKey = prefix + ":data:" + (generation == null ? "0" : generation);
            String cached = redis.opsForValue().get(cacheKey);
            if (cached != null) {
                return mapper.readValue(cached, new TypeReference<List<Product>>() {});
            }
            List<Product> products = load(store);
            try {
                redis.opsForValue().set(cacheKey, mapper.writeValueAsString(products), ttl);
            } catch (Exception ignored) {
                // The read model remains available when the cache is unavailable.
            }
            return products;
        } catch (Exception exception) {
            return load(store);
        }
    }

    private List<Product> load(String store) {
        return jdbc.query("""
            SELECT product_id, available FROM catalog_stock WHERE store_id = ? ORDER BY product_id
            """, (rs, row) -> new Product(rs.getString("product_id"), rs.getInt("available")), store);
    }

    public void invalidateAfterCommit(String store) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    redis.opsForValue().increment(key(store) + ":generation");
                } catch (DataAccessException ignored) {
                    // Cached entries expire after the short TTL.
                }
            }
        });
    }
}
