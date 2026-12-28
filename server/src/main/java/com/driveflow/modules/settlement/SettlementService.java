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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.UUID;

/** 一次性确认入账：按冻结租金与补收生成唯一结算单，重复确认只返回原凭证。 */
@Service
public class SettlementService {
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final OrderService orders;
    private final IdempotencyService retries;
    private final JdbcClient db;
    private final Clock clock;

    public SettlementService(OrderService orders, IdempotencyService retries, JdbcClient db, Clock clock) {
        this.orders = orders;
        this.retries = retries;
        this.db = db;
        this.clock = clock;
    }

    @Transactional
    public Order settle(UserView actor, long id, UUID key) {
        long actorId = Long.parseLong(actor.id());
        String route = "POST /admin/orders/" + id + "/settle";
        return retries.execute(actorId, route, key, Map.of(), Order.class, () -> {
            Row row = orders.lockForHandover(id, actor);
            row.status().requireNext(OrderStatus.SETTLED);
            BigDecimal overdue = row.overdueAmount() == null ? BigDecimal.ZERO : row.overdueAmount();
            BigDecimal paid = settledPaid(row.rentAmount().add(row.relocationFee()), overdue);
            BigDecimal original = db.sql("""
                    SELECT COALESCE(quote_snapshot->>'$.relocationFee',0) FROM rental_order WHERE id=?
                    """).param(id).query(BigDecimal.class).single();
            String receiptNo = receiptNo(id);
            db.sql("""
                    INSERT INTO settlement(order_id, receipt_no, paid_amount, paid_at, operator_id, relocation_fee, fee_adjustment)
                    VALUES (?,?,?,?,?,?,?)
                    """).params(id, receiptNo, paid, Timestamp.from(clock.instant()), actorId,
                    row.relocationFee(), row.relocationFee().subtract(original)).update();
            orders.fulfill(id, actor, OrderStatus.SETTLED, null,
                    Map.of("orderNo", row.orderNo(), "receiptNo", receiptNo));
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
