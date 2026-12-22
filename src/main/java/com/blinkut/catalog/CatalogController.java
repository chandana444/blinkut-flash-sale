package com.blinkut.catalog;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Map;

@RestController
@ConditionalOnProperty(name = "app.role", havingValue = "catalog")
public class CatalogController {
    private final JdbcTemplate jdbc;

    public CatalogController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/stores/{storeId}/products")
    public List<Map<String, Object>> products(@PathVariable String storeId) {
        return jdbc.queryForList("""
            SELECT product_id, available FROM inventory WHERE store_id = ?
            """, storeId);
    }
}
