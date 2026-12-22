package com.blinkut.ops;

import com.blinkut.auth.RequireAuthentication;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequireAuthentication(RequireAuthentication.Mode.SERVICE)
@ConditionalOnProperty(name = "app.role", havingValue = "checkout")
public class OperationsMcpController {
    private final ObjectMapper mapper;
    private final CheckoutDiagnostics diagnostics;

    public OperationsMcpController(ObjectMapper mapper, CheckoutDiagnostics diagnostics) {
        this.mapper = mapper;
        this.diagnostics = diagnostics;
    }

    @PostMapping("/internal/ops/mcp")
    public ResponseEntity<JsonNode> handle(@RequestBody JsonNode request,
            @RequestHeader(value = "Origin", required = false) String origin) {
        if (origin != null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (!request.isObject() || !"2.0".equals(request.path("jsonrpc").asText())
                || !request.path("method").isTextual()) {
            return ResponseEntity.badRequest().body(error(null, -32600, "Invalid request"));
        }
        String method = request.get("method").asText();
        JsonNode id = request.get("id");
        if (id == null) {
            return ResponseEntity.accepted().build();
        }
        JsonNode params = request.path("params");
        try {
            Object result = switch (method) {
                case "initialize" -> Map.of(
                    "protocolVersion", "2025-11-25",
                    "capabilities", Map.of("tools", Map.of()),
                    "serverInfo", Map.of("name", "blinkut-ops", "version", "1.0.0"));
                case "ping" -> Map.of();
                case "tools/list" -> Map.of("tools", new Object[] {Map.of(
                    "name", "analyze_checkout_errors",
                    "description", "Inspect checkout request metrics, error logs and order states in an ISO 8601 time window.",
                    "inputSchema", Map.of("type", "object", "required", new String[] {"start", "end"},
                        "properties", Map.of(
                            "start", Map.of("type", "string", "description", "Inclusive UTC timestamp"),
                            "end", Map.of("type", "string", "description", "Exclusive UTC timestamp"))))});
                case "tools/call" -> callTool(params);
                default -> null;
            };
            if (result == null) {
                return ResponseEntity.ok(error(id, -32601, "Method not found"));
            }
            ObjectNode response = mapper.createObjectNode();
            response.put("jsonrpc", "2.0");
            response.set("id", id);
            response.set("result", mapper.valueToTree(result));
            return ResponseEntity.ok(response);
        } catch (IllegalArgumentException | DateTimeParseException exception) {
            return ResponseEntity.ok(error(id, -32602, exception.getMessage()));
        }
    }

    private Object callTool(JsonNode params) {
        if (!"analyze_checkout_errors".equals(params.path("name").asText())) {
            throw new IllegalArgumentException("Unknown tool");
        }
        JsonNode arguments = params.path("arguments");
        Instant start = Instant.parse(arguments.path("start").asText());
        Instant end = Instant.parse(arguments.path("end").asText());
        String evidence;
        try {
            evidence = mapper.writeValueAsString(diagnostics.analyze(start, end));
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
        return Map.of("content", new Object[] {Map.of("type", "text", "text", evidence)});
    }

    private ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode response = mapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id == null ? mapper.nullNode() : id);
        response.set("error", mapper.valueToTree(Map.of("code", code, "message", message)));
        return response;
    }
}
