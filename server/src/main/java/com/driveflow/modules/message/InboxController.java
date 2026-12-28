package com.driveflow.modules.message;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.OrderData.Page;
import com.driveflow.modules.user.entity.Account.UserView;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.sql.ResultSet;
import java.sql.SQLException;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@RestController
@RequestMapping("/api/v1/messages")
public class InboxController {
    private final JdbcClient db;
    private static final String FROM = """
             FROM notification n JOIN order_event e ON e.id=n.event_id WHERE n.recipient_id=:user
            """;
    private static final String SELECT = "SELECT n.id,e.order_id,n.content,n.created_at,n.read_at " + FROM;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Message(String id, String orderId, String content, Instant createdAt, Instant readAt) {}
    public record Read(@NotNull @AssertTrue Boolean read) {}

    public InboxController(JdbcClient db) {
        this.db = db;
    }

    private Message map(ResultSet rs, int n) throws SQLException {
        var readAt = rs.getTimestamp("read_at");
        return new Message(rs.getString("id"), rs.getString("order_id"), rs.getString("content"),
                rs.getTimestamp("created_at").toInstant(), readAt == null ? null : readAt.toInstant());
    }

    @GetMapping
    public ApiResponse<Page<Message>> list(@AuthenticationPrincipal UserView user,
            @RequestParam(defaultValue = "false") boolean unread,
            @RequestParam(defaultValue = "1") @Min(1) int page, @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        String filter = unread ? " AND n.read_at IS NULL" : "";
        long total = db.sql("SELECT COUNT(*) " + FROM + filter).param("user", user.id()).query(Long.class).single();
        var items = db.sql(SELECT + filter + " ORDER BY n.id DESC LIMIT :size OFFSET :offset")
                .param("user", user.id()).param("size", size).param("offset", (page-1L)*size)
                .query(this::map).list();
        return ApiResponse.ok(new Page<>(items, page, size, total));
    }

    // 仅匹配数字主键，避免与同前缀下的 WebSocket 刷新连接 /messages/stream 争夺路径。
    @PatchMapping("/{id:\\d+}")
    public ApiResponse<Message> read(@AuthenticationPrincipal UserView user, @PathVariable long id,
                                     @Valid @RequestBody Read input) {
        db.sql("UPDATE notification SET read_at=COALESCE(read_at,CURRENT_TIMESTAMP(3)) WHERE id=? AND recipient_id=?")
                .params(id, user.id()).update();
        return ApiResponse.ok(db.sql(SELECT + " AND n.id=:id").param("id", id).param("user", user.id())
                .query(this::map).optional().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "NOT_FOUND")));
    }
}
