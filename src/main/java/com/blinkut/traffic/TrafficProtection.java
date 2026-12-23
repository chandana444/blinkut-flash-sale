package com.blinkut.traffic;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Semaphore;
import com.blinkut.traffic.RejectionMetrics.Reason;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class TrafficProtection {
    private static final DefaultRedisScript<Long> RATE = new DefaultRedisScript<>("""
        local count = redis.call('INCR', KEYS[1])
        if count == 1 then redis.call('PEXPIRE', KEYS[1], 1000) end
        return count
        """, Long.class);

    private static final DefaultRedisScript<Long> WAITING_ROOM = new DefaultRedisScript<>("""
        local time = redis.call('TIME')
        local now = time[1] * 1000 + math.floor(time[2] / 1000)
        local expired = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', now)
        for _, member in ipairs(expired) do
          redis.call('ZREM', KEYS[1], member)
          redis.call('ZREM', KEYS[2], member)
        end
        local member = ARGV[1]
        if not redis.call('ZSCORE', KEYS[1], member) then
          local sequence = redis.call('INCR', KEYS[3])
          redis.call('ZADD', KEYS[1], sequence, member)
        end
        redis.call('ZADD', KEYS[2], now + 30000, member)
        for i = 1, 3 do redis.call('PEXPIRE', KEYS[i], 60000) end
        local head = redis.call('ZRANGE', KEYS[1], 0, 0)[1]
        local used = tonumber(redis.call('GET', KEYS[4]) or '0')
        if head == member and used < tonumber(ARGV[2]) then
          local count = redis.call('INCR', KEYS[4])
          if count == 1 then redis.call('PEXPIRE', KEYS[4], 1000) end
          redis.call('ZREM', KEYS[1], member)
          redis.call('ZREM', KEYS[2], member)
          return 0
        end
        return (redis.call('ZRANK', KEYS[1], member) or 0) + 1
        """, Long.class);

    private final StringRedisTemplate redis;
    private final Semaphore inflight;
    private final boolean enabled;
    private final int admissions;
    private final int rate;
    private final RejectionMetrics rejections;

    public TrafficProtection(StringRedisTemplate redis, @Value("${app.traffic-enabled}") boolean enabled,
            @Value("${app.admissions-per-second}") int admissions,
            @Value("${app.requests-per-user-second}") int rate, @Value("${app.max-inflight}") int maxInflight,
            RejectionMetrics rejections) {
        if (admissions < 1 || rate < 1 || maxInflight < 1) {
            throw new IllegalArgumentException("Traffic limits must be positive");
        }
        this.redis = redis;
        this.enabled = enabled;
        this.admissions = admissions;
        this.rate = rate;
        this.inflight = new Semaphore(maxInflight);
        this.rejections = rejections;
    }

    public Permit enter(String user, String route, String store, String product) {
        if (!enabled) {
            return new Permit(null);
        }
        if (!inflight.tryAcquire()) {
            throw limited("Service is busy", null, Reason.INFLIGHT);
        }
        try {
            Long count = redis.execute(RATE, List.of("rate:" + route + ":" + hash(user)));
            if (count == null || count > rate) {
                throw limited("Rate limit exceeded", null, Reason.USER_RATE);
            }
            if (store != null) {
                String prefix = "waiting:" + hash(store.length() + ":" + store + product);
                Long position = redis.execute(WAITING_ROOM,
                    List.of(prefix + ":queue", prefix + ":expiry", prefix + ":sequence", prefix + ":admitted"),
                    user, Integer.toString(admissions));
                if (position == null || position > 0) {
                    throw limited("Waiting for flash sale admission", position, Reason.WAITING_ROOM);
                }
            }
            return new Permit(inflight);
        } catch (DataAccessException exception) {
            inflight.release();
            throw new Unavailable(exception);
        } catch (RuntimeException exception) {
            inflight.release();
            throw exception;
        }
    }

    private Limited limited(String message, Long position, Reason reason) {
        rejections.record(reason);
        return new Limited(message, position, reason);
    }

    private String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    public static final class Permit implements AutoCloseable {
        private final Semaphore semaphore;

        private Permit(Semaphore semaphore) {
            this.semaphore = semaphore;
        }

        @Override
        public void close() {
            if (semaphore != null) {
                semaphore.release();
            }
        }
    }

    public static class Limited extends RuntimeException {
        private final Long position;
        private final Reason reason;

        public Limited(String message, Long position, Reason reason) {
            super(message);
            this.position = position;
            this.reason = reason;
        }

        public Long position() {
            return position;
        }

        public Reason reason() { return reason; }
    }

    public static class Unavailable extends RuntimeException {
        public Unavailable(Throwable cause) {
            super("Traffic protection is temporarily unavailable", cause);
        }
    }
}
