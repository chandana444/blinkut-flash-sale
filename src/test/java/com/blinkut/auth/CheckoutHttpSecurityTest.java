package com.blinkut.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "app.role=checkout", "app.service-key=test-service-key",
    "app.events-enabled=false", "app.traffic-enabled=false"
})
class CheckoutHttpSecurityTest extends HttpSecuritySupport {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired TokenService tokens;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;

    private String callRequest(String method, Map<String, ?> params) throws Exception {
        return mapper.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params));
    }

    private JsonNode authorizedRpc(String method, Map<String, ?> params) throws Exception {
        var response = request("POST", "/internal/ops/mcp",
            Map.of("X-Service-Key", "test-service-key"), callRequest(method, params));
        assertThat(response.statusCode()).isEqualTo(200);
        return mapper.readTree(response.body());
    }

    @Test
    void mcpRequiresServiceKeyEvenWithPathParameters() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";
        for (String path : new String[] {"/internal/ops/mcp", "/internal;probe/ops/mcp"}) {
            assertThat(request("POST", path, Map.of(), body).statusCode()).isEqualTo(401);
            assertThat(request("POST", path, Map.of("X-Service-Key", "wrong"), body).statusCode()).isEqualTo(401);
            var response = request("POST", path, Map.of("X-Service-Key", "test-service-key"), body);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains("analyze_checkout_errors");
        }
        assertThat(request("POST", "/internal/ops/mcp",
            Map.of("X-Service-Key", "test-service-key", "Origin", "https://example.com"), body).statusCode())
            .isEqualTo(403);
    }

    @Test
    void orderLookupRequiresBearerOnEveryMatchedPath() throws Exception {
        String id = UUID.randomUUID().toString();
        for (String path : new String[] {"/api/orders/" + id, "/api/orders;probe/" + id}) {
            assertThat(request("GET", path, Map.of(), null).statusCode()).isEqualTo(401);
            assertThat(request("GET", path, Map.of("Authorization", "Bearer invalid"), null).statusCode())
                .isEqualTo(401);
            assertThat(request("GET", path,
                Map.of("Authorization", "Bearer " + tokens.createUser().token()), null).statusCode())
                .isEqualTo(404);
        }
    }

    @Test
    void everyMcpMethodRequiresServiceCredentials() throws Exception {
        for (String method : new String[] {"initialize", "tools/list", "tools/call", "ping"}) {
            String body = callRequest(method, Map.of("name", "analyze_checkout_errors",
                "arguments", Map.of("start", "2024-01-01T00:00:00Z", "end", "2024-01-01T01:00:00Z")));
            for (String path : new String[] {"/internal/ops/mcp", "/internal;probe/ops/mcp"}) {
                assertThat(request("POST", path, Map.of(), body).statusCode()).isEqualTo(401);
                assertThat(request("POST", path, Map.of("X-Service-Key", "wrong"), body).statusCode())
                    .isEqualTo(401);
                assertThat(request("POST", path, Map.of("Authorization", "Bearer " + tokens.createUser().token()),
                    body).statusCode()).isEqualTo(401);
                assertThat(request("POST", path,
                    Map.of("X-Service-Key", "test-service-key", "Origin", "https://example.com"), body).statusCode())
                    .isEqualTo(403);
            }
        }
        assertThat(authorizedRpc("initialize", Map.of()).path("result").path("serverInfo").path("name").asText())
            .isEqualTo("blinkut-ops");
        assertThat(authorizedRpc("tools/list", Map.of()).path("result").path("tools").get(0).path("name").asText())
            .isEqualTo("analyze_checkout_errors");
    }

    @Test
    void authorizedDiagnosticsReturnsOnlyCheckoutEvidenceInRequestedWindow() throws Exception {
        jdbc.update("""
            INSERT INTO request_observations (observed_at, service, route, status, duration_ms, correlation_id, detail)
            VALUES ('2024-01-01 00:10:00+00', 'checkout', '/api/checkout', 503, 120, 'test-checkout', 'dependency_unavailable'),
                   ('2024-01-01 00:20:00+00', 'checkout', '/api/checkout', 200, 20, 'test-success', NULL),
                   ('2024-01-01 00:10:00+00', 'inventory', '/api/cart/reserve', 500, 900, 'other-service', 'server_error'),
                   ('2024-01-01 01:00:00+00', 'checkout', '/api/checkout', 500, 900, 'outside-window', 'server_error')
            """);
        var response = authorizedRpc("tools/call", Map.of("name", "analyze_checkout_errors",
            "arguments", Map.of("start", "2024-01-01T00:00:00Z", "end", "2024-01-01T01:00:00Z")));
        JsonNode evidence = mapper.readTree(response.path("result").path("content").get(0).path("text").asText());
        assertThat(evidence.path("request_metrics").path("requests").asInt()).isEqualTo(2);
        assertThat(evidence.path("request_metrics").path("errors").asInt()).isEqualTo(1);
        assertThat(evidence.path("error_examples").toString()).contains("test-checkout")
            .doesNotContain("other-service", "outside-window");
    }

    @Test
    void rejectsInvalidDiagnosticRequests() throws Exception {
        for (Map<String, String> arguments : java.util.List.of(
                Map.of("start", "bad", "end", "2024-01-01T01:00:00Z"),
                Map.of("start", "2024-01-02T00:00:00Z", "end", "2024-01-01T00:00:00Z"),
                Map.of("start", "2024-01-01T00:00:00Z", "end", "2024-01-03T00:00:00Z"))) {
            var response = authorizedRpc("tools/call", Map.of("name", "analyze_checkout_errors", "arguments", arguments));
            assertThat(response.path("error").path("code").asInt()).isEqualTo(-32602);
        }
        var unknown = authorizedRpc("tools/call", Map.of("name", "unknown", "arguments", Map.of()));
        assertThat(unknown.path("error").path("code").asInt()).isEqualTo(-32602);
    }
}
