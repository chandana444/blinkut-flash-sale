package com.blinkut.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

class TokenCacheTest {
    @Test
    void cachesValidTokensAndInvalidatesOnRevocation() {
        var jdbc = mock(JdbcTemplate.class);
        var redis = mock(StringRedisTemplate.class);
        var cache = new TokenCache(3000, 100, new SimpleMeterRegistry());
        var tokens = new TokenService(jdbc, cache, redis, true);
        when(jdbc.queryForList(anyString(), eq(String.class), anyString()))
            .thenReturn(List.of("user"), List.of());

        assertThat(tokens.findUser("token")).isEqualTo("user");
        assertThat(tokens.findUser("token")).isEqualTo("user");
        verify(jdbc, times(1)).queryForList(anyString(), eq(String.class), anyString());
        tokens.revokeToken("token");
        assertThat(tokens.findUser("token")).isNull();
        verify(jdbc, times(2)).queryForList(anyString(), eq(String.class), anyString());
        verify(redis).convertAndSend(eq(TokenInvalidation.CHANNEL), anyString());
    }

    @Test
    void invalidationPreventsAnOlderLookupFromRefillingTheCache() {
        var cache = new TokenCache(3000, 100, new SimpleMeterRegistry());
        long generation = cache.generation();
        cache.invalidate("hash");
        cache.putIfCurrent("hash", "user", generation);
        assertThat(cache.get("hash")).isNull();
    }

    @Test
    void entriesExpireAndInvalidTokensAreNeverCached() throws Exception {
        var jdbc = mock(JdbcTemplate.class);
        var cache = new TokenCache(20, 100, new SimpleMeterRegistry());
        var tokens = new TokenService(jdbc, cache, mock(StringRedisTemplate.class), false);
        when(jdbc.queryForList(anyString(), eq(String.class), anyString()))
            .thenReturn(List.of("user"), List.of(), List.of());
        assertThat(tokens.findUser("token")).isEqualTo("user");
        Thread.sleep(60);
        assertThat(tokens.findUser("token")).isNull();
        assertThat(tokens.findUser("token")).isNull();
        verify(jdbc, times(3)).queryForList(anyString(), eq(String.class), anyString());
    }
}
