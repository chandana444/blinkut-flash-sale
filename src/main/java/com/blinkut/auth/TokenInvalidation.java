package com.blinkut.auth;

import java.nio.charset.StandardCharsets;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration
@ConditionalOnProperty(name = "app.token-invalidation-enabled", havingValue = "true")
public class TokenInvalidation {
    public static final String CHANNEL = "blinkut:auth:invalidate";

    @Bean
    RedisMessageListenerContainer tokenInvalidationListener(RedisConnectionFactory factory, TokenCache cache) {
        var container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        container.addMessageListener((message, pattern) -> {
            String hash = new String(message.getBody(), StandardCharsets.UTF_8);
            if (hash.matches("[0-9a-f]{64}")) {
                cache.invalidate(hash);
            }
        }, new ChannelTopic(CHANNEL));
        return container;
    }
}
