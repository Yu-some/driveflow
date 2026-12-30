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
    private final OrderPaymentPort payments;

    public OrderPickupGuides(JdbcClient db, OrderService orders, OrderPaymentPort payments) {
        this.db = db;
        this.orders = orders;
        this.payments = payments;
    }

    private GuideView load(long orderId) {
        return db.sql("""
                SELECT order_id,pickup_spot,pickup_instructions,updated_at
                  FROM order_pickup_guide WHERE order_id=?
                """).param(orderId).query((rs, n) -> new GuideView(rs.getLong("order_id"),
                rs.getString("pickup_spot"), rs.getString("pickup_instructions"),
                rs.getTimestamp("updated_at").toInstant())).optional().orElse(null);
    }

    /** 本人仅待取车且已满足首付/押金条件时可见；取车后取车资格失效，不再返回具体车位。 */
    private boolean ownerCanView(Row row) {
        return row.status() == OrderStatus.APPROVED
                && (payments.paidAndDeposited(row.id())
                || (row.startAt() == null && orders.legacyCashier(row.id())));
    }

    @GetMapping("/orders/{id}/pickup-instructions")
    public ApiResponse<GuideView> guide(@AuthenticationPrincipal UserView actor, @PathVariable long id) {
        boolean admin = "ADMIN".equals(actor.role());
        Row row = orders.requireVisible(id, actor, admin);
        if (admin) {
            actor.requireStore(row.pickupStoreId());
            // 取车店/总部仅在待审核或待取车阶段可维护并读取指引；交车后不再返回。
            if (row.status() != OrderStatus.PENDING && row.status() != OrderStatus.APPROVED)
                throw new ResponseStatusException(FORBIDDEN, "PICKUP_GUIDE_LOCKED");
        } else if (!ownerCanView(row))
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
