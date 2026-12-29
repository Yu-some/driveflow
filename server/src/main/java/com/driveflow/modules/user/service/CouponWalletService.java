package com.driveflow.modules.user.service;

import com.driveflow.modules.pricing.PromotionPricing.CouponRule;
import com.driveflow.modules.user.entity.Account.UserView;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * C5 用户券包：每位 USER 每种 B 的券规则限领一张。券生命周期为
 * AVAILABLE（可占用）→ HELD（订单占用）→ USED（已核销）；取消、拒绝、过期由订单事务调用 release 返还。
 * 金额、门槛、有效期与叠加由 B 的 PromotionPricing 计算；A 在订单事务中消费下面的
 * eligibleCouponCodes / hold / redeem / release，本服务不修改 rental_order。
 */
@Service
public class CouponWalletService {
    public static final String AVAILABLE = "AVAILABLE";
    public static final String HELD = "HELD";
    public static final String USED = "USED";

    private static final String VIEW_SELECT = """
            SELECT uc.id, uc.status, uc.order_id, uc.claimed_at, uc.held_at, uc.used_at,
                   cr.id AS rule_id, cr.code, cr.name, cr.kind, cr.value, cr.min_spend,
                   cr.max_discount, cr.active, cr.valid_from, cr.valid_until
              FROM user_coupon uc JOIN coupon_rule cr ON cr.id=uc.coupon_rule_id
            """;
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");

    private final JdbcClient db;
    private final Clock clock;

    public CouponWalletService(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    public record CouponView(long id, long ruleId, String code, String name, String kind, BigDecimal value,
                             BigDecimal minSpend, BigDecimal maxDiscount, boolean active,
                             LocalDateTime validFrom, LocalDateTime validUntil,
                             String status, String displayStatus, boolean eligibleNow,
                             Long orderId, Instant claimedAt, Instant heldAt, Instant usedAt) {}

    private record HoldRow(long id, String status, Long orderId, boolean active,
                           LocalDateTime validFrom, LocalDateTime validUntil) {}

    private static void userOnly(UserView actor) {
        if (actor == null || !"USER".equals(actor.role())) {
            throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        }
    }

    private LocalDateTime now() {
        return OffsetDateTime.now(clock).atZoneSameInstant(BEIJING).toLocalDateTime();
    }

    public List<CouponView> myCoupons(UserView actor) {
        userOnly(actor);
        LocalDateTime current = now();
        return db.sql(VIEW_SELECT + " WHERE uc.user_id=? ORDER BY uc.id DESC")
                .param(Long.parseLong(actor.id()))
                .query((rs, n) -> view(rs, current)).list();
    }

    /** 可领取的规则只要求当前启用且未过有效期；尚未到 validFrom 的券可先领取，计价时才校验生效时间。 */
    @Transactional
    public CouponView claim(UserView actor, String code) {
        userOnly(actor);
        CouponRule rule = db.sql("""
                SELECT id,code,name,kind,value,min_spend,max_discount,stack_order,active,valid_from,valid_until
                  FROM coupon_rule WHERE code=?
                """).param(code).query(CouponRule.class).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "COUPON_NOT_FOUND"));
        if (!rule.active()) throw new ResponseStatusException(CONFLICT, "COUPON_INACTIVE");
        LocalDateTime current = now();
        if (rule.validUntil() != null && !current.isBefore(rule.validUntil()))
            throw new ResponseStatusException(CONFLICT, "COUPON_EXPIRED");
        long userId = Long.parseLong(actor.id());
        try {
            db.sql("INSERT INTO user_coupon(user_id,coupon_rule_id) VALUES (?,?)")
                    .params(userId, rule.id()).update();
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(CONFLICT, "ALREADY_CLAIMED");
        }
        return db.sql(VIEW_SELECT + " WHERE uc.user_id=? AND uc.coupon_rule_id=?")
                .params(userId, rule.id()).query((rs, n) -> view(rs, current)).single();
    }

    /** A 在试算前读取本人当前可占用的券码白名单，交给 B 的 PromotionPricing.apply。 */
    public List<String> eligibleCouponCodes(long userId) {
        LocalDateTime current = now();
        return db.sql("""
                SELECT cr.code FROM user_coupon uc JOIN coupon_rule cr ON cr.id=uc.coupon_rule_id
                 WHERE uc.user_id=? AND uc.status='AVAILABLE' AND cr.active=TRUE
                   AND (cr.valid_from IS NULL OR cr.valid_from<=?)
                   AND (cr.valid_until IS NULL OR cr.valid_until>?)
                 ORDER BY cr.stack_order,cr.id,uc.id
                """).params(userId, current, current).query(String.class).list();
    }

    /** 带持有人校验的便利入口，供 A 的订单服务复用同一白名单语义。 */
    public List<String> eligibleCouponCodes(UserView actor) {
        userOnly(actor);
        return eligibleCouponCodes(Long.parseLong(actor.id()));
    }

    /**
     * A 在订单写入的同一事务内调用：锁住该用户券记录并从 AVAILABLE 置为 HELD。
     * 同一订单重复调用幂等；已被其他订单占用或已核销时返回 409 COUPON_NOT_AVAILABLE。
     */
    @Transactional
    public void hold(long userId, long orderId, String code) {
        if (code == null || code.isBlank()) return;
        Long owner = db.sql("SELECT user_id FROM rental_order WHERE id=?").param(orderId)
                .query(Long.class).optional().orElse(null);
        if (owner == null || owner != userId)
            throw new ResponseStatusException(CONFLICT, "COUPON_ORDER_MISMATCH");
        HoldRow row = db.sql("""
                SELECT uc.id,uc.status,uc.order_id,cr.active,cr.valid_from,cr.valid_until
                  FROM user_coupon uc JOIN coupon_rule cr ON cr.id=uc.coupon_rule_id
                 WHERE uc.user_id=? AND cr.code=?
                   FOR UPDATE
                """).params(userId, code).query((rs, n) -> new HoldRow(rs.getLong("id"), rs.getString("status"),
                rs.getObject("order_id", Long.class), rs.getBoolean("active"),
                localDateTime(rs, "valid_from"), localDateTime(rs, "valid_until"))).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "COUPON_NOT_OWNED"));
        if (HELD.equals(row.status())) {
            if (row.orderId() != null && row.orderId() == orderId) return;
            throw new ResponseStatusException(CONFLICT, "COUPON_NOT_AVAILABLE");
        }
        if (!AVAILABLE.equals(row.status()))
            throw new ResponseStatusException(CONFLICT, "COUPON_NOT_AVAILABLE");
        LocalDateTime current = now();
        if (!row.active()) throw new ResponseStatusException(CONFLICT, "COUPON_INACTIVE");
        if ((row.validFrom() != null && current.isBefore(row.validFrom()))
                || (row.validUntil() != null && !current.isBefore(row.validUntil())))
            throw new ResponseStatusException(CONFLICT, "COUPON_EXPIRED");
        int changed = db.sql("""
                UPDATE user_coupon SET status='HELD',order_id=?,held_at=CURRENT_TIMESTAMP(3),used_at=NULL
                 WHERE id=? AND status='AVAILABLE'
                """).params(orderId, row.id()).update();
        if (changed != 1) throw new ResponseStatusException(CONFLICT, "COUPON_NOT_AVAILABLE");
    }

    /** A 在取消、拒绝、过期等订单终态的同一事务内调用；只返还该订单仍处于 HELD 的券。 */
    @Transactional
    public void release(long orderId) {
        db.sql("""
                UPDATE user_coupon SET status='AVAILABLE',order_id=NULL,held_at=NULL,used_at=NULL
                 WHERE order_id=? AND status='HELD'
                """).param(orderId).update();
    }

    /** A/D 在订单结算的同一事务内调用；重复调用幂等，USED 后 release 不再返还。 */
    @Transactional
    public void redeem(long orderId) {
        db.sql("""
                UPDATE user_coupon SET status='USED',used_at=CURRENT_TIMESTAMP(3)
                 WHERE order_id=? AND status='HELD'
                """).param(orderId).update();
    }

    private CouponView view(ResultSet rs, LocalDateTime current) throws SQLException {
        String state = rs.getString("status");
        boolean active = rs.getBoolean("active");
        LocalDateTime from = localDateTime(rs, "valid_from");
        LocalDateTime until = localDateTime(rs, "valid_until");
        String display;
        if (USED.equals(state) || HELD.equals(state)) display = state;
        else if (!active) display = "INACTIVE";
        else if (until != null && !current.isBefore(until)) display = "EXPIRED";
        else if (from != null && current.isBefore(from)) display = "NOT_STARTED";
        else display = AVAILABLE;
        boolean eligibleNow = AVAILABLE.equals(state) && AVAILABLE.equals(display);
        return new CouponView(rs.getLong("id"), rs.getLong("rule_id"), rs.getString("code"),
                rs.getString("name"), rs.getString("kind"), rs.getBigDecimal("value"),
                rs.getBigDecimal("min_spend"), rs.getBigDecimal("max_discount"), active,
                from, until, state, display, eligibleNow, rs.getObject("order_id", Long.class),
                rs.getTimestamp("claimed_at").toInstant(), instant(rs, "held_at"), instant(rs, "used_at"));
    }

    private static LocalDateTime localDateTime(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toLocalDateTime();
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
