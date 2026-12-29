package com.driveflow.modules.service;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.OrderData.Order;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.order.OrderStatus;
import com.driveflow.modules.user.entity.Account.UserView;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.springframework.http.HttpStatus.CONFLICT;

/** C2 行程与工单只读入口：在租可提交新工单，RETURNED/SETTLED 后本人仍可回查既有工单进度。 */
@RestController
@RequestMapping("/api/v1")
public class TripController {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final OrderService orders;
    private final JdbcClient db;
    private final Clock clock;
    private final ServiceRequestService services;

    public TripController(OrderService orders, JdbcClient db, Clock clock, ServiceRequestService services) {
        this.orders = orders;
        this.db = db;
        this.clock = clock;
        this.services = services;
    }

    public record StoreContact(long id, String name, String phone) {}
    public record Trip(Order order, Instant serverTime, Instant returnAt, long remainingSeconds,
                       long overdueSeconds, String estimatedAmount, StoreContact returnStore,
                       List<ServiceRequestService.View> serviceRequests, String timeModel) {}

    @GetMapping("/orders/{id}/trip")
    public ApiResponse<Trip> trip(@AuthenticationPrincipal UserView actor, @PathVariable long id) {
        Order order = orders.detail(id, actor, false);
        if (order.status() != OrderStatus.RENTING && order.status() != OrderStatus.RETURNED
                && order.status() != OrderStatus.SETTLED) {
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        }
        Instant now = clock.instant();
        LocalDate dueDate = order.endDate();
        // A1 时分单以约定归还时刻为截止；旧自然日单沿用约定归还日次日北京零点。
        Instant due = order.endAt() != null ? order.endAt().toInstant()
                : dueDate.plusDays(1).atStartOfDay(ZONE).toInstant();
        long remaining = due.isAfter(now) ? Duration.between(now, due).toSeconds() : 0;
        long overdue = now.isAfter(due) ? Duration.between(due, now).toSeconds() : 0;
        StoreContact store = db.sql("SELECT id,name,phone FROM store WHERE id=?")
                .param(order.returnStoreId()).query((rs, n) -> new StoreContact(rs.getLong("id"),
                        rs.getString("name"), rs.getString("phone"))).single();
        return ApiResponse.ok(new Trip(order, now, due, remaining, overdue, order.total(), store,
                services.forOrder(actor, id), order.endAt() != null ? "AGREED_TIME" : "LEGACY_DATE_END"));
    }
}
