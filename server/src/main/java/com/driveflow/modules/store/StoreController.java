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
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.*;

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
                           @NotNull List<@NotNull @Min(0) @Max(100) Integer> capacities) {}
    public record Fees(@NotNull @DecimalMin("0") @Digits(integer=8,fraction=2) BigDecimal localFee,
                       @NotNull @DecimalMin("0") @Digits(integer=8,fraction=2) BigDecimal remoteFee) {}
    public record Assignment(@Positive long userId, @JsonProperty(required = true) @Positive Long storeId) {}
    public record Move(long vehicleId, long toStoreId) {}
    public record Decision(@NotNull Boolean approve) {}

    @GetMapping("/stores")
    public ApiResponse<?> stores() {
        return ApiResponse.ok(db.sql("""
                SELECT s.*,GROUP_CONCAT(t.capacity ORDER BY t.start_hour) AS limits_csv
                FROM store s JOIN store_time_slot t ON t.store_id=s.id
                AND t.start_hour>=s.open_hour AND t.start_hour<s.close_hour GROUP BY s.id ORDER BY s.id
                """).query((r,n) -> new Location(r.getLong("id"), r.getString("city"), r.getString("name"),
                r.getString("address"), r.getString("phone"), r.getInt("open_hour"), r.getInt("close_hour"),
                Arrays.stream(r.getString("limits_csv").split(",")).map(Integer::valueOf).toList())).list());
    }

    @PostMapping("/admin/stores")
    public ApiResponse<?> save(@Valid @RequestBody Location input) {
        var time = availability.localTime();
        if (input.openHour() >= input.closeHour() || input.capacities().size() != input.closeHour()-input.openHour())
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_HOURS");
        Long id = input.id();
        if (id == null) {
            db.sql("INSERT INTO store(city,name,address,phone,open_hour,close_hour) VALUES(?,?,?,?,?,?)")
                    .params(input.city(), input.name(), input.address(), input.phone(), input.openHour(), input.closeHour()).update();
            id = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        } else {
            var city = db.sql("SELECT city FROM store WHERE id=? FOR UPDATE").param(id).query(String.class)
                    .optional().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "INVALID_STORE"));
            if (!city.equals(input.city())) throw new ResponseStatusException(BAD_REQUEST, "INVALID_STORE");
            db.sql("UPDATE store SET name=?,address=?,phone=?,open_hour=?,close_hour=? WHERE id=?")
                    .params(input.name(), input.address(), input.phone(), input.openHour(), input.closeHour(), id).update();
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
    public ApiResponse<?> network(@AuthenticationPrincipal UserView actor) {
        var time = availability.localTime();
        var day = time.toLocalDate();
        var branches = db.sql("""
                SELECT s.id,s.name,s.city,
                    (SELECT COUNT(*) FROM vehicle WHERE current_store_id=s.id AND status='LISTED') AS fleet,
                    (SELECT COUNT(*) FROM vehicle v WHERE v.current_store_id=s.id AND v.status='LISTED'
                      AND EXISTS(SELECT 1 FROM rental_order o WHERE o.vehicle_id=v.id AND o.status='RENTING')) AS renting,
                    (SELECT COUNT(*) FROM vehicle v WHERE v.current_store_id=s.id AND v.status='LISTED'
                      AND NOT EXISTS(SELECT 1 FROM rental_order o WHERE o.vehicle_id=v.id AND (o.status='RENTING'
                         OR (o.status IN ('APPROVED','PENDING') AND o.start_date=:day)))) AS free,
                    (SELECT COUNT(*) FROM rental_order WHERE pickup_store_id=s.id AND start_date=:day AND status='APPROVED') AS pickups,
                    (SELECT COUNT(*) FROM rental_order WHERE return_store_id=s.id AND end_date=:day AND status='RENTING') AS due,
                    (SELECT COUNT(*) FROM handover WHERE store_id=s.id AND kind='IN') AS returned,
                    (SELECT COUNT(*) FROM vehicle_transfer WHERE to_store_id=s.id AND order_id IS NOT NULL) AS crossReturns,
                    (SELECT COALESCE(SUM(paid_amount),0) FROM settlement p JOIN rental_order o ON p.order_id=o.id
                     WHERE o.return_store_id=s.id) AS revenue
                FROM store s WHERE :branch IS NULL OR s.id=:branch ORDER BY revenue DESC,s.id
                """).param("branch", actor.storeId()).param("day", day).query().listOfRows();
        var slots = db.sql("""
                SELECT store_id AS storeId,start_hour AS hour,COUNT(*) AS amount FROM return_appointment
                WHERE appointment_date=:day AND start_hour>=:hour AND active_order IS NOT NULL
                  AND (:branch IS NULL OR store_id=:branch)
                GROUP BY store_id,start_hour ORDER BY start_hour
                """).param("day", day).param("hour", time.getHour()).param("branch", actor.storeId()).query().listOfRows();
        var flows = db.sql("""
                SELECT from_store_id AS fromId,to_store_id AS toId,COUNT(*) AS amount FROM vehicle_transfer
                WHERE status='COMPLETED' AND (:branch IS NULL OR :branch IN (from_store_id,to_store_id))
                GROUP BY from_store_id,to_store_id ORDER BY amount DESC
                """).param("branch", actor.storeId()).query().listOfRows();
        return ApiResponse.ok(Map.of("branches", branches, "slots", slots, "flows", flows));
    }

    @GetMapping("/admin/transfers")
    public ApiResponse<?> transfers(@AuthenticationPrincipal UserView actor) {
        return ApiResponse.ok(db.sql("""
                SELECT t.id,t.from_store_id AS fromId,t.to_store_id AS toId,t.order_id AS orderId,
                    t.status,v.plate_no AS plateNo,t.created_at AS createdAt
                FROM vehicle_transfer t JOIN vehicle v ON v.id=t.vehicle_id
                WHERE :branch IS NULL OR :branch IN (from_store_id,to_store_id)
                ORDER BY t.status='PENDING' DESC,t.id DESC
                """).param("branch", actor.storeId()).query().listOfRows());
    }

    @PostMapping("/admin/transfers")
    public ApiResponse<?> submit(@AuthenticationPrincipal UserView actor, @RequestBody Move input) {
        checkStore(input.toStoreId());
        var vehicle = pricing.lockVehicle(input.vehicleId());
        long from = pricing.location(vehicle.id());
        actor.requireStore(from);
        if (from == input.toStoreId() || availability.hasActiveOrders(vehicle.id())
                || db.sql("SELECT COUNT(*) FROM vehicle_transfer WHERE vehicle_id=? AND status='PENDING'")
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
        record Route(long vehicleId, long fromStoreId, long toStoreId) {}
        // 先取车辆（不加锁），再按「车辆 → 调拨单」的顺序加锁，与还车流程的写库顺序一致，避免交叉等待。
        long vehicleId = db.sql("SELECT vehicle_id FROM vehicle_transfer WHERE id=? AND status='PENDING'")
                .param(id).query(Long.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "INVALID_STATE"));
        pricing.lockVehicle(vehicleId);
        var move = db.sql("""
                SELECT vehicle_id,from_store_id,to_store_id FROM vehicle_transfer
                WHERE id=? AND status='PENDING' FOR UPDATE
                """).param(id).query(Route.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "INVALID_STATE"));
        if (decision.approve()) {
            if (pricing.location(move.vehicleId()) != move.fromStoreId() || availability.hasActiveOrders(move.vehicleId()))
                throw new ResponseStatusException(CONFLICT, "TRANSFER_CONFLICT");
            lifecycle.relocate(move.vehicleId(), move.toStoreId());
        }
        db.sql("UPDATE vehicle_transfer SET reviewer_id=?,status=?,moved_at=IF(?,NOW(3),NULL) WHERE id=?")
                .params(Long.valueOf(actor.id()), decision.approve() ? "COMPLETED" : "REJECTED", decision.approve(), id).update();
        return ApiResponse.ok(id);
    }
}
