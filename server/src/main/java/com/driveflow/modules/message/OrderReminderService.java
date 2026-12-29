package com.driveflow.modules.message;

import com.driveflow.modules.trace.OrderEvents;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * C2 到期提醒：在租订单距约定归还不足 24 小时发一次到期提醒，超过约定时刻发一次逾期提醒。
 * 幂等键为（订单、order_version、提醒类型），续租/改单生效后 order_version 递增即可按新截止重新提醒。
 */
@Service
public class OrderReminderService {
    static final Duration DUE_SOON_WINDOW = Duration.ofHours(24);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DUE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final JdbcClient db;
    private final OrderEvents events;
    private final OrderNotifications messages;
    private final Clock clock;

    public OrderReminderService(JdbcClient db, OrderEvents events, OrderNotifications messages, Clock clock) {
        this.db = db;
        this.events = events;
        this.messages = messages;
        this.clock = clock;
    }

    private record ReminderRow(long userId, String orderNo, String status, int orderVersion,
                               Instant endAt, LocalDate endDate) {}

    /** 单个订单独立事务；重复调用由 order_reminder 唯一键去重，不改订单主状态。 */
    @Transactional
    public void remindDue(long orderId) {
        ReminderRow row = db.sql("""
                SELECT user_id,order_no,status,order_version,end_at,end_date
                  FROM rental_order WHERE id=? FOR UPDATE
                """).param(orderId).query((rs, n) -> {
            Timestamp endAt = rs.getTimestamp("end_at");
            return new ReminderRow(rs.getLong("user_id"), rs.getString("order_no"), rs.getString("status"),
                    rs.getInt("order_version"), endAt == null ? null : endAt.toInstant(),
                    rs.getObject("end_date", LocalDate.class));
        }).optional().orElse(null);
        if (row == null || !"RENTING".equals(row.status())) return;
        Instant now = clock.instant();
        Instant due = row.endAt() != null ? row.endAt()
                : row.endDate().plusDays(1).atStartOfDay(ZONE).toInstant();
        String kind;
        if (!now.isBefore(due)) kind = "OVERDUE";
        else if (Duration.between(now, due).compareTo(DUE_SOON_WINDOW) <= 0) kind = "DUE_SOON";
        else return;
        int claimed = db.sql("""
                INSERT IGNORE INTO order_reminder(order_id,order_version,kind) VALUES (?,?,?)
                """).params(orderId, row.orderVersion(), kind).update();
        if (claimed == 0) return;
        String when = DUE_FORMAT.format(due.atZone(ZONE));
        String action;
        String content;
        if ("OVERDUE".equals(kind)) {
            action = "REMINDER_OVERDUE";
            content = "订单 " + row.orderNo() + " 已超过约定归还时间 " + when + "，请尽快还车或联系门店；逾期费用以结算为准。";
        } else {
            action = "REMINDER_DUE_SOON";
            content = "订单 " + row.orderNo() + " 将于 " + when + " 到期归还，请按时还车；如需延期，请在订单详情提交续租申请。";
        }
        long event = events.append(orderId, action, row.status(), row.status(), null, "SYSTEM", null,
                "{\"orderVersion\":" + row.orderVersion() + ",\"kind\":\"" + kind + "\"}");
        db.sql("""
                UPDATE order_reminder SET event_id=? WHERE order_id=? AND order_version=? AND kind=?
                """).params(event, orderId, row.orderVersion(), kind).update();
        messages.write(row.userId(), event, content);
    }
}
