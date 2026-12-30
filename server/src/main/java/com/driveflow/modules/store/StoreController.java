package com.driveflow.modules.store;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.Availability;
import com.driveflow.modules.user.service.AdminAuditService;
import com.driveflow.modules.pricing.BookingPricing;
import com.driveflow.modules.vehicle.VehicleLifecycle;
import com.driveflow.modules.user.entity.Account.UserView;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/v1")
@Transactional(isolation = Isolation.READ_COMMITTED)
public class StoreController {
    private final JdbcClient db;
    private final AdminAuditService audit;
    private final BookingPricing pricing;
    private final Availability availability;
    private final VehicleLifecycle lifecycle;
    private final Map<LocalDateTime, CompletableFuture<ApiResponse<?>>> headquartersReads = new ConcurrentHashMap<>();

    public StoreController(JdbcClient db, BookingPricing pricing, Availability availability, AdminAuditService audit,
                           VehicleLifecycle lifecycle) {
        this.audit = audit;
        this.db = db;
        this.pricing = pricing;
        this.availability = availability;
        this.lifecycle = lifecycle;
    }

    public record Location(Long id, @NotBlank @Size(max=40) String city, @NotBlank @Size(max=80) String name,
                           @NotBlank @Size(max=160) String address, @NotBlank @Size(max=24) String phone,
                           @Min(0) int openHour, @Max(24) int closeHour,
                           @NotNull List<@NotNull @Min(0) @Max(100) Integer> capacities,
                           @DecimalMin("-90.0") @DecimalMax("90.0") @Digits(integer = 3, fraction = 6) BigDecimal latitude,
                           @DecimalMin("-180.0") @DecimalMax("180.0") @Digits(integer = 3, fraction = 6) BigDecimal longitude,
                           @Pattern(regexp = "CITY|AIRPORT|RAILWAY") String category,
                           Boolean selfPickup, Boolean selfReturn, @Size(max = 500) String directions) {}
    private record StoreFlags(String city, String category, boolean selfPickup, boolean selfReturn) {}
    public record Fees(@NotNull @DecimalMin("0") @Digits(integer=8,fraction=2) BigDecimal localFee,
                       @NotNull @DecimalMin("0") @Digits(integer=8,fraction=2) BigDecimal remoteFee) {}
    public record Assignment(@Positive long userId, @JsonProperty(required = true) @Positive Long storeId) {}
    public record Move(long vehicleId, long toStoreId) {}
    public record Decision(@NotNull Boolean approve) {}
    public record StoreAvailability(long storeId, int availableCars) {}

    @GetMapping("/stores")
    public ApiResponse<?> stores() {
        return ApiResponse.ok(db.sql("""
                SELECT s.*,GROUP_CONCAT(t.capacity ORDER BY t.start_hour) AS limits_csv
                FROM store s JOIN store_time_slot t ON t.store_id=s.id
                AND t.start_hour>=s.open_hour AND t.start_hour<s.close_hour GROUP BY s.id ORDER BY s.id
                """).query((r,n) -> new Location(r.getLong("id"), r.getString("city"), r.getString("name"),
                r.getString("address"), r.getString("phone"), r.getInt("open_hour"), r.getInt("close_hour"),
                Arrays.stream(r.getString("limits_csv").split(",")).map(Integer::valueOf).toList(),
                r.getBigDecimal("latitude"), r.getBigDecimal("longitude"), r.getString("category"),
                r.getBoolean("self_pickup"), r.getBoolean("self_return"), r.getString("directions"))).list());
    }

    /**
     * 地图/列表选店使用的门店当前可用车数：上架且当前在店、且不被已有时分/自然日订单占用的车辆数。
     * 与 A 的 Availability 共用占用、整备、逾期和异地尾单判断；只返回数量，不泄露车牌或订单信息。
     */
    @GetMapping("/stores/availability")
    public ApiResponse<List<StoreAvailability>> storeAvailability(
            @RequestParam(required = false) OffsetDateTime startAt,
            @RequestParam(required = false) OffsetDateTime endAt,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate,
            @RequestParam(required = false) Long returnStoreId) {
        boolean timed = startAt != null || endAt != null;
        if (timed && (startAt == null || endAt == null || startDate != null || endDate != null)) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_TIME_RANGE");
        }
        if (!timed && (startDate == null || endDate == null)) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_DATES");
        }
        if (timed) availability.validateTime(startAt, endAt);
        else availability.validate(startDate, endDate);
        List<Long> storeIds = db.sql("SELECT id FROM store ORDER BY id").query(Long.class).list();
        List<long[]> vehicles = db.sql("SELECT id,current_store_id FROM vehicle WHERE status='LISTED' ORDER BY id")
                .query((rs, n) -> new long[]{rs.getLong(1), rs.getLong(2)}).list();
        List<Long> ids = vehicles.stream().map(row -> row[0]).toList();
        Set<Long> blocked = timed
                ? availability.blockedAt(ids, startAt.toInstant(), endAt.toInstant(), returnStoreId)
                : availability.blocked(ids, startDate, endDate, returnStoreId);
        Map<Long, Long> counts = vehicles.stream().filter(row -> !blocked.contains(row[0]))
                .collect(Collectors.groupingBy(row -> row[1], Collectors.counting()));
        return ApiResponse.ok(storeIds.stream()
                .map(id -> new StoreAvailability(id, counts.getOrDefault(id, 0L).intValue())).toList());
    }

    @PostMapping("/admin/stores")
    public ApiResponse<?> save(@Valid @RequestBody Location input) {
        var time = availability.localTime();
        if (input.openHour() >= input.closeHour() || input.capacities().size() != input.closeHour()-input.openHour())
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_HOURS");
        if ((input.latitude() == null) != (input.longitude() == null))
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_STORE_LOCATION");
        String directions = input.directions() == null || input.directions().isBlank() ? null : input.directions().trim();
        Long id = input.id();
        if (id == null) {
            String category = input.category() == null ? "CITY" : input.category();
            db.sql("""
                    INSERT INTO store(city,name,address,phone,open_hour,close_hour,latitude,longitude,category,
                      self_pickup,self_return,directions)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                    """).params(input.city(), input.name(), input.address(), input.phone(), input.openHour(),
                    input.closeHour(), input.latitude(), input.longitude(), category, Boolean.TRUE.equals(input.selfPickup()),
                    Boolean.TRUE.equals(input.selfReturn()), directions).update();
            id = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        } else {
            var current = db.sql("SELECT city,category,self_pickup,self_return FROM store WHERE id=? FOR UPDATE").param(id)
                    .query((r,n) -> new StoreFlags(r.getString("city"), r.getString("category"),
                            r.getBoolean("self_pickup"), r.getBoolean("self_return")))
                    .optional().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "INVALID_STORE"));
            if (!current.city().equals(input.city())) throw new ResponseStatusException(BAD_REQUEST, "INVALID_STORE");
            String category = input.category() == null ? current.category() : input.category();
            boolean selfPickup = input.selfPickup() == null ? current.selfPickup() : input.selfPickup();
            boolean selfReturn = input.selfReturn() == null ? current.selfReturn() : input.selfReturn();
            db.sql("""
                    UPDATE store SET name=?,address=?,phone=?,open_hour=?,close_hour=?,latitude=?,longitude=?,
                      category=?,self_pickup=?,self_return=?,directions=? WHERE id=?
                    """).params(input.name(), input.address(), input.phone(), input.openHour(), input.closeHour(),
                    input.latitude(), input.longitude(), category, selfPickup, selfReturn, directions, id).update();
        }
        for (int h = input.openHour(); h < input.closeHour(); h++) {
            int capacity = input.capacities().get(h-input.openHour());
            db.sql("""
                    INSERT INTO store_time_slot(store_id,start_hour,capacity) VALUES(?,?,?)
                    ON DUPLICATE KEY UPDATE capacity=?
                    """).params(id, h, capacity, capacity).update();
        }
        if (!db.sql("""
                SELECT a.start_hour FROM return_appointment a JOIN store_time_slot t
                ON t.store_id=a.store_id AND t.start_hour=a.start_hour
                WHERE a.store_id=? AND a.active_order IS NOT NULL
                  AND (a.appointment_date>? OR (a.appointment_date=? AND a.start_hour>=?))
                GROUP BY a.appointment_date,a.start_hour,t.capacity
                HAVING a.start_hour<? OR a.start_hour>=? OR COUNT(*)>t.capacity
                """).params(id, time.toLocalDate(), time.toLocalDate(), time.getHour(),
                    input.openHour(), input.closeHour()).query(Integer.class).list().isEmpty())
            throw new ResponseStatusException(CONFLICT, "ACTIVE_SLOTS");
        return ApiResponse.ok(id);
    }

    @GetMapping("/admin/store-fees")
    public ApiResponse<?> fees() { return ApiResponse.ok(pricing.fees()); }

    @PostMapping("/admin/store-fees")
    public ApiResponse<?> saveFees(@Valid @RequestBody Fees fees) {
        db.sql("INSERT INTO relocation_fee_rule(local_fee,remote_fee) VALUES(?,?)")
                .params(fees.localFee(), fees.remoteFee()).update();
        return ApiResponse.ok(fees);
    }

    private void checkStore(long id) {
        if (db.sql("SELECT id FROM store WHERE id=?").param(id).query(Long.class).optional().isEmpty())
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_STORE");
    }

    private static void requireHeadquarters(UserView actor) {
        if (actor == null || !"ADMIN".equals(actor.role()) || actor.storeId() != null) {
            throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        }
    }

    // 总部仅能为普通用户或既有门店管理员分配范围。解绑恢复普通用户，禁止通过此入口产生总部账号。
    @PostMapping("/admin/store-managers")
    public ApiResponse<?> assign(@AuthenticationPrincipal UserView actor, @Valid @RequestBody Assignment input) {
        requireHeadquarters(actor);
        if (input.storeId() != null) checkStore(input.storeId());
        if (db.sql("""
                UPDATE user_account SET role=?,store_id=?,token_version=token_version+1
                WHERE id=? AND (role='USER' OR store_id IS NOT NULL)
                """).params(input.storeId() == null ? "USER" : "ADMIN", input.storeId(), input.userId()).update() != 1)
            throw new ResponseStatusException(CONFLICT, "INVALID_ACCOUNT");
        audit.record(Long.parseLong(actor.id()), "STORE_MANAGER", "USER", input.userId(), input);
        return ApiResponse.ok(input);
    }

    @GetMapping("/admin/network")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ApiResponse<?> network(@AuthenticationPrincipal UserView actor) {
        var time = availability.localTime();
        if (actor.storeId() != null) return readNetwork(actor.storeId(), time);

        // Overlapping HQ requests for the same reporting hour share one database read.
        // No request holds a database connection while waiting for that read.
        var hour = time.truncatedTo(ChronoUnit.HOURS);
        var current = new CompletableFuture<ApiResponse<?>>();
        var pending = headquartersReads.putIfAbsent(hour, current);
        if (pending != null) return pending.join();
        try {
            var result = readNetwork(null, time);
            headquartersReads.remove(hour, current);
            current.complete(result);
            return result;
        } catch (RuntimeException | Error failure) {
            headquartersReads.remove(hour, current);
            current.completeExceptionally(failure);
            throw failure;
        }
    }

    private ApiResponse<?> readNetwork(Long branch, LocalDateTime time) {
        var day = time.toLocalDate();
        var branches = db.sql("""
                WITH live AS (
                    SELECT vehicle_id,MAX(status='RENTING') AS renting FROM rental_order
                    WHERE status='RENTING' OR (status IN ('APPROVED','PENDING') AND start_date=:day)
                    GROUP BY vehicle_id
                ), fleet AS (
                    SELECT v.current_store_id AS store_id,COUNT(*) AS total,
                        SUM(COALESCE(l.renting,0)) AS renting,SUM(l.vehicle_id IS NULL) AS free
                    FROM vehicle v LEFT JOIN live l ON l.vehicle_id=v.id
                    WHERE v.status='LISTED' AND (:branch IS NULL OR v.current_store_id=:branch)
                    GROUP BY v.current_store_id
                ), pickups AS (
                    SELECT pickup_store_id AS store_id,COUNT(*) AS total FROM rental_order
                    WHERE start_date=:day AND status='APPROVED' AND (:branch IS NULL OR pickup_store_id=:branch)
                    GROUP BY pickup_store_id
                ), due AS (
                    SELECT return_store_id AS store_id,COUNT(*) AS total FROM rental_order
                    WHERE end_date=:day AND status='RENTING' AND (:branch IS NULL OR return_store_id=:branch)
                    GROUP BY return_store_id
                ), returned AS (
                    SELECT store_id,COUNT(*) AS total FROM handover
                    WHERE kind='IN' AND (:branch IS NULL OR store_id=:branch) GROUP BY store_id
                ), cross_returns AS (
                    SELECT to_store_id AS store_id,COUNT(*) AS total FROM vehicle_transfer
                    WHERE order_id IS NOT NULL AND (:branch IS NULL OR to_store_id=:branch) GROUP BY to_store_id
                ), revenue AS (
                    SELECT o.return_store_id AS store_id,SUM(p.paid_amount) AS total
                    FROM settlement p JOIN rental_order o ON p.order_id=o.id
                    WHERE :branch IS NULL OR o.return_store_id=:branch GROUP BY o.return_store_id
                )
                SELECT s.id,s.name,s.city,COALESCE(f.total,0) AS fleet,COALESCE(f.renting,0) AS renting,
                    COALESCE(f.free,0) AS free,COALESCE(p.total,0) AS pickups,COALESCE(d.total,0) AS due,
                    COALESCE(r.total,0) AS returned,COALESCE(c.total,0) AS crossReturns,COALESCE(y.total,0) AS revenue
                FROM store s LEFT JOIN fleet f ON f.store_id=s.id LEFT JOIN pickups p ON p.store_id=s.id
                    LEFT JOIN due d ON d.store_id=s.id LEFT JOIN returned r ON r.store_id=s.id
                    LEFT JOIN cross_returns c ON c.store_id=s.id LEFT JOIN revenue y ON y.store_id=s.id
                WHERE :branch IS NULL OR s.id=:branch ORDER BY revenue DESC,s.id
                """).param("branch", branch).param("day", day).query().listOfRows();
        var slots = db.sql("""
                SELECT store_id AS storeId,start_hour AS hour,COUNT(*) AS amount FROM return_appointment
                WHERE appointment_date=:day AND start_hour>=:hour AND active_order IS NOT NULL
                  AND (:branch IS NULL OR store_id=:branch)
                GROUP BY store_id,start_hour ORDER BY start_hour
                """).param("day", day).param("hour", time.getHour()).param("branch", branch).query().listOfRows();
        var flows = db.sql("""
                SELECT from_store_id AS fromId,to_store_id AS toId,COUNT(*) AS amount FROM vehicle_transfer
                WHERE status='COMPLETED' AND (:branch IS NULL OR :branch IN (from_store_id,to_store_id))
                GROUP BY from_store_id,to_store_id ORDER BY amount DESC
                """).param("branch", branch).query().listOfRows();
        return ApiResponse.ok(Map.of("branches", branches, "slots", slots, "flows", flows));
    }

    @GetMapping("/admin/transfers")
    public ApiResponse<?> transfers(@AuthenticationPrincipal UserView actor) {
        return ApiResponse.ok(db.sql("""
                SELECT t.id,t.from_store_id AS fromId,t.to_store_id AS toId,t.order_id AS orderId,
                    t.status,v.plate_no AS plateNo,t.created_at AS createdAt
                FROM vehicle_transfer t JOIN vehicle v ON v.id=t.vehicle_id
                WHERE t.request_id IS NULL
                  AND (:branch IS NULL OR :branch IN (t.from_store_id,t.to_store_id))
                ORDER BY t.status='PENDING' DESC,t.id DESC
                """).param("branch", actor.storeId()).query().listOfRows());
    }

    @PostMapping("/admin/transfers")
    public ApiResponse<?> submit(@AuthenticationPrincipal UserView actor, @RequestBody Move input) {
        checkStore(input.toStoreId());
        var vehicle = pricing.lockVehicle(input.vehicleId());
        long from = pricing.location(vehicle.id());
        actor.requireStore(from);
        if (from == input.toStoreId() || !"LISTED".equals(vehicle.status()) || availability.hasActiveOrders(vehicle.id())
                || db.sql("SELECT COUNT(*) FROM vehicle_transfer WHERE vehicle_id=? AND status IN ('PENDING','MATCHED','DISPATCHED')")
                .param(vehicle.id()).query(Integer.class).single() > 0)
            throw new ResponseStatusException(CONFLICT, "TRANSFER_CONFLICT");
        db.sql("""
                INSERT INTO vehicle_transfer(vehicle_id,from_store_id,to_store_id,operator_id,status)
                VALUES(?,?,?,?,'PENDING')
                """).params(vehicle.id(), from, input.toStoreId(), Long.valueOf(actor.id())).update();
        return ApiResponse.ok("PENDING");
    }

    @PostMapping("/admin/transfers/{id}/decision")
    public ApiResponse<?> review(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                 @Valid @RequestBody Decision decision) {
        requireHeadquarters(actor);
        // 与还车流程保持一致，先锁车辆，再锁待审调拨单。
        long vehicleId = db.sql("SELECT vehicle_id FROM vehicle_transfer WHERE id=? AND status='PENDING'")
                .param(id).query(Long.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "INVALID_STATE"));
        pricing.lockVehicle(vehicleId);
        record Route(long fromStoreId, long toStoreId) {}
        var move = db.sql("""
                SELECT from_store_id,to_store_id FROM vehicle_transfer
                WHERE id=? AND vehicle_id=? AND status='PENDING' FOR UPDATE
                """).params(id, vehicleId).query(Route.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "INVALID_STATE"));
        if (decision.approve()) {
            if (pricing.location(vehicleId) != move.fromStoreId() || availability.hasActiveOrders(vehicleId))
                throw new ResponseStatusException(CONFLICT, "TRANSFER_CONFLICT");
            lifecycle.relocate(vehicleId, move.toStoreId());
        }
        db.sql("UPDATE vehicle_transfer SET reviewer_id=?,status=?,moved_at=IF(?,NOW(3),NULL) WHERE id=?")
                .params(Long.valueOf(actor.id()), decision.approve() ? "COMPLETED" : "REJECTED", decision.approve(), id).update();
        return ApiResponse.ok(id);
    }
}
