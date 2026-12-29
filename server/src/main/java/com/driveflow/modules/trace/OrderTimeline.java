package com.driveflow.modules.trace;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.user.entity.Account.UserView;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class OrderTimeline {
    private final OrderService orders;
    private final JdbcClient db;

    public OrderTimeline(OrderService orders, JdbcClient db) {
        this.orders = orders;
        this.db = db;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Event(int seq, String action, String beforeStatus, String afterStatus, String actorRole,
                        String actorLabel, Instant createdAt, String reason) {}

    @GetMapping({"/orders/{id}/events", "/{admin:admin}/orders/{id}/events"})
    public ApiResponse<List<Event>> events(@PathVariable long id, @AuthenticationPrincipal UserView actor,
                                          @PathVariable(required = false) String admin) {
        orders.requireVisible(id, actor, admin != null);
        return ApiResponse.ok(db.sql("""
                SELECT e.*,u.nickname FROM order_event e LEFT JOIN user_account u ON e.actor_id=u.id
                WHERE order_id=? ORDER BY seq
                """).param(id).query((rs, n) -> {
            String role = rs.getString("actor_role");
            String label = switch (role) {
                case "SYSTEM" -> "系统";
                case "ADMIN" -> admin == null ? "门店管理员" : rs.getString("nickname");
                default -> admin == null ? "本人" : rs.getString("nickname");
            };
            String after = rs.getString("after_status");
            String action = rs.getString("action");
            boolean visible = "RETURN_REJECT".equals(action) || "RETURN_EXPIRE".equals(action)
                    || "SELF_RETURN_REJECT".equals(action) || "CHANGE_REJECT".equals(action)
                    || "EXTEND_REJECT".equals(action) || "SELF_RETURN_APPROVE".equals(action)
                    || admin != null || "REJECTED".equals(after) || "CANCELLED".equals(after);
            return new Event(rs.getInt("seq"), rs.getString("action"), rs.getString("before_status"), after,
                    role, label, rs.getTimestamp("created_at").toInstant(), visible ? rs.getString("reason") : null);
        }).list());
    }
}
