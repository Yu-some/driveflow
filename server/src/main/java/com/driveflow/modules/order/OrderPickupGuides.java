package com.driveflow.modules.order;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.OrderData.Row;
import com.driveflow.modules.user.entity.Account.UserView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * 订单级取车指引：取车店或总部在交车前填写具体车位与操作说明，司机付款后本人可读。
 * 通用门店指引仍在 store.directions，本表只存该订单的具体车位。
 */
@RestController
@RequestMapping("/api/v1")
public class OrderPickupGuides {
    public record GuideInput(@NotBlank @Size(max = 120) String pickupSpot,
                             @Size(max = 500) String pickupInstructions) {}
    public record GuideView(long orderId, String pickupSpot, String pickupInstructions, Instant updatedAt) {}

    private final JdbcClient db;
    private final OrderService orders;

    public OrderPickupGuides(JdbcClient db, OrderService orders) {
        this.db = db;
        this.orders = orders;
    }

    private GuideView load(long orderId) {
        return db.sql("""
                SELECT order_id,pickup_spot,pickup_instructions,updated_at
                  FROM order_pickup_guide WHERE order_id=?
                """).param(orderId).query((rs, n) -> new GuideView(rs.getLong("order_id"),
                rs.getString("pickup_spot"), rs.getString("pickup_instructions"),
                rs.getTimestamp("updated_at").toInstant())).optional().orElse(null);
    }

    private boolean ownerCanView(long orderId, Row row) {
        if (row.status() != OrderStatus.APPROVED && row.status() != OrderStatus.RENTING
                && row.status() != OrderStatus.RETURNED && row.status() != OrderStatus.SETTLED) return false;
        boolean hasPayments = db.sql("SELECT EXISTS(SELECT 1 FROM payment_entry WHERE order_id=?)")
                .param(orderId).query(Boolean.class).single();
        if (!hasPayments) return true;
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM payment_entry WHERE order_id=? AND kind='PAY' AND status='SUCCESS')
                """).param(orderId).query(Boolean.class).single();
    }

    @GetMapping("/orders/{id}/pickup-instructions")
    public ApiResponse<GuideView> guide(@AuthenticationPrincipal UserView actor, @PathVariable long id) {
        boolean admin = "ADMIN".equals(actor.role());
        Row row = orders.requireVisible(id, actor, admin);
        if (admin) actor.requireStore(row.pickupStoreId());
        else if (!ownerCanView(id, row))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "PICKUP_GUIDE_LOCKED");
        GuideView guide = load(id);
        if (guide == null) throw new ResponseStatusException(NOT_FOUND, "PICKUP_GUIDE_NOT_FOUND");
        return ApiResponse.ok(guide);
    }

    @PatchMapping("/admin/orders/{id}/pickup-instructions")
    @Transactional
    public ApiResponse<GuideView> update(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                         @Valid @RequestBody GuideInput input) {
        if (actor == null || !"ADMIN".equals(actor.role()))
            throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        orders.requireVisible(id, actor, true);
        Row row = orders.lock(id);
        actor.requireStore(row.pickupStoreId());
        if (row.status() != OrderStatus.PENDING && row.status() != OrderStatus.APPROVED)
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        String spot = input.pickupSpot() == null ? "" : input.pickupSpot().strip();
        if (spot.isEmpty() || spot.length() > 120)
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_PICKUP_GUIDE");
        String instructions = input.pickupInstructions() == null || input.pickupInstructions().isBlank()
                ? null : input.pickupInstructions().strip();
        if (instructions != null && instructions.length() > 500)
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_PICKUP_GUIDE");
        db.sql("""
                INSERT INTO order_pickup_guide(order_id,pickup_spot,pickup_instructions,updated_by,updated_at)
                VALUES (?,?,?,?,CURRENT_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE pickup_spot=VALUES(pickup_spot),
                    pickup_instructions=VALUES(pickup_instructions),updated_by=VALUES(updated_by),
                    updated_at=CURRENT_TIMESTAMP(3)
                """).params(id, spot, instructions, Long.parseLong(actor.id())).update();
        return ApiResponse.ok(load(id));
    }
}
