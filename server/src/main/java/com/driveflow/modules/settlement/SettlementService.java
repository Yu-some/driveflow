package com.driveflow.modules.settlement;

import com.driveflow.common.IdempotencyService;
import com.driveflow.modules.order.OrderData.Order;
import com.driveflow.modules.order.OrderData.Row;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.order.OrderStatus;
import com.driveflow.modules.user.entity.Account.UserView;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.UUID;

import static org.springframework.http.HttpStatus.CONFLICT;

/** 一次性确认入账：按冻结租金与补收生成唯一结算单，重复确认只返回原凭证。 */
@Service
public class SettlementService {
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final OrderService orders;
    private final PaymentService payments;
    private final IdempotencyService retries;
    private final JdbcClient db;
    private final Clock clock;

    public SettlementService(OrderService orders, PaymentService payments, IdempotencyService retries,
                             JdbcClient db, Clock clock) {
        this.orders = orders;
        this.payments = payments;
        this.retries = retries;
        this.db = db;
        this.clock = clock;
    }

    @Transactional
    public Order settle(UserView actor, long id, UUID key) {
        return settle(actor, id, key, false, false);
    }

    @Transactional
    public Order settle(UserView actor, long id, UUID key, boolean simulateRefundFailure, boolean simulateReleaseFailure) {
        // 幂等重放前先复核当前还车店范围，不能把旧门店的完整结算结果回给已调离的账号。
        var visible = orders.requireVisible(id, actor, true);
        actor.requireStore(visible.returnStoreId());
        long actorId = Long.parseLong(actor.id());
        String route = "POST /admin/orders/" + id + "/settle";
        return retries.execute(actorId, route, key, Map.of(), Order.class, () -> {
            Row row = orders.lockForHandover(id, actor);
            row.status().requireNext(OrderStatus.SETTLED);
            // 新流程订单统一走收银台。零元首付没有 PAY 流水，但已用两类押金流水完成首付确认，必须继续可结算；
            // 无任何收银基础的历史自然日订单仍走旧的线下收款结算口径。
            boolean cashier = !orders.legacyCashier(id);
            if (cashier && !payments.hasPaidBasis(id))
                throw new ResponseStatusException(CONFLICT, "PAYMENT_REQUIRED");
            if (db.sql("""
                    SELECT id FROM service_request WHERE order_id=? AND type IN ('ACCIDENT','FAULT')
                    AND status<>'CLOSED' LIMIT 1 FOR UPDATE
                    """).param(id).query(Long.class).optional().isPresent())
                throw new ResponseStatusException(CONFLICT, "INCIDENT_PENDING");
            if (cashier && payments.netPaid(id).compareTo(PaymentService.payable(row)) < 0) {
                throw new ResponseStatusException(CONFLICT, "BALANCE_UNPAID");
            }
            if (db.sql("SELECT 1 FROM after_rental_case WHERE order_id=? AND status IN ('OPEN','CONFIRMED','DISPUTED','DUE') LIMIT 1 FOR UPDATE").param(id)
                    .query(Long.class).optional().isPresent()) {
                throw new ResponseStatusException(CONFLICT, "AFTER_RENTAL_PENDING");
            }
            // 最终应付低于净已付：差额为负，结算时自动登记原路模拟退款；模拟失败留待原流水重试。
            if (cashier) payments.refundOverpaid(row, actorId, simulateRefundFailure);
            BigDecimal overdue = row.overdueAmount() == null ? BigDecimal.ZERO : row.overdueAmount();
            BigDecimal paid = settledPaid(row.rentAmount().add(row.relocationFee()), overdue);
            BigDecimal original = db.sql("""
                    SELECT COALESCE(quote_snapshot->>'$.relocationFee',0) FROM rental_order WHERE id=?
                    """).param(id).query(BigDecimal.class).single();
            BigDecimal receivable = paid;
            BigDecimal netPaid = cashier ? payments.netPaid(id) : paid;
            BigDecimal balance = receivable.subtract(netPaid).setScale(2, RoundingMode.HALF_UP);
            String receiptNo = receiptNo(id);
            db.sql("""
                    INSERT INTO settlement(order_id, receipt_no, paid_amount, paid_at, operator_id, relocation_fee, fee_adjustment,
                                           receivable_amount, net_paid_amount, balance_amount)
                    VALUES (?,?,?,?,?,?,?,?,?,?)
                    """).params(id, receiptNo, paid, Timestamp.from(clock.instant()), actorId,
                    row.relocationFee(), row.relocationFee().subtract(original), receivable, netPaid, balance).update();
            orders.fulfill(id, actor, OrderStatus.SETTLED, null,
                    Map.of("orderNo", row.orderNo(), "receiptNo", receiptNo));
            payments.releaseOnSettled(row, actorId, simulateReleaseFailure);
            orders.notifyFailedFunds(orders.requireVisible(id, actor, true), actor);
            return orders.detail(id, actor, true);
        });
    }

    // 凭证号以订单号为后缀天然唯一，避免并发结算按当日序号撞唯一键。
    private String receiptNo(long id) {
        String day = LocalDate.now(clock).format(DAY);
        return "RCPT-" + day + "-" + String.format("%03d", id);
    }

    // 实收 = 成交租金 + 冻结补收，不把成交租金与实收重复相加。
    static BigDecimal settledPaid(BigDecimal rentAmount, BigDecimal overdueAmount) {
        return rentAmount.add(overdueAmount).setScale(2, RoundingMode.HALF_UP);
    }
}
