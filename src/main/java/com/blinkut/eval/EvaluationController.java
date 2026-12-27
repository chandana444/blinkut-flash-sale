package com.blinkut.eval;

import com.blinkut.auth.TokenService;
import com.blinkut.auth.RequireAuthentication;
import com.blinkut.events.Outbox;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.DecimalMin;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnExpression("'${app.role}' == 'inventory' && ${app.eval-enabled:false}")
@RequireAuthentication(RequireAuthentication.Mode.EVALUATION)
public class EvaluationController {
    private final JdbcTemplate jdbc;
    private final TokenService tokens;
    private final Outbox outbox;

    private final boolean enabled;

    public EvaluationController(JdbcTemplate jdbc, TokenService tokens, Outbox outbox,
                                @Value("${app.eval-enabled}") boolean enabled) {
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.outbox = outbox;
        this.enabled = enabled;
    }

    public record SetupRequest(
        @JsonProperty("store_id") @NotBlank String storeId,
        @JsonProperty("product_id") @NotBlank String productId,
        @NotNull @Min(0) Integer stock,
        @Min(1) @Max(10000) int users
    ) {}

    public record StoreLocation(@NotBlank String store_id,
        @NotNull @DecimalMin("-90") @DecimalMax("90") Double latitude,
        @NotNull @DecimalMin("-180") @DecimalMax("180") Double longitude) {}

    @PostMapping("/api/eval/stores")
    public void store(@Valid @RequestBody StoreLocation location) {
        requireEnabled();
        jdbc.update("""
            INSERT INTO store_locations (store_id, latitude, longitude) VALUES (?, ?, ?)
            ON CONFLICT (store_id) DO UPDATE SET latitude = EXCLUDED.latitude, longitude = EXCLUDED.longitude
            """, location.store_id(), location.latitude(), location.longitude());
    }

    public record StockAudit(int available, long held, long confirmed) {}

    @GetMapping("/api/eval/stock")
    public StockAudit audit(@RequestParam("store_id") String store, @RequestParam("product_id") String product) {
        requireEnabled();
        List<StockAudit> rows = jdbc.query("""
            SELECT i.available,
              coalesce(sum(r.qty) FILTER (WHERE r.status = 'HELD'), 0) AS held,
              coalesce(sum(r.qty) FILTER (WHERE r.status = 'CONFIRMED'), 0) AS confirmed
            FROM inventory i LEFT JOIN reservations r USING (store_id, product_id)
            WHERE i.store_id = ? AND i.product_id = ?
            GROUP BY i.available
            """, (rs, row) -> new StockAudit(rs.getInt("available"), rs.getLong("held"),
                rs.getLong("confirmed")), store, product);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return rows.get(0);
    }

    private void requireEnabled() {
        if (!enabled) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    public record SetupResponse(List<TokenService.TestUser> users) {}

    @PostMapping("/api/eval/setup")
    @Transactional
    public SetupResponse setup(@Valid @RequestBody SetupRequest request) {
        requireEnabled();
        jdbc.update("""
            INSERT INTO inventory (store_id, product_id, available) VALUES (?, ?, ?)
            ON CONFLICT (store_id, product_id) DO UPDATE SET available = EXCLUDED.available
            """, request.storeId(), request.productId(), request.stock());
        outbox.inventoryChanged(request.storeId(), request.productId());
        List<TokenService.TestUser> users = new ArrayList<>();
        for (int i = 0; i < request.users(); i++) {
            users.add(tokens.createUser());
        }
        return new SetupResponse(users);
    }
}
