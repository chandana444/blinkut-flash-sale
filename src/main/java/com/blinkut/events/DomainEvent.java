package com.blinkut.events;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.UUID;

public record DomainEvent(UUID event_id, String event_type, String aggregate_id,
                          long sequence, Instant occurred_at, String correlation_id, JsonNode data) {}
