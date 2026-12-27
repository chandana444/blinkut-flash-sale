package com.blinkut.auth;

import static org.assertj.core.api.Assertions.assertThat;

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
    "app.role=inventory", "app.service-key=test-service-key",
    "app.events-enabled=false", "app.traffic-enabled=false", "app.eval-enabled=true",
    "app.eval-access-key-hash=1fed00bce36558d84016344ad33d2da055d609928a20546eec3b9f58b6d0d580"
})
class InventoryHttpSecurityTest extends HttpSecuritySupport {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TokenService tokens;

    @Test
    void revokedTokenCannotBeUsedAfterCommit() throws Exception {
        var user = tokens.createUser();
        assertThat(tokens.findUser(user.token())).isEqualTo(user.id());
        tokens.revokeToken(user.token());
        assertThat(request("POST", "/api/cart/reserve",
            Map.of("Authorization", "Bearer " + user.token()),
            "{\"store_id\":\"x\",\"product_id\":\"y\",\"qty\":1}").statusCode()).isEqualTo(401);
    }

    @Test
    void evaluationRoutesRequirePrivateKey() throws Exception {
        String body = "{\"store_id\":\"" + UUID.randomUUID() + "\",\"product_id\":\"milk\",\"stock\":1,\"users\":1}";
        for (String prefix : new String[] {"/api/eval", "/api/eval;probe"}) {
            assertThat(request("POST", prefix + "/setup", Map.of(), body).statusCode()).isEqualTo(401);
            assertThat(request("POST", prefix + "/setup", Map.of("X-Eval-Key", "wrong"), body).statusCode())
                .isEqualTo(401);
            assertThat(request("GET", prefix + "/stock?store_id=x&product_id=y", Map.of(), null).statusCode())
                .isEqualTo(401);
            assertThat(request("POST", prefix + "/stores", Map.of(), "{}").statusCode()).isEqualTo(401);
        }
        assertThat(request("POST", "/api/eval/setup", Map.of("X-Eval-Key", "test-evaluation-key"), body).statusCode())
            .isEqualTo(200);
    }

    @Test
    void evaluationSetupRejectsMissingStockBeforeChangingInventory() throws Exception {
        String store = UUID.randomUUID().toString();
        String body = "{\"store_id\":\"" + store + "\",\"product_id\":\"milk\",\"users\":1}";
        var response = request("POST", "/api/eval/setup", Map.of("X-Eval-Key", "test-evaluation-key"), body);
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory WHERE store_id = ?", Integer.class, store))
            .isZero();
    }

    @Test
    void serviceRoutesRequireKeyForEveryMatchedPath() throws Exception {
        var user = tokens.createUser();
        String store = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO inventory (store_id, product_id, available) VALUES (?, 'milk', 2)", store);
        String body = "{\"store_id\":\"" + store + "\",\"product_id\":\"milk\",\"qty\":1}";
        var reservation = request("POST", "/api/cart/reserve",
            Map.of("Authorization", "Bearer " + user.token()), body);
        assertThat(reservation.statusCode()).isEqualTo(200);
        String id = new com.fasterxml.jackson.databind.ObjectMapper()
            .readTree(reservation.body()).get("reservation_id").asText();

        for (String prefix : new String[] {"/internal", "/internal;probe"}) {
            assertThat(request("GET", prefix + "/reservations/" + id, Map.of(), null).statusCode()).isEqualTo(401);
            assertThat(request("POST", prefix + "/reservations/" + id + "/confirm", Map.of(), "{}").statusCode())
                .isEqualTo(401);
            assertThat(request("POST", prefix + "/reservations/" + id + "/release",
                Map.of("X-Service-Key", "wrong"), "{}").statusCode()).isEqualTo(401);
            assertThat(request("GET", prefix + "/restock/suggestions", Map.of(), null).statusCode()).isEqualTo(401);
        }
        assertThat(request("POST", "/internal/events/replay", Map.of(), "{\"action\":\"republish\"}").statusCode())
            .isEqualTo(401);
        assertThat(request("GET", "/internal/events/dead-letters", Map.of(), null).statusCode()).isEqualTo(401);
        assertThat(request("GET", "/internal%3Bprobe/reservations/" + id, Map.of(), null).statusCode())
            .isIn(400, 401, 404);
        var key = Map.of("X-Service-Key", "test-service-key");
        assertThat(request("POST", "/internal/events/replay", key, "{\"action\":\"republish\"}").statusCode())
            .isEqualTo(200);
        assertThat(request("GET", "/internal/events/dead-letters", key, null).statusCode()).isEqualTo(200);
        assertThat(request("GET", "/internal;probe/reservations/" + id, key, null).statusCode()).isEqualTo(200);
        assertThat(request("POST", "/internal;probe/reservations/" + id + "/confirm", key, "{}").statusCode())
            .isEqualTo(200);
    }

    @Test
    void overlongReservationIdempotencyKeyReturnsBadRequest() throws Exception {
        String store = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO inventory (store_id, product_id, available) VALUES (?, 'milk', 2)", store);
        var user = tokens.createUser();
        String body = "{\"store_id\":\"" + store + "\",\"product_id\":\"milk\",\"qty\":1}";

        var response = request("POST", "/api/cart/reserve",
            Map.of("Authorization", "Bearer " + user.token(), "Idempotency-Key", "x".repeat(201)), body);

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(jdbc.queryForObject("SELECT available FROM inventory WHERE store_id = ? AND product_id = 'milk'",
            Integer.class, store)).isEqualTo(2);
    }

    @Test
    void customerRoutesRequireBearerForEveryMatchedPath() throws Exception {
        String store = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO inventory (store_id, product_id, available) VALUES (?, 'milk', 2)", store);
        String body = "{\"store_id\":\"" + store + "\",\"product_id\":\"milk\",\"qty\":1}";
        for (String path : new String[] {"/api/cart/reserve", "/api/cart;probe/reserve"}) {
            assertThat(request("POST", path, Map.of(), body).statusCode()).isEqualTo(401);
            assertThat(request("POST", path, Map.of("Authorization", "Bearer invalid"), body).statusCode())
                .isEqualTo(401);
        }
        assertThat(request("POST", "/api/cart;probe/reserve",
            Map.of("Authorization", "Bearer " + tokens.createUser().token()), body).statusCode()).isEqualTo(200);
        assertThat(request("GET", "/health", Map.of(), null).statusCode()).isNotEqualTo(401);
    }
}
