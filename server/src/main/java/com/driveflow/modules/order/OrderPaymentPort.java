package com.driveflow.modules.order;

import com.driveflow.modules.message.OrderNotifications;
import com.driveflow.modules.trace.OrderEvents;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;

import static org.springframework.http.HttpStatus.CONFLICT;

/**
 * 订单侧与 D 的模拟收银台（T18 payment_entry）之间的窄接口。
 * D 的收银台迁移合入后此处的付款/押金校验与补退流水自动生效；表中没有收银台时沿用首版旧流程。
 * 业务键与 D 的 PaymentService 保持一致：orderId:REFUND、orderId:RELEASE:类型、orderId:CHANGE:变更编号。
 */
@Service
public class OrderPaymentPort {
    private static final String VEHICLE = "VEHICLE";

    private final JdbcClient db;
    private final Clock clock;
    private final OrderEvents events;
    private final OrderNotifications messages;

    public OrderPaymentPort(JdbcClient db, Clock clock, OrderEvents events, OrderNotifications messages) {
        this.db = db;
        this.clock = clock;
        this.events = events;
        this.messages = messages;
    }

    public boolean available() {
        return db.sql("""
                SELECT COUNT(*) FROM information_schema.tables
                 WHERE table_schema=DATABASE() AND table_name='payment_entry'
                """).query(Integer.class).single() > 0;
    }

    /** 交车条件：首付及违章押金已到账，车辆押金已冻结或已免押。 */
    public boolean paidAndDeposited(long orderId) {
        if (!available()) return false;
        boolean zeroPayable = db.sql("""
                SELECT COALESCE(rent_amount + relocation_fee + COALESCE(overdue_amount,0),0)=0
                  FROM rental_order WHERE id=?
                """).param(orderId).query(Boolean.class).single();
        return (zeroPayable || exists("""
                SELECT 1 FROM payment_entry WHERE order_id=? AND kind='PAY' AND status='SUCCESS' LIMIT 1
                """, orderId)) && exists("""
                SELECT 1 FROM payment_entry WHERE order_id=? AND deposit_type=? AND kind IN ('FREEZE','WAIVE')
                  AND status='SUCCESS' LIMIT 1
                """, orderId, VEHICLE) && exists("""
                SELECT 1 FROM payment_entry WHERE order_id=? AND deposit_type='TRAFFIC'
                  AND kind='FREEZE' AND status='SUCCESS' LIMIT 1
                """, orderId);
    }

    /** 净已付 = 成功付款与补款 − 成功退款，不含押金。无收银台表时为 0。 */
    public BigDecimal netPaid(long orderId) {
        if (!available()) return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        return db.sql("""
                SELECT COALESCE(SUM(CASE WHEN kind IN ('PAY','SUPPLEMENT') THEN amount ELSE 0 END),0)
                     - COALESCE(SUM(CASE WHEN kind='REFUND' THEN amount ELSE 0 END),0)
                  FROM payment_entry WHERE order_id=? AND status='SUCCESS'
                """).param(orderId).query(BigDecimal.class).single().setScale(2, RoundingMode.HALF_UP);
    }

    /** 交车前取消或过期：按净已付退款并解冻全部已冻结押金，失败记录留待原业务键重试（此处仅模拟成功）。 */
    public void refundOnClosed(long orderId, long operatorId) {
        refundOnClosed(orderId, operatorId, false);
    }

    /** 兼容旧签名；simulateFailure=true 时按原业务键登记 FAILED 退款/解押流水，供原流水重试。 */
    public void refundOnClosed(long orderId, long operatorId, boolean simulateFailure) {
        if (!available()) return;
        String billNo = db.sql("SELECT bill_no FROM rental_order WHERE id=?").param(orderId).query(String.class).optional().orElse(null);
        BigDecimal net = netPaid(orderId);
        boolean refunded = false;
        if (net.signum() > 0) {
            Long source = db.sql("""
                    SELECT id FROM payment_entry WHERE order_id=? AND status='SUCCESS'
                       AND kind IN ('PAY','SUPPLEMENT') ORDER BY id DESC LIMIT 1
                    """).param(orderId).query(Long.class).optional().orElse(null);
            if (!keyExists(orderId + ":REFUND")) {
                insert(orderId, orderId + ":REFUND", "REFUND", net, source, null, billNo, simulateFailure, operatorId, "模拟退款失败");
                refunded = !simulateFailure;
            }
        }
        var frozen = db.sql("""
                SELECT id,deposit_type,amount FROM payment_entry
                 WHERE order_id=? AND kind='FREEZE' AND status='SUCCESS'
                """).param(orderId).query((rs, n) -> new Object[]{rs.getLong("id"), rs.getString("deposit_type"),
                rs.getBigDecimal("amount")}).list();
        BigDecimal releasedAmount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        for (Object[] entry : frozen) {
            String type = (String) entry[1];
            String key = orderId + ":RELEASE:" + type;
            if (keyExists(key)) continue;
            insert(orderId, key, "RELEASE", (BigDecimal) entry[2], (Long) entry[0], type, billNo, simulateFailure, operatorId, "模拟解押失败");
            if (!simulateFailure) releasedAmount = releasedAmount.add((BigDecimal) entry[2]);
        }
        boolean released = releasedAmount.signum() > 0;
        if (refunded || released) {
            var info = db.sql("SELECT user_id,order_no,status FROM rental_order WHERE id=?")
                    .param(orderId).query((rs, n) -> new Object[]{rs.getLong("user_id"), rs.getString("order_no"),
                            rs.getString("status")}).optional().orElse(null);
            if (info != null) {
                StringBuilder text = new StringBuilder("订单 " + info[1] + " 已关闭：");
                if (refunded) text.append("模拟退款 ¥").append(net.toPlainString()).append(" 已按原支付渠道退回。");
                if (released) text.append("冻结押金 ¥").append(releasedAmount.toPlainString()).append(" 已办理解冻。");
                notifyChange(orderId, (Long) info[0], (String) info[2], operatorId, "REFUND_SUCCESS", text.toString());
            }
        }
    }

    private void notifyChange(long orderId, long userId, String status, long actorId, String action, String content) {
        long event = events.append(orderId, action, status, status, actorId, "SYSTEM", null,
                "{\"notice\":\"" + action + "\"}");
        messages.write(userId, event, content);
    }

    /** 取车前改单生效的差额：已支付过才同时记一笔补款或退款；未支付只更新订单应付额。续租差额延后由收银台补款。 */
    public void recordChangeDelta(long orderId, long changeId, BigDecimal delta, long operatorId, boolean simulateFailure) {
        if (!available() || delta == null || delta.signum() == 0) return;
        // 零元首付没有 PAY 流水，但两类押金已成功冻结/免押，后续改单产生的差价也必须照常补退。
        if (!hasInitialPayment(orderId)) return;
        String key = orderId + ":CHANGE:" + changeId;
        if (keyExists(key)) return;
        if (simulateFailure) {
            throw new ResponseStatusException(CONFLICT, "CHANGE_PAYMENT_FAILED");
        }
        BigDecimal amount = delta.abs().setScale(2, RoundingMode.HALF_UP);
        Long source = null;
        if (delta.signum() < 0) {
            source = db.sql("""
                    SELECT id FROM payment_entry WHERE order_id=? AND status='SUCCESS'
                       AND kind IN ('PAY','SUPPLEMENT') ORDER BY id DESC LIMIT 1
                    """).param(orderId).query(Long.class).optional().orElse(null);
        }
        insert(orderId, key, delta.signum() > 0 ? "SUPPLEMENT" : "REFUND", amount, source, null, null, operatorId);
    }

    private boolean exists(String sql, Object... params) {
        return db.sql(sql).params(params).query(Long.class).optional().isPresent();
    }

    private boolean keyExists(String businessKey) {
        return exists("SELECT 1 FROM payment_entry WHERE business_key=? LIMIT 1", businessKey);
    }

    private boolean hasInitialPayment(long orderId) {
        if (exists("SELECT 1 FROM payment_entry WHERE order_id=? AND kind='PAY' AND status='SUCCESS' LIMIT 1",
                orderId)) return true;
        boolean vehicle = exists("""
                SELECT 1 FROM payment_entry
                 WHERE order_id=? AND deposit_type=? AND kind IN ('FREEZE','WAIVE') AND status='SUCCESS' LIMIT 1
                """, orderId, VEHICLE);
        boolean traffic = exists("""
                SELECT 1 FROM payment_entry
                 WHERE order_id=? AND deposit_type='TRAFFIC' AND kind='FREEZE' AND status='SUCCESS' LIMIT 1
                """, orderId);
        return vehicle && traffic;
    }

    private void insert(long orderId, String businessKey, String kind, BigDecimal amount, Long source,
                        String depositType, String billNo, long operatorId) {
        insert(orderId, businessKey, kind, amount, source, depositType, billNo, false, operatorId, null);
    }

    private void insert(long orderId, String businessKey, String kind, BigDecimal amount, Long source,
                        String depositType, String billNo, boolean failed, long operatorId, String reason) {
        db.sql("""
                INSERT INTO payment_entry(order_id,business_key,kind,amount,status,deposit_type,source_entry_id,
                                          bill_no,operator_id,failure_reason,succeeded_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """).params(orderId, businessKey, kind, amount.setScale(2, RoundingMode.HALF_UP),
                failed ? "FAILED" : "SUCCESS", depositType, source, billNo, operatorId,
                failed ? reason : null, failed ? null : Timestamp.from(clock.instant())).update();
    }
}
