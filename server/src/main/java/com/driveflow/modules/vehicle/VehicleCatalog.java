package com.driveflow.modules.vehicle;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.Availability;
import com.driveflow.modules.order.OrderData.Page;
import com.driveflow.modules.pricing.BookingPricing;
import com.driveflow.modules.user.entity.Account.UserView;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.stream.Collectors;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/v1/vehicles")
public class VehicleCatalog {
    public record Car(String id, String brand, String model, String category, int seats, String dailyPrice,
                      String status, long currentStoreId, String energy, String gearbox, int luggageL,
                      String totalPrice, Integer sameModelCount, List<String> imageIds) {}
    public record TimedAvailability(boolean available) {}
    public enum Sort { DEFAULT, DAILY_ASC, DAILY_DESC, TOTAL_ASC, TOTAL_DESC }
    private static final String SELECT = """
            SELECT v.id,brand,model,category,seats,daily_price,status,current_store_id,energy,gearbox,luggage_l,
                   (SELECT GROUP_CONCAT(file_id ORDER BY position) FROM vehicle_image WHERE vehicle_id=v.id) AS images
            FROM vehicle v WHERE status='LISTED'
            """;
    private static final String IDS = "SELECT v.id FROM vehicle v WHERE status='LISTED'\n";
    private static final String FILTERS = """
            AND (:pickup IS NULL OR current_store_id=:pickup) AND (:category IS NULL OR category=:category)
            AND (:brand IS NULL OR brand=:brand)
            AND (:model IS NULL OR LOCATE(:model,model)>0)
            AND (:energy IS NULL OR energy=:energy) AND (:gearbox IS NULL OR gearbox=:gearbox)
            AND (:seats IS NULL OR seats>=:seats) AND (:luggage IS NULL OR luggage_l>=:luggage)
            AND (:min IS NULL OR daily_price>=:min) AND (:max IS NULL OR daily_price<=:max)
            AND (:favoriteOwner IS NULL OR EXISTS (
                SELECT 1 FROM vehicle_favorite f WHERE f.user_id=:favoriteOwner AND f.vehicle_id=v.id))
            """;
    private static final Set<String> ENERGIES = Set.of("PETROL", "HYBRID", "EV");
    private static final Set<String> GEARBOXES = Set.of("AUTO", "MANUAL");

    private final JdbcClient db;
    private final Availability availability;
    private final BookingPricing pricing;

    public VehicleCatalog(JdbcClient db, Availability availability, BookingPricing pricing) {
        this.db = db;
        this.availability = availability;
        this.pricing = pricing;
    }

    private List<Car> cars(JdbcClient.StatementSpec query) {
        return query.query((rs,n) -> new Car(rs.getString("id"), rs.getString("brand"), rs.getString("model"),
                rs.getString("category"), rs.getInt("seats"), rs.getString("daily_price"), rs.getString("status"),
                rs.getLong("current_store_id"), rs.getString("energy"), rs.getString("gearbox"), rs.getInt("luggage_l"),
                null, null,
                rs.getString("images") == null ? List.of() : List.of(rs.getString("images").split(",")))).list();
    }

    @GetMapping
    public ApiResponse<Page<Car>> list(@AuthenticationPrincipal UserView actor, @RequestParam Map<String, String> params,
            @RequestParam(required = false) Long pickupStoreId, @RequestParam(required = false) Long returnStoreId,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate, @RequestParam(required = false) String category,
            @RequestParam(required = false) OffsetDateTime startAt,
            @RequestParam(required = false) OffsetDateTime endAt,
            @RequestParam(required = false) String model, @RequestParam(required = false) String brand,
            @RequestParam(required = false) BigDecimal minPrice, @RequestParam(required = false) BigDecimal maxPrice,
            @RequestParam(required = false) String energy, @RequestParam(required = false) String gearbox,
            @RequestParam(required = false) @Min(1) @Max(9) Integer minSeats,
            @RequestParam(required = false) @Min(0) @Max(2000) Integer minLuggage,
            @RequestParam(defaultValue = "false") boolean favoritesOnly,
            @RequestParam(defaultValue = "DEFAULT") Sort sort,
            @RequestParam(defaultValue = "1") @Min(1) int page, @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        if (!Set.of("pickupStoreId", "returnStoreId", "startDate", "endDate", "startAt", "endAt", "category", "model", "brand",
                "minPrice", "maxPrice", "energy", "gearbox", "minSeats", "minLuggage", "page", "size", "sort", "favoritesOnly")
                .containsAll(params.keySet()) || (minPrice != null && minPrice.signum() < 0)
                || (maxPrice != null && maxPrice.signum() < 0)
                || (minPrice != null && maxPrice != null && minPrice.compareTo(maxPrice) > 0)
                || (energy != null && !ENERGIES.contains(energy))
                || (gearbox != null && !GEARBOXES.contains(gearbox))) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_FILTER");
        }
        if (favoritesOnly && !"USER".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        Long favoriteOwner = favoritesOnly ? Long.valueOf(actor.id()) : null;
        boolean timed = startAt != null || endAt != null;
        boolean dated = startDate != null || endDate != null;
        if ((timed && dated) || (timed && (startAt == null || endAt == null))) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_FILTER");
        }
        if (timed) {
            availability.validateTime(startAt, endAt);
            if (pickupStoreId != null) availability.validateBusinessHours(pickupStoreId, startAt);
            if (returnStoreId != null) availability.validateBusinessHours(returnStoreId, endAt);
        }
        String ordering = switch (sort) {
            case DAILY_ASC -> " ORDER BY daily_price ASC,v.id";
            case DAILY_DESC -> " ORDER BY daily_price DESC,v.id";
            default -> " ORDER BY v.id";
        };
        var ids = bind(db.sql(IDS + FILTERS + ordering), pickupStoreId, category, brand, model, energy,
                gearbox, minSeats, minLuggage, minPrice, maxPrice, favoriteOwner).query(Long.class).list();
        Map<String, Integer> models = modelCounts(pickupStoreId, category, brand, model, energy, gearbox,
                minSeats, minLuggage, minPrice, maxPrice, favoriteOwner);
        if (timed || startDate != null || endDate != null) {
            var busy = timed ? availability.blockedAt(ids, startAt.toInstant(), endAt.toInstant(), returnStoreId)
                    : availability.blocked(ids, startDate, endDate, returnStoreId);
            subtractBusyModels(models, busy);
            ids = ids.stream().filter(id -> !busy.contains(id)).toList();
        }
        boolean totalSort = sort == Sort.TOTAL_ASC || sort == Sort.TOTAL_DESC;
        long offset = (page - 1L) * size;
        var selected = totalSort ? ids : ids.stream().skip(offset).limit(size).toList();
        var items = selected.isEmpty() ? List.<Car>of() : cars(db.sql(SELECT + " AND v.id IN (:ids)").param("ids", selected));
        if (timed && !items.isEmpty()) {
            items = withTotalsAt(items, startAt, endAt, pickupStoreId, returnStoreId);
        } else if (startDate != null && endDate != null && !items.isEmpty()) {
            items = withTotals(items, startDate, endDate, pickupStoreId, returnStoreId);
        }
        if (totalSort) {
            Comparator<Car> byTotal = Comparator.comparing(car -> new BigDecimal(
                    car.totalPrice() == null ? car.dailyPrice() : car.totalPrice()));
            if (sort == Sort.TOTAL_DESC) byTotal = byTotal.reversed();
            items = items.stream().sorted(byTotal.thenComparingLong(car -> Long.parseLong(car.id())))
                    .skip(offset).limit(size).toList();
        } else {
            Map<String, Car> byId = items.stream().collect(Collectors.toMap(Car::id, car -> car));
            items = selected.stream().map(id -> byId.get(id.toString())).filter(Objects::nonNull).toList();
        }
        var counted = items.stream().map(car -> new Car(car.id(), car.brand(), car.model(), car.category(),
                car.seats(), car.dailyPrice(), car.status(), car.currentStoreId(), car.energy(), car.gearbox(),
                car.luggageL(), car.totalPrice(), models.getOrDefault(car.model(), 0), car.imageIds())).toList();
        return ApiResponse.ok(new Page<>(counted, page, size, ids.size()));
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

    @GetMapping("/{id}/calendar/timed")
    public ApiResponse<TimedAvailability> timedCalendar(@PathVariable long id,
            @RequestParam OffsetDateTime startAt, @RequestParam OffsetDateTime endAt,
            @RequestParam(required = false) @Min(1) Long pickupStoreId,
            @RequestParam(required = false) @Min(1) Long returnStoreId) {
        long current = detail(id).data().currentStoreId();
        long pickup = pickupStoreId == null ? current : pickupStoreId;
        long destination = returnStoreId == null ? current : returnStoreId;
        availability.validateTime(startAt, endAt);
        availability.validateBusinessHours(pickup, startAt);
        availability.validateBusinessHours(destination, endAt);
        return ApiResponse.ok(new TimedAvailability(pickup == current && availability.blockedAt(
                List.of(id), startAt.toInstant(), endAt.toInstant(), destination).isEmpty()));
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec query, Long pickup, String category,
            String brand, String model, String energy, String gearbox, Integer minSeats, Integer minLuggage,
            BigDecimal minPrice, BigDecimal maxPrice, Long favoriteOwner) {
        return query.param("pickup", pickup).param("category", category).param("brand", brand).param("model", model)
                .param("energy", energy).param("gearbox", gearbox).param("seats", minSeats)
                .param("luggage", minLuggage).param("min", minPrice).param("max", maxPrice).param("favoriteOwner", favoriteOwner);
    }

    /** 同车型可租数量：先在筛选结果内按车型计数，再扣掉被占用或跨店衔接阻断的车辆。 */
    private Map<String, Integer> modelCounts(Long pickup, String category, String brand, String model, String energy,
            String gearbox, Integer minSeats, Integer minLuggage, BigDecimal minPrice, BigDecimal maxPrice, Long favoriteOwner) {
        return bind(db.sql("SELECT model,COUNT(*) AS total FROM vehicle v WHERE status='LISTED'\n" + FILTERS
                + " GROUP BY model"), pickup, category, brand, model, energy, gearbox, minSeats, minLuggage,
                minPrice, maxPrice, favoriteOwner).query((rs, n) -> Map.entry(rs.getString("model"), rs.getInt("total")))
                .list().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, Integer::sum,
                        HashMap::new));
    }

    private void subtractBusyModels(Map<String, Integer> models, Collection<Long> busy) {
        if (busy.isEmpty()) return;
        db.sql("SELECT model,COUNT(*) AS total FROM vehicle WHERE id IN (:ids) GROUP BY model")
                .param("ids", busy).query((rs, n) -> Map.entry(rs.getString("model"), rs.getInt("total")))
                .list().forEach(entry -> models.merge(entry.getKey(), -entry.getValue(), Integer::sum));
    }

    /** 车辆列表按页批量估价，参数版本与基础保障只读一次。 */
    private List<Car> withTotals(List<Car> cars, LocalDate start, LocalDate end, Long pickup, Long destination) {
        var card = pricing.rateCard();
        long from = pickup == null ? cars.get(0).currentStoreId() : pickup;
        long to = destination == null ? from : destination;
        BigDecimal relocation = pickup == null ? new BigDecimal("0.00") : pricing.fee(from, to);
        return cars.stream().map(car -> {
            var vehicle = new BookingPricing.Vehicle(Long.parseLong(car.id()), "", car.brand(), car.model(),
                    new BigDecimal(car.dailyPrice()), "LISTED");
            String total = pricing.estimate(vehicle, start, end, from, to, relocation, card);
            return new Car(car.id(), car.brand(), car.model(), car.category(), car.seats(), car.dailyPrice(),
                    car.status(), car.currentStoreId(), car.energy(), car.gearbox(), car.luggageL(), total,
                    car.sameModelCount(), car.imageIds());
        }).toList();
    }

    /** 时分行程按页批量估价：与确认页使用同一分段算法与当前计价版本，基础保障口径与自然日列表一致。 */
    private List<Car> withTotalsAt(List<Car> cars, OffsetDateTime startAt, OffsetDateTime endAt,
                                    Long pickup, Long destination) {
        var card = pricing.rateCard();
        Map<Long, BigDecimal> fees = new HashMap<>();
        return cars.stream().map(car -> {
            long from = pickup == null ? car.currentStoreId() : pickup;
            long to = destination == null ? from : destination;
            BigDecimal relocation = fees.computeIfAbsent(from, store -> pricing.fee(store, to));
            var vehicle = new BookingPricing.Vehicle(Long.parseLong(car.id()), "", car.brand(), car.model(),
                    new BigDecimal(car.dailyPrice()), "LISTED");
            String total = pricing.estimateAt(vehicle, startAt, endAt, from, to, relocation, card);
            return new Car(car.id(), car.brand(), car.model(), car.category(), car.seats(), car.dailyPrice(),
                    car.status(), car.currentStoreId(), car.energy(), car.gearbox(), car.luggageL(), total,
                    car.sameModelCount(), car.imageIds());
        }).toList();
    }
}
