package com.blinkut.traffic;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class RejectionMetrics {
    public enum Reason {
        DATABASE_ADMISSION("database_admission"),
        INFLIGHT("inflight"),
        USER_RATE("user_rate"),
        WAITING_ROOM("waiting_room");

        private final String label;
        Reason(String label) { this.label = label; }
        public String label() { return label; }
    }

    private final EnumMap<Reason, Counter> counters = new EnumMap<>(Reason.class);

    public RejectionMetrics(MeterRegistry metrics, @Value("${app.role}") String role) {
        for (Reason reason : Reason.values()) {
            counters.put(reason, metrics.counter("blinkut.traffic.rejections",
                "service", role, "reason", reason.label()));
        }
    }

    public void record(Reason reason) {
        counters.get(reason).increment();
    }
}
