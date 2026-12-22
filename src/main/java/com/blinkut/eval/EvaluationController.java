package com.blinkut.eval;

import com.blinkut.auth.TokenService;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "app.role", havingValue = "inventory")
public class EvaluationController {
    private final JdbcTemplate jdbc;
    private final TokenService tokens;

    private final boolean enabled;

    public EvaluationController(JdbcTemplate jdbc, TokenService tokens,
                                @Value("${app.eval-enabled}") boolean enabled) {
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.enabled = enabled;
    }

    public record SetupRequest(
        @JsonProperty("store_id") @NotBlank String storeId,
        @JsonProperty("product_id") @NotBlank String productId,
        @Min(0) int stock,
        @Min(1) @Max(10000) int users
    ) {}

    public record SetupResponse(List<TokenService.TestUser> users) {}

    @PostMapping("/api/eval/setup")
    @Transactional
    public SetupResponse setup(@Valid @RequestBody SetupRequest request) {
        if (!enabled) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        jdbc.update("""
            INSERT INTO inventory (store_id, product_id, available) VALUES (?, ?, ?)
            ON CONFLICT (store_id, product_id) DO UPDATE SET available = EXCLUDED.available
            """, request.storeId(), request.productId(), request.stock());
        List<TokenService.TestUser> users = new ArrayList<>();
        for (int i = 0; i < request.users(); i++) {
            users.add(tokens.createUser());
        }
        return new SetupResponse(users);
    }
}
