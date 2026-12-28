package com.driveflow.modules.vehicle;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.Availability;
import com.driveflow.modules.order.OrderData.Page;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/v1/vehicles")
public class VehicleCatalog {
    public record Car(String id, String brand, String model, String category, int seats, String dailyPrice,
                      String status, long currentStoreId, List<String> imageIds) {}
    private static final String SELECT = """
            SELECT v.id,brand,model,category,seats,daily_price,status,current_store_id,
                   (SELECT GROUP_CONCAT(file_id ORDER BY position) FROM vehicle_image WHERE vehicle_id=v.id) AS images
            FROM vehicle v WHERE status='LISTED'
            """;
    private static final String IDS = "SELECT v.id FROM vehicle v WHERE status='LISTED'\n";
    private final JdbcClient db;
    private final Availability availability;

    public VehicleCatalog(JdbcClient db, Availability availability) {
        this.db = db;
        this.availability = availability;
    }

    private List<Car> cars(JdbcClient.StatementSpec query) {
        return query.query((rs,n) -> new Car(rs.getString("id"), rs.getString("brand"), rs.getString("model"),
                rs.getString("category"), rs.getInt("seats"), rs.getString("daily_price"), rs.getString("status"), rs.getLong("current_store_id"),
                rs.getString("images") == null ? List.of() : List.of(rs.getString("images").split(",")))).list();
    }

    @GetMapping
    public ApiResponse<Page<Car>> list(@RequestParam Map<String, String> params,
            @RequestParam(required = false) Long pickupStoreId, @RequestParam(required = false) Long returnStoreId,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate, @RequestParam(required = false) String category,
            @RequestParam(required = false) String model, @RequestParam(required = false) String brand,
            @RequestParam(required = false) BigDecimal minPrice, @RequestParam(required = false) BigDecimal maxPrice,
            @RequestParam(defaultValue = "1") @Min(1) int page, @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        if (!Set.of("pickupStoreId", "returnStoreId", "startDate", "endDate", "category", "model", "brand", "minPrice", "maxPrice", "page", "size")
                .containsAll(params.keySet()) || (minPrice != null && minPrice.signum() < 0)
                || (maxPrice != null && maxPrice.signum() < 0)
                || (minPrice != null && maxPrice != null && minPrice.compareTo(maxPrice) > 0)) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_FILTER");
        }
        var ids = db.sql(IDS + """
                AND (:pickup IS NULL OR current_store_id=:pickup) AND (:category IS NULL OR category=:category) AND (:brand IS NULL OR brand=:brand)
                AND (:model IS NULL OR LOCATE(:model,model)>0)
                AND (:min IS NULL OR daily_price>=:min) AND (:max IS NULL OR daily_price<=:max) ORDER BY id
                """).param("pickup", pickupStoreId).param("category", category).param("brand", brand).param("model", model)
                .param("min", minPrice).param("max", maxPrice).query(Long.class).list();
        if (startDate != null || endDate != null) {
            var busy = availability.blocked(ids, startDate, endDate, returnStoreId);
            ids = ids.stream().filter(id -> !busy.contains(id)).toList();
        }
        var pageIds = ids.stream().skip((page - 1L) * size).limit(size).toList();
        var items = pageIds.isEmpty() ? List.<Car>of()
                : cars(db.sql(SELECT + " AND v.id IN (:ids) ORDER BY v.id").param("ids", pageIds));
        return ApiResponse.ok(new Page<>(items, page, size, ids.size()));
    }

    @GetMapping("/{id}")
    public ApiResponse<Car> detail(@PathVariable long id) {
        return ApiResponse.ok(cars(db.sql(SELECT + " AND v.id=?").param(id)).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "VEHICLE_UNAVAILABLE")));
    }

    @GetMapping("/{id}/calendar")
    public ApiResponse<List<Availability.Day>> calendar(@PathVariable long id,
            @RequestParam LocalDate startDate, @RequestParam LocalDate endDate,
            @RequestParam(required = false) @Min(1) Long pickupStoreId,
            @RequestParam(required = false) @Min(1) Long returnStoreId) {
        var car = detail(id).data();
        long pickup = pickupStoreId == null ? car.currentStoreId() : pickupStoreId;
        return ApiResponse.ok(availability.calendar(id, startDate, endDate,
                pickup == car.currentStoreId(), returnStoreId != null && pickup != returnStoreId));
    }
}
