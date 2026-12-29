package com.driveflow.modules.settlement;

import com.driveflow.modules.order.OrderData.Row;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.order.OrderStatus;
import com.driveflow.modules.settlement.PaymentData.Entry;
import com.driveflow.modules.settlement.PaymentData.Ledger;
import com.driveflow.modules.settlement.PaymentData.Pay;
import com.driveflow.modules.user.entity.Account.UserView;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;

/**
 * T18 模拟收银台：首付与押金冻结一并生效，归还后按差额补款或退款，取消或过期按净已付退款并解冻。
 * 押金冻结、解冻与预收款都不计入营收，营收只认结算单一次；账目全部以资金流水为唯一凭据。
 */
@Service
public class PaymentService {
    /** 演示押金，取自业务规则 T18 联算样例；不接真实支付与保险。 */
    static final BigDecimal DEMO_DEPOSIT = new BigDecimal("2000.00");
    private static final String INITIAL = "INITIAL";
    private static final String BALANCE = "BALANCE";

    private final OrderService orders;
    private final JdbcClient db;
    private final ObjectMapper json;
    private final Clock clock;

    public PaymentService(OrderService orders, JdbcClient db, ObjectMapper json, Clock clock) {
        this.orders = orders;
        this.db = db;
        this.json = json;
        this.clock = clock;
    }

    /** 收银台视图：本人、当前有权履约的门店或总部可读。 */
    public Ledger ledger(UserView actor, long id) {
        Row row = orders.requireVisible(id, actor, "ADMIN".equals(actor.role()));
        return aggregate(row);
    }

    /** 首付或补款。失败只留一条待处理流水，取车截止前可再次提交。 */
    @Transactional
    public Ledger pay(UserView actor, long id, Pay input) {
        Row row = orders.requireVisible(id, actor, "ADMIN".equals(actor.role()));
        long operator = Long.parseLong(actor.id());
        boolean fail = Boolean.TRUE.equals(input.simulateFailure());
        String kind = input.kind() == null ? "" : input.kind().trim().toUpperCase();
        switch (kind) {
            case INITIAL -> {
                if (row.status() != OrderStatus.APPROVED)
                    throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                // 同一动作重放直接回原有账目；已用其他途径付过款才判为重复付款。
                if (succeeded(key(id, "INITIAL"))) return aggregate(row);
                if (netPaid(id).compareTo(BigDecimal.ZERO) > 0)
                    throw new ResponseStatusException(CONFLICT, "ALREADY_PAID");
                record(row.id(), key(id, "INITIAL"), "PAY", initialAmount(row), fail, null, null,
                        fail ? "模拟支付失败" : null, operator);
                if (!fail) {
                    record(row.id(), key(id, "DEPOSIT"), "FREEZE", DEMO_DEPOSIT, false, null, null, null, operator);
                }
            }
            case BALANCE -> {
                if (row.status() != OrderStatus.RETURNED && row.status() != OrderStatus.RENTING)
                    throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                String balanceKey = key(id, "BALANCE");
                if (succeeded(balanceKey)) return aggregate(row);
                BigDecimal due = payable(row).subtract(netPaid(id));
                if (due.compareTo(BigDecimal.ZERO) <= 0)
                    throw new ResponseStatusException(BAD_REQUEST, "NOTHING_DUE");
                record(row.id(), balanceKey, "SUPPLEMENT", due, fail, null, null,
                        fail ? "模拟补款失败" : null, operator);
            }
            default -> throw new ResponseStatusException(BAD_REQUEST, "INVALID_KIND");
        }
        return aggregate(row);
    }

    /** 只重试已有的退款或解冻流水，成功后不新增记录。 */
    @Transactional
    public Ledger retry(UserView actor, long id, long entryId) {
        Row row = orders.requireVisible(id, actor, true);
        String kind = db.sql("SELECT kind FROM payment_entry WHERE id=? AND order_id=?")
                .params(entryId, id).query(String.class).optional()
                .orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "INVALID_ENTRY"));
        if (!"REFUND".equals(kind) && !"RELEASE".equals(kind))
            throw new ResponseStatusException(BAD_REQUEST, "NOT_RETRYABLE");
        int updated = db.sql("""
                UPDATE payment_entry SET status='SUCCESS',failure_reason=NULL,succeeded_at=NOW(3)
                 WHERE id=? AND order_id=? AND status='FAILED'
                """).params(entryId, id).update();
        if (updated == 0) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        return aggregate(row);
    }

    /**
     * 交车前取消或过期释放：按净已付退款并解冻押金，失败留待处理流水以便原流水重试。
     * 由订单侧的取消、过期入口调用，本类不自行改动订单状态。
     */
    @Transactional
    public void refundOnClosed(long orderId, Long operatorId) {
        Long owner = db.sql("SELECT user_id FROM rental_order WHERE id=?")
                .param(orderId).query(Long.class).optional()
                .orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "INVALID_ORDER"));
        long operator = operatorId == null ? owner : operatorId;
        BigDecimal net = netPaid(orderId);
        if (net.compareTo(BigDecimal.ZERO) > 0) {
            Long source = db.sql("""
                    SELECT id FROM payment_entry WHERE order_id=? AND status='SUCCESS'
                       AND kind IN ('PAY','SUPPLEMENT') ORDER BY id DESC LIMIT 1
                    """).param(orderId).query(Long.class).optional().orElse(null);
            record(orderId, key(orderId, "REFUND"), "REFUND", net, false, source, null, null, operator);
        }
        releaseDeposit(orderId, operator);
    }

    /** 差额结清后由结算入口调用：解冻全部成功冻结的押金。 */
    @Transactional
    public void releaseOnSettled(Row row, long operatorId) {
        releaseDeposit(row.id(), operatorId);
    }

    /** 是否走过收银台；旧单没有任何流水时仍按原口径直接结算。 */
    boolean hasEntries(long orderId) {
        return db.sql("SELECT 1 FROM payment_entry WHERE order_id=? LIMIT 1")
                .param(orderId).query(Long.class).optional().isPresent();
    }

    BigDecimal netPaid(long orderId) {
        return db.sql("""
                SELECT COALESCE(SUM(CASE WHEN kind IN ('PAY','SUPPLEMENT') THEN amount ELSE 0 END),0)
                     - COALESCE(SUM(CASE WHEN kind='REFUND' THEN amount ELSE 0 END),0)
                  FROM payment_entry WHERE order_id=? AND status='SUCCESS'
                """).param(orderId).query(BigDecimal.class).single().setScale(2, RoundingMode.HALF_UP);
    }

    /** 最终应付 = 成交租金 + 异地费 + 冻结补收，与结算单口径一致。 */
    static BigDecimal payable(Row row) {
        BigDecimal overdue = row.overdueAmount() == null ? BigDecimal.ZERO : row.overdueAmount();
        return row.rentAmount().add(row.relocationFee()).add(overdue).setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal initialAmount(Row row) {
        try {
            var quote = json.readTree(row.quoteSnapshot());
            if (quote.hasNonNull("total")) return new BigDecimal(quote.get("total").asText()).setScale(2, RoundingMode.HALF_UP);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("报价快照无效", e);
        }
        return payable(row);
    }

    private void releaseDeposit(long orderId, long operatorId) {
        Long freeze = db.sql("""
                SELECT id FROM payment_entry WHERE order_id=? AND kind='FREEZE' AND status='SUCCESS'
                 ORDER BY id LIMIT 1
                """).param(orderId).query(Long.class).optional().orElse(null);
        if (freeze == null) return;
        if (db.sql("SELECT 1 FROM payment_entry WHERE order_id=? AND kind='RELEASE' AND status='SUCCESS' LIMIT 1")
                .param(orderId).query(Long.class).optional().isPresent()) return;
        record(orderId, key(orderId, "RELEASE"), "RELEASE", DEMO_DEPOSIT, false, freeze, null, null, operatorId);
    }

    private boolean succeeded(String businessKey) {
        return db.sql("SELECT 1 FROM payment_entry WHERE business_key=? AND status='SUCCESS' LIMIT 1")
                .param(businessKey).query(Long.class).optional().isPresent();
    }

    private Ledger aggregate(Row row) {
        BigDecimal net = netPaid(row.id());
        BigDecimal payable = payable(row);
        BigDecimal diff = payable.subtract(net);
        BigDecimal due = diff.compareTo(BigDecimal.ZERO) > 0 ? diff : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        BigDecimal refundable = diff.compareTo(BigDecimal.ZERO) < 0 ? diff.negate() : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        List<Entry> entries = db.sql("""
                SELECT id,business_key,kind,amount,status,source_entry_id,bill_no,failure_reason,
                       created_at,succeeded_at
                  FROM payment_entry WHERE order_id=? ORDER BY id
                """).param(row.id())
                .query((rs, n) -> new Entry(rs.getLong("id"), rs.getString("business_key"), rs.getString("kind"),
                        money(rs.getBigDecimal("amount")), rs.getString("status"),
                        (Long) rs.getObject("source_entry_id"), rs.getString("bill_no"),
                        rs.getString("failure_reason"), text(rs.getTimestamp("created_at")),
                        text(rs.getTimestamp("succeeded_at"))))
                .list();
        return new Ledger(Long.toString(row.id()), row.orderNo(), row.status().name(), null,
                money(payable), money(net), money(due), money(refundable),
                depositStatus(row.id()), money(DEMO_DEPOSIT), entries, clock.instant());
    }

    private String depositStatus(long orderId) {
        boolean frozen = db.sql("SELECT 1 FROM payment_entry WHERE order_id=? AND kind='FREEZE' AND status='SUCCESS' LIMIT 1")
                .param(orderId).query(Long.class).optional().isPresent();
        if (!frozen) return "NONE";
        boolean released = db.sql("SELECT 1 FROM payment_entry WHERE order_id=? AND kind='RELEASE' AND status='SUCCESS' LIMIT 1")
                .param(orderId).query(Long.class).optional().isPresent();
        return released ? "RELEASED" : "FROZEN";
    }

    /** 同一业务键复用一条流水：已成功则保持不动，失败则改为成功，未建则新建。 */
    private void record(long orderId, String businessKey, String kind, BigDecimal amount, boolean failed,
                        Long source, String billNo, String reason, long operatorId) {
        var existing = db.sql("SELECT id,status FROM payment_entry WHERE business_key=?")
                .param(businessKey).query((rs, n) -> new Object[]{rs.getLong("id"), rs.getString("status")})
                .optional();
        if (existing.isPresent()) {
            if ("SUCCESS".equals(existing.get()[1]) || failed) return;
            db.sql("""
                    UPDATE payment_entry SET status='SUCCESS',failure_reason=NULL,succeeded_at=NOW(3)
                     WHERE id=?
                    """).param((Long) existing.get()[0]).update();
            return;
        }
        db.sql("""
                INSERT INTO payment_entry(order_id,business_key,kind,amount,status,source_entry_id,bill_no,
                                          failure_reason,operator_id,succeeded_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """).params(orderId, businessKey, kind, amount.setScale(2, RoundingMode.HALF_UP),
                failed ? "FAILED" : "SUCCESS", source, billNo, reason, operatorId,
                failed ? null : Timestamp.from(clock.instant())).update();
    }

    private static String key(long orderId, String stage) {
        return orderId + ":" + stage;
    }

    private static String money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String text(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant().toString();
    }
}