package com.blinkut.inventory;

import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "app.role", havingValue = "inventory")
public class FulfillmentService {
    private final JdbcTemplate jdbc;

    public FulfillmentService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Candidate(String storeId, double distanceKm) {}
    public record Fulfillment(UUID reservation_id, String store_id, double distance_km) {}
    public record Restock(String store_id, String product_id, int available,
                          long units_sold, double units_per_minute, long suggested_units) {}

    public List<Candidate> candidates(String product, int qty, double latitude, double longitude) {
        return jdbc.query("""
            SELECT i.store_id,
              6371 * acos(least(1, greatest(-1,
                sin(radians(?)) * sin(radians(s.latitude)) +
                cos(radians(?)) * cos(radians(s.latitude)) * cos(radians(s.longitude - ?))
              ))) AS distance
            FROM inventory i JOIN store_locations s ON s.store_id = i.store_id
            WHERE i.product_id = ? AND i.available >= ?
            ORDER BY distance, i.store_id
            """, (rs, row) -> new Candidate(rs.getString("store_id"), rs.getDouble("distance")),
            latitude, latitude, longitude, product, qty);
    }

    public List<Restock> suggestions(int windowMinutes, int horizonMinutes) {
        return jdbc.query("""
            WITH sales AS (
              SELECT store_id, product_id, sum(qty) AS units
              FROM reservations
              WHERE status = 'CONFIRMED'
                AND confirmed_at >= now() - (? * interval '1 minute')
              GROUP BY store_id, product_id
            ), estimates AS (
              SELECT i.store_id, i.product_id, i.available, coalesce(s.units, 0) AS units,
                coalesce(s.units, 0)::double precision / ? AS velocity
              FROM inventory i LEFT JOIN sales s USING (store_id, product_id)
            )
            SELECT *, greatest(0, ceil(velocity * ? * 1.2) - available)::bigint AS suggested
            FROM estimates WHERE ceil(velocity * ? * 1.2) > available
            ORDER BY suggested DESC, store_id, product_id
            """, (rs, row) -> new Restock(rs.getString("store_id"), rs.getString("product_id"),
            rs.getInt("available"), rs.getLong("units"), rs.getDouble("velocity"), rs.getLong("suggested")),
            windowMinutes, windowMinutes, horizonMinutes, horizonMinutes);
    }
}
