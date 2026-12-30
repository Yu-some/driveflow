package com.driveflow.modules.user.service;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;

import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * 积分钱包：积分发放流水仍在 loyalty_point_entry，订单占用单独记录在 order_point_redemption。
 * 全部方法在调用方订单事务内执行；下单占用前先锁用户账户，防止同一用户并发重复使用。
 */
@Service
public class PointWalletService {
    public static final int POINTS_PER_BLOCK = 10_000;
    public static final BigDecimal DISCOUNT_PER_BLOCK = new BigDecimal("10.00");

    private final JdbcClient db;

    public PointWalletService(JdbcClient db) {
        this.db = db;
    }

    public record Redemption(long id, long orderId, int points, BigDecimal discountAmount, String status,
                             Instant createdAt, Instant usedAt, Instant releasedAt) {}

    /** 锁定用户账户，串行化同一用户的积分占用计算。 */
    public void lock(long userId) {
        db.sql("SELECT id FROM user_account WHERE id=? FOR UPDATE").param(userId).query(Long.class).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "USER_NOT_FOUND"));
    }

    /** 当前可用积分 = 累计发放 - 订单占用（待结算、已核销），订单关闭返回后重新可用。 */
    public int available(long userId) {
        long value = db.sql("""
                SELECT COALESCE((SELECT SUM(points) FROM loyalty_point_entry WHERE user_id=?),0)
                     - COALESCE((SELECT SUM(points) FROM order_point_redemption
                                  WHERE user_id=? AND status IN ('HELD','USED')),0)
                """).params(userId, userId).query(Long.class).single();
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, value));
    }

    public List<Redemption> redemptions(long userId) {
        return db.sql("""
                SELECT id,order_id,points,discount_amount,status,created_at,used_at,released_at
                  FROM order_point_redemption WHERE user_id=? ORDER BY created_at DESC,id DESC
                """).param(userId).query((rs, n) -> new Redemption(rs.getLong("id"), rs.getLong("order_id"),
                rs.getInt("points"), rs.getBigDecimal("discount_amount"), rs.getString("status"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("used_at") == null ? null : rs.getTimestamp("used_at").toInstant(),
                rs.getTimestamp("released_at") == null ? null : rs.getTimestamp("released_at").toInstant())).list();
    }

    /** 下单时占用积分；金额必须与满 10,000 抵 10 元一致，余额不足拒绝。 */
    public void hold(long userId, long orderId, int usedPoints, String discount) {
        if (usedPoints <= 0) return;
        if (usedPoints % POINTS_PER_BLOCK != 0) {
            throw new ResponseStatusException(CONFLICT, "POINTS_NOT_ENOUGH");
        }
        BigDecimal expected = BigDecimal.valueOf(usedPoints / POINTS_PER_BLOCK)
                .multiply(DISCOUNT_PER_BLOCK).setScale(2, RoundingMode.HALF_UP);
        if (discount == null || expected.compareTo(new BigDecimal(discount)) != 0) {
            throw new ResponseStatusException(CONFLICT, "POINTS_AMOUNT_MISMATCH");
        }
        if (available(userId) < usedPoints) {
            throw new ResponseStatusException(CONFLICT, "POINTS_NOT_ENOUGH");
        }
        db.sql("""
                INSERT INTO order_point_redemption(order_id,user_id,points,discount_amount,status)
                VALUES (?,?,?,?,'HELD')
                """).params(orderId, userId, usedPoints, expected).update();
    }

    /** 取消、拒绝或过期时退回仍处于待结算的积分。 */
    public void release(long orderId) {
        db.sql("""
                UPDATE order_point_redemption
                   SET status='RELEASED',released_at=CURRENT_TIMESTAMP(3)
                 WHERE order_id=? AND status='HELD'
                """).param(orderId).update();
    }

    /** 结算后正式核销；重复调用幂等。 */
    public void redeem(long orderId) {
        db.sql("""
                UPDATE order_point_redemption
                   SET status='USED',used_at=CURRENT_TIMESTAMP(3)
                 WHERE order_id=? AND status='HELD'
                """).param(orderId).update();
    }
}
