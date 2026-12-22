package com.blinkut.catalog;

import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "app.role", havingValue = "catalog")
public class CatalogController {
    private final CatalogCache catalog;

    public CatalogController(CatalogCache catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/api/stores/{storeId}/products")
    public List<CatalogCache.Product> products(@PathVariable String storeId) {
        return catalog.products(storeId);
    }
}
