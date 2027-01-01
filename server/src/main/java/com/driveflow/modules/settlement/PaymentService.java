package com.driveflow.modules.settlement;

import com.driveflow.common.IdempotencyService;
import com.driveflow.modules.message.OrderNotifications;
import com.driveflow.modules.order.OrderData.Row;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.order.OrderStatus;
import com.driveflow.modules.settlement.PaymentData.Deposit;
import com.driveflow.modules.settlement.PaymentData.Entry;
import com.driveflow.modules.settlement.PaymentData.Ledger;
import com.driveflow.modules.settlement.PaymentData.Pay;
import com.driveflow.modules.settlement.PaymentData.PaymentSession;
import com.driveflow.modules.settlement.PaymentData.SessionInput;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.license.DriverLicenseService;
import com.driveflow.modules.trace.OrderEvents;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * T18 模拟收银台：租金预付与押金分开记账，付款成功与押金冻结一并生效；归还后按差额补款或退款，
 * 取消或过期按净已付退款并解冻。押金冻结、免押、解冻与预收款都不计营收，营收只认结算单一次。
 */
@Service
public class PaymentService {
    /** 演示车辆押金，取自业务规则 T18 联算样例；不接真实支付、信用与保险。 */
    static final BigDecimal DEMO_DEPOSIT = new BigDecimal("2000.00");
    /** 违章押金：A 确认 500 元/单，不参与免押，与车辆押金在首次付款成功时一并冻结（业务规则 T18）。 */
    static final BigDecimal TRAFFIC_DEPOSIT = new BigDecimal("500.00");
    private static final String VEHICLE = "VEHICLE";
    private static final String TRAFFIC = "TRAFFIC";
    private static final String INITIAL = "INITIAL";
    private static final String BALANCE = "BALANCE";
    private static final String CASE = "CASE";
    private static final Set<String> PAYMENT_CHANNELS = Set.of("WECHAT", "ALIPAY", "UNIONPAY");
    private static final long QR_TTL_SECONDS = 600;

    private final OrderService orders;
    private final DriverLicenseService licenses;
    private final JdbcClient db;
    private final ObjectMapper json;
    private final Clock clock;
    private final OrderEvents events;
    private final OrderNotifications messages;
    private final IdempotencyService retries;

    public PaymentService(OrderService orders, DriverLicenseService licenses, JdbcClient db,
                          ObjectMapper json, Clock clock, OrderEvents events, OrderNotifications messages,
                          IdempotencyService retries) {
        this.orders = orders;
        this.licenses = licenses;
        this.db = db;
        this.json = json;
        this.clock = clock;
        this.events = events;
        this.messages = messages;
        this.retries = retries;
    }

    /** 收银台视图：本人、当前有权履约的门店或总部可读。 */
    public Ledger ledger(UserView actor, long id) {
        Row row = orders.requireVisible(id, actor, "ADMIN".equals(actor.role()));
        return aggregate(row);
    }

    /** 首付或补款。失败只留一条待处理流水，取车截止前可再次提交。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Ledger pay(UserView actor, long id, Pay input) {
        if (actor == null || !"USER".equals(actor.role())) {
            throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        }
        Row row = orders.lockForPayment(id, actor);
        long operator = Long.parseLong(actor.id());
        boolean fail = Boolean.TRUE.equals(input.simulateFailure());
        String kind = input.kind() == null ? "" : input.kind().trim().toUpperCase();
        String requestedChannel = input.channel() == null || input.channel().isBlank()
                ? null : normalizeChannel(input.channel());
        switch (kind) {
            case INITIAL -> {
                if (row.status() != OrderStatus.APPROVED)
                    throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                // 同一动作重放直接回原有账目；已用其他途径付过款才判为重复付款。
                if (db.sql("SELECT id FROM payment_entry WHERE order_id=? AND kind='PAY' AND status='SUCCESS' LIMIT 1")
                        .param(id).query(Long.class).optional().isPresent()) return aggregate(row);
                if (input.orderVersion() != null && input.orderVersion() != row.orderVersion()) {
                    throw new ResponseStatusException(CONFLICT, "ORDER_VERSION_CHANGED");
                }
                if (netPaid(id).compareTo(BigDecimal.ZERO) > 0)
                    throw new ResponseStatusException(CONFLICT, "ALREADY_PAID");
                BigDecimal amount = initialAmount(row);
                String usedChannel = amount.signum() > 0 ? validateSession(input.paymentSessionId(),
                        requestedChannel, row, operator, INITIAL, amount, null) : requestedChannel;
                // 100% 抵扣时应付为 0，不产生金额为 0 的 payment_entry（表约束 amount>0）；
                // 押金仍按规则冻结，paidAndDeposited 依据零应付+押金流水放行。
                if (amount.signum() > 0) {
                    String paymentKey = key(id, "INITIAL:" + row.orderVersion() + ":" + amount);
                    record(id, paymentKey, "PAY", amount, fail, null, null, null,
                            fail ? "模拟支付失败" : null, operator, usedChannel);
                    if (!fail) markSessionPaid(input.paymentSessionId(), paymentKey);
                }
                if (!fail) {
                    freezeDeposit(row, operator);
                    notifyChange(row.id(), row.userId(), row.status().name(), operator, actor.role(),
                            "PAYMENT_SUCCESS", "订单 " + row.orderNo() + " 首付款 ¥" + money(amount)
                                    + " 已支付成功，押金已按规则冻结或免押。");
                }
            }
            case BALANCE -> {
                if (row.status() != OrderStatus.RETURNED && row.status() != OrderStatus.RENTING)
                    throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                String frozenBill = billNo(id);
                if (input.billNo() != null && !input.billNo().equals(frozenBill))
                    throw new ResponseStatusException(CONFLICT, "BILL_CHANGED");
                BigDecimal payable = payable(row);
                BigDecimal paid = netPaid(id);
                BigDecimal due = due(payable, paid);
                String stage = row.status() == OrderStatus.RETURNED ? "BALANCE:FINAL"
                        : "BALANCE:RENTING:" + row.orderVersion() + ":" + payable + ":" + paid;
                String balanceKey = key(id, frozenBill == null ? stage : "BALANCE:BILL:" + frozenBill);
                if (succeeded(balanceKey)) return aggregate(row);
                if (due.signum() == 0) {
                    if (db.sql("SELECT 1 FROM payment_entry WHERE order_id=? AND kind='SUPPLEMENT' AND status='SUCCESS' LIMIT 1")
                            .param(id).query(Integer.class).optional().isPresent()) return aggregate(row);
                    throw new ResponseStatusException(BAD_REQUEST, "NOTHING_DUE");
                }
                String usedChannel = validateSession(input.paymentSessionId(), requestedChannel, row,
                        operator, BALANCE, due, null);
                record(id, balanceKey, "SUPPLEMENT", due, fail, null, frozenBill, null,
                        fail ? "模拟补款失败" : null, operator, usedChannel);
                if (!fail) {
                    notifyChange(row.id(), row.userId(), row.status().name(), operator, actor.role(),
                            "PAYMENT_SUCCESS", "订单 " + row.orderNo() + " 补款 ¥" + money(due) + " 已支付成功。");
                    markSessionPaid(input.paymentSessionId(), balanceKey);
                }
            }
            case CASE -> {
                if (input.caseId() == null)
                    throw new ResponseStatusException(BAD_REQUEST, "CASE_REQUIRED");
                String paymentKey = key(id, "CASE_PAY:" + input.caseId());
                if (succeeded(paymentKey)) return aggregate(row);
                if (row.status() != OrderStatus.RETURNED && row.status() != OrderStatus.SETTLED)
                    throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                if (input.paymentSessionId() == null)
                    throw new ResponseStatusException(CONFLICT, "PAYMENT_SESSION_INVALID");
                RentalCase item = lockDueCase(id, input.caseId());
                BigDecimal amount = item.outstanding();
                String usedChannel = validateSession(input.paymentSessionId(), requestedChannel, row,
                        operator, CASE, amount, item.id());
                record(id, paymentKey, "CASE_PAY", amount, fail, null, billNo(id), null,
                        fail ? "模拟支付失败" : null, operator, usedChannel);
                if (!fail) {
                    db.sql("""
                            UPDATE after_rental_case SET status='PAID',paid_at=NOW(3),outstanding=0
                             WHERE id=? AND order_id=? AND status='DUE'
                            """).params(item.id(), id).update();
                    markSessionPaid(input.paymentSessionId(), paymentKey);
                    notifyChange(row.id(), row.userId(), row.status().name(), operator, actor.role(),
                            "CASE_PAY", "租后补款已支付 ¥" + money(amount));
                }
            }
            default -> throw new ResponseStatusException(BAD_REQUEST, "INVALID_KIND");
        }
        return aggregate(row);
    }

    /** 创建新的十分钟模拟二维码会话；同订单旧 PENDING 会话立即作废，前端刷新时再次调用即可。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PaymentSession createSession(UserView actor, long id, SessionInput input) {
        if (actor == null || !"USER".equals(actor.role())) {
            throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        }
        Row row = orders.lockForPayment(id, actor);
        long userId = Long.parseLong(actor.id());
        String kind = input == null || input.kind() == null ? ""
                : input.kind().trim().toUpperCase(Locale.ROOT);
        if (!INITIAL.equals(kind) && !BALANCE.equals(kind) && !CASE.equals(kind))
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_KIND");
        String channel = normalizeChannel(input.channel());
        BigDecimal amount;
        String billNo = null;
        Long caseId = null;
        if (INITIAL.equals(kind)) {
            if (row.status() != OrderStatus.APPROVED)
                throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
            if (input.orderVersion() == null)
                throw new ResponseStatusException(BAD_REQUEST, "ORDER_VERSION_REQUIRED");
            if (input.orderVersion() != row.orderVersion())
                throw new ResponseStatusException(CONFLICT, "ORDER_VERSION_CHANGED");
            if (db.sql("SELECT id FROM payment_entry WHERE order_id=? AND kind='PAY' AND status='SUCCESS' LIMIT 1")
                    .param(id).query(Long.class).optional().isPresent())
                throw new ResponseStatusException(CONFLICT, "ALREADY_PAID");
            if (netPaid(id).signum() > 0) throw new ResponseStatusException(CONFLICT, "ALREADY_PAID");
            amount = initialAmount(row);
        } else if (CASE.equals(kind)) {
            if (input.caseId() == null)
                throw new ResponseStatusException(BAD_REQUEST, "CASE_REQUIRED");
            if (row.status() != OrderStatus.RETURNED && row.status() != OrderStatus.SETTLED)
                throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
            RentalCase item = lockDueCase(id, input.caseId());
            amount = item.outstanding();
            caseId = item.id();
        } else {
            if (row.status() != OrderStatus.RENTING && row.status() != OrderStatus.RETURNED)
                throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
            String frozenBill = billNo(id);
            if (input.billNo() != null && !input.billNo().equals(frozenBill))
                throw new ResponseStatusException(CONFLICT, "BILL_CHANGED");
            if (input.orderVersion() != null && input.orderVersion() != row.orderVersion())
                throw new ResponseStatusException(CONFLICT, "ORDER_VERSION_CHANGED");
            amount = due(payable(row), netPaid(id));
            billNo = frozenBill;
        }
        if (amount.signum() <= 0) throw new ResponseStatusException(BAD_REQUEST, "NOTHING_DUE");
        Instant now = clock.instant();
        Instant expires = now.plusSeconds(QR_TTL_SECONDS);
        db.sql("UPDATE payment_session SET status='CANCELLED' WHERE order_id=? AND user_id=? AND status='PENDING'")
                .params(id, userId).update();
        String token = UUID.randomUUID().toString().replace("-", "");
        db.sql("""
                INSERT INTO payment_session(order_id,user_id,kind,channel,amount,order_version,bill_no,case_id,
                                            qr_token,status,created_at,expires_at)
                VALUES (?,?,?,?,?,?,?,?,?,'PENDING',?,?)
                """).params(id, userId, kind, channel, amount.setScale(2, RoundingMode.HALF_UP),
                row.orderVersion(), billNo, caseId, token, Timestamp.from(now), Timestamp.from(expires)).update();
        long sessionId = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        return sessionView(sessionId, id, now);
    }

    private record SessionRow(long id, long orderId, long userId, String kind, String channel, BigDecimal amount,
                              Integer orderVersion, String billNo, Long caseId, String qrToken, String status,
                              Instant createdAt, Instant expiresAt) {}

    private record RentalCase(long id, String status, BigDecimal outstanding) {}

    /** 锁定仍待补款的租后事项，返回本次应补金额；非待补款状态或金额非正时拒绝。 */
    private RentalCase lockDueCase(long orderId, long caseId) {
        RentalCase item = db.sql("""
                SELECT id,status,outstanding FROM after_rental_case WHERE id=? AND order_id=? FOR UPDATE
                """).params(caseId, orderId).query((rs, n) -> new RentalCase(rs.getLong("id"),
                rs.getString("status"), rs.getBigDecimal("outstanding"))).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "CASE_NOT_FOUND"));
        if (!"DUE".equals(item.status()) || item.outstanding() == null || item.outstanding().signum() <= 0)
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        return item;
    }

    private SessionRow sessionRow(long sessionId) {
        return db.sql("""
                SELECT id,order_id,user_id,kind,channel,amount,order_version,bill_no,case_id,qr_token,status,
                       created_at,expires_at
                  FROM payment_session WHERE id=?
                """).param(sessionId).query((rs, n) -> new SessionRow(rs.getLong("id"), rs.getLong("order_id"),
                rs.getLong("user_id"), rs.getString("kind"), rs.getString("channel"), rs.getBigDecimal("amount"),
                rs.getObject("order_version", Integer.class), rs.getString("bill_no"),
                rs.getObject("case_id", Long.class), rs.getString("qr_token"),
                rs.getString("status"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("expires_at").toInstant())).optional().orElse(null);
    }

    private PaymentSession sessionView(long sessionId, long orderId, Instant now) {
        SessionRow s = sessionRow(sessionId);
        if (s == null || s.orderId() != orderId)
            throw new ResponseStatusException(NOT_FOUND, "PAYMENT_SESSION_NOT_FOUND");
        long remaining = Math.max(0, Duration.between(now, s.expiresAt()).getSeconds());
        return new PaymentSession(s.id(), s.orderId(), s.kind(), s.channel(), money(s.amount()), s.status(),
                s.qrToken(), qrPayload(s.channel(), s.qrToken()), s.orderVersion(), s.billNo(),
                s.createdAt(), s.expiresAt(), remaining);
    }

    private String validateSession(Long sessionId, String requestedChannel, Row row, long actorId,
                                   String kind, BigDecimal amount, Long caseId) {
        if (sessionId == null) return requestedChannel;
        if (requestedChannel == null)
            throw new ResponseStatusException(CONFLICT, "PAYMENT_SESSION_INVALID");
        SessionRow s = db.sql("""
                SELECT id,order_id,user_id,kind,channel,amount,order_version,bill_no,case_id,qr_token,status,
                       created_at,expires_at
                  FROM payment_session WHERE id=? AND order_id=? FOR UPDATE
                """).params(sessionId, row.id()).query((rs, n) -> new SessionRow(rs.getLong("id"),
                rs.getLong("order_id"), rs.getLong("user_id"), rs.getString("kind"), rs.getString("channel"),
                rs.getBigDecimal("amount"), rs.getObject("order_version", Integer.class), rs.getString("bill_no"),
                rs.getObject("case_id", Long.class), rs.getString("qr_token"), rs.getString("status"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("expires_at").toInstant())).optional().orElse(null);
        if (s == null || s.userId() != actorId || !s.kind().equals(kind) || !s.channel().equals(requestedChannel))
            throw new ResponseStatusException(CONFLICT, "PAYMENT_SESSION_INVALID");
        if (!java.util.Objects.equals(s.caseId(), caseId))
            throw new ResponseStatusException(CONFLICT, "PAYMENT_SESSION_INVALID");
        if (!"PENDING".equals(s.status())) {
            if ("EXPIRED".equals(s.status()))
                throw new ResponseStatusException(CONFLICT, "PAYMENT_QR_EXPIRED");
            throw new ResponseStatusException(CONFLICT, "PAYMENT_SESSION_INVALID");
        }
        Instant now = clock.instant();
        if (!s.expiresAt().isAfter(now)) {
            throw new ResponseStatusException(CONFLICT, "PAYMENT_QR_EXPIRED");
        }
        if (s.amount().compareTo(amount) != 0) {
            throw new ResponseStatusException(CONFLICT, "PAYMENT_AMOUNT_CHANGED");
        }
        if (s.orderVersion() != null && s.orderVersion() != row.orderVersion()) {
            throw new ResponseStatusException(CONFLICT, "ORDER_VERSION_CHANGED");
        }
        if (s.billNo() != null && !s.billNo().equals(billNo(row.id())))
            throw new ResponseStatusException(CONFLICT, "BILL_CHANGED");
        return s.channel();
    }

    private void markSessionPaid(Long sessionId, String businessKey) {
        if (sessionId == null) return;
        Long entryId = db.sql("SELECT id FROM payment_entry WHERE business_key=?")
                .param(businessKey).query(Long.class).optional().orElse(null);
        db.sql("""
                UPDATE payment_session SET status='PAID',paid_at=NOW(3),payment_entry_id=?
                 WHERE id=? AND status='PENDING'
                """).params(entryId, sessionId).update();
    }

    private static String normalizeChannel(String value) {
        if (value == null || value.isBlank())
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_PAYMENT_CHANNEL");
        String channel = value.strip().toUpperCase(Locale.ROOT);
        if (!PAYMENT_CHANNELS.contains(channel))
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_PAYMENT_CHANNEL");
        return channel;
    }

    private static String qrPayload(String channel, String token) {
        return switch (channel) {
            case "WECHAT" -> "weixin://wxpay/bizpayurl?pr=" + token;
            case "ALIPAY" -> "https://qr.alipay.com/bax" + token;
            case "UNIONPAY" -> "unionpay://qrpay?token=" + token;
            default -> "driveflow://mock-pay/" + token;
        };
    }

    /** 只重试已有的退款或解冻流水，成功后不新增记录。 */
    @Transactional
    public Ledger retry(UserView actor, long id, long entryId) {
        return retry(actor, id, entryId, UUID.randomUUID());
    }

    /** 带幂等键的退款/解押重试；同一键重放返回原结果，成功流水再重试也返回当前账目。 */
    @Transactional
    public Ledger retry(UserView actor, long id, long entryId, UUID key) {
        orders.requireVisible(id, actor, true);
        Row row = orders.lockForPayment(id, actor);
        if (actor.storeId() != null) {
            if (row.status() == OrderStatus.RETURNED || row.status() == OrderStatus.SETTLED) {
                if (actor.storeId() != row.returnStoreId())
                    throw new ResponseStatusException(NOT_FOUND, "ORDER_NOT_FOUND");
            } else if (row.status() == OrderStatus.CANCELLED || row.status() == OrderStatus.EXPIRED) {
                if (actor.storeId() != row.pickupStoreId())
                    throw new ResponseStatusException(NOT_FOUND, "ORDER_NOT_FOUND");
            }
        }
        long actorId = Long.parseLong(actor.id());
        return retries.execute(actorId, "POST /admin/orders/" + id + "/ledger/" + entryId + "/retry", key,
                Map.of("entryId", entryId), Ledger.class, () -> {
                    var entry = db.sql("SELECT kind,amount,status FROM payment_entry WHERE id=? AND order_id=?")
                            .params(entryId, id).query((rs, n) -> new Object[]{rs.getString("kind"),
                                    rs.getBigDecimal("amount"), rs.getString("status")})
                            .optional().orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "INVALID_ENTRY"));
                    String kind = (String) entry[0];
                    BigDecimal amount = (BigDecimal) entry[1];
                    if (!"REFUND".equals(kind) && !"RELEASE".equals(kind))
                        throw new ResponseStatusException(BAD_REQUEST, "NOT_RETRYABLE");
                    if ("SUCCESS".equals(entry[2])) return aggregate(row);
                    if (!"FAILED".equals(entry[2]))
                        throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                    int updated = db.sql("""
                            UPDATE payment_entry SET status='SUCCESS',failure_reason=NULL,succeeded_at=NOW(3)
                             WHERE id=? AND order_id=? AND status='FAILED'
                            """).params(entryId, id).update();
                    if (updated == 0) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                    if ("REFUND".equals(kind)) notifyChange(id, row.userId(), row.status().name(), actorId, actor.role(),
                            "REFUND_SUCCESS", "订单 " + row.orderNo() + " 退款 ¥" + money(amount)
                                    + " 重试成功，已按模拟渠道退回。");
                    else notifyChange(id, row.userId(), row.status().name(), actorId, actor.role(), "DEPOSIT_RELEASED",
                            "订单 " + row.orderNo() + " 押金解冻 ¥" + money(amount) + " 重试成功。");
                    return aggregate(row);
                });
    }

    /**
     * 交车前取消或过期释放：按净已付退款并解冻押金，失败留待处理流水以便原流水重试。
     * 由订单侧的取消、过期入口调用，本类不自行改动订单状态。
     */
    @Transactional
    public void refundOnClosed(long orderId, Long operatorId) {
        refundOnClosed(orderId, operatorId, false);
    }

    @Transactional
    public void refundOnClosed(long orderId, Long operatorId, boolean simulateFailure) {
        var info = db.sql("SELECT user_id,order_no,status FROM rental_order WHERE id=? FOR UPDATE")
                .param(orderId).query((rs, n) -> new Object[]{rs.getLong("user_id"), rs.getString("order_no"),
                        rs.getString("status")}).optional()
                .orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "INVALID_ORDER"));
        long owner = (Long) info[0];
        String orderNo = (String) info[1];
        String status = (String) info[2];
        long operator = operatorId == null ? owner : operatorId;
        BigDecimal net = netPaid(orderId);
        boolean hadRefund = succeeded(key(orderId, "REFUND"));
        BigDecimal frozenBefore = frozenDeposit(orderId);
        if (net.compareTo(BigDecimal.ZERO) > 0) {
            Long source = db.sql("""
                    SELECT id FROM payment_entry WHERE order_id=? AND status='SUCCESS'
                       AND kind IN ('PAY','SUPPLEMENT') ORDER BY id DESC LIMIT 1
                    """).param(orderId).query(Long.class).optional().orElse(null);
            record(orderId, key(orderId, "REFUND"), "REFUND", net, simulateFailure, source, billNo(orderId), null,
                    simulateFailure ? "模拟退款失败" : null, operator);
        }
        releaseDeposit(orderId, operator, simulateFailure);
        boolean refunded = net.compareTo(BigDecimal.ZERO) > 0 && !hadRefund;
        boolean released = frozenBefore.compareTo(BigDecimal.ZERO) > 0;
        if (refunded || released) {
            StringBuilder text = new StringBuilder("订单 " + orderNo + " 已关闭：");
            if (refunded) text.append("模拟退款 ¥").append(money(net)).append(simulateFailure ? " 失败，已留待重试。" : " 已按原支付渠道退回。");
            if (released) text.append("冻结押金 ¥").append(money(frozenBefore)).append(simulateFailure ? " 解冻失败，已留待重试。" : " 已办理解冻。");
            notifyChange(orderId, owner, status, null, "SYSTEM", "REFUND_SUCCESS", text.toString());
        }
    }

    /**
     * 结算时最终应付低于净已付：差额为负，由系统登记原路模拟退款。
     * 同一业务键只登记一笔；模拟失败时保留 FAILED 流水供原流水重试，不阻塞结算单与解押。
     */
    @Transactional
    public void refundOverpaid(Row row, long operatorId, boolean simulateFailure) {
        long orderId = row.id();
        BigDecimal net = netPaid(orderId);
        BigDecimal payable = payable(row);
        BigDecimal refundable = refundable(payable, net);
        if (refundable.signum() <= 0) return;
        String billNo = billNo(orderId);
        String refundKey = billNo != null ? orderId + ":BILL:" + billNo + ":REFUND" : key(orderId, "OVERPAID_REFUND");
        if (succeeded(refundKey)) return;
        Long source = db.sql("""
                SELECT id FROM payment_entry WHERE order_id=? AND status='SUCCESS'
                   AND kind IN ('PAY','SUPPLEMENT') ORDER BY id DESC LIMIT 1
                """).param(orderId).query(Long.class).optional().orElse(null);
        record(orderId, refundKey, "REFUND", refundable, simulateFailure, source, billNo, null,
                simulateFailure ? "模拟退款失败" : null, operatorId);
    }

    /** 差额结清后由结算入口调用：解冻全部成功冻结的押金。 */
    @Transactional
    public void releaseOnSettled(Row row, long operatorId) {
        releaseOnSettled(row, operatorId, false);
    }

    @Transactional
    public void releaseOnSettled(Row row, long operatorId, boolean simulateFailure) {
        releaseDeposit(row.id(), operatorId, simulateFailure);
    }

    /** 是否走过租金收银台；CASE_PAY、押金分录等租后/押金流水不改变历史房租结算口径。 */
    boolean hasEntries(long orderId) {
        return db.sql("SELECT 1 FROM payment_entry WHERE order_id=? AND kind IN ('PAY','SUPPLEMENT','REFUND') LIMIT 1")
                .param(orderId).query(Long.class).optional().isPresent();
    }

    /**
     * 新流程订单即使应付为零，也要先完成首付确认并冻结（或免押）两类押金。
     * 这些押金流水是零元单已进入收银台的凭据，不能因没有 PAY 行而把订单当成未开通收银台。
     */
    boolean hasPaidBasis(long orderId) {
        if (hasEntries(orderId)) return true;
        boolean vehicle = db.sql("""
                SELECT 1 FROM payment_entry
                 WHERE order_id=? AND deposit_type='VEHICLE' AND kind IN ('FREEZE','WAIVE') AND status='SUCCESS' LIMIT 1
                """).param(orderId).query(Long.class).optional().isPresent();
        boolean traffic = db.sql("""
                SELECT 1 FROM payment_entry
                 WHERE order_id=? AND deposit_type='TRAFFIC' AND kind='FREEZE' AND status='SUCCESS' LIMIT 1
                """).param(orderId).query(Long.class).optional().isPresent();
        return vehicle && traffic;
    }

    /** 净已付 = 成功付款与补款 − 成功退款，不含押金。 */
    BigDecimal netPaid(long orderId) {
        return db.sql("""
                SELECT COALESCE(SUM(CASE WHEN kind IN ('PAY','SUPPLEMENT') THEN amount ELSE 0 END),0)
                     - COALESCE(SUM(CASE WHEN kind='REFUND' THEN amount ELSE 0 END),0)
                  FROM payment_entry WHERE order_id=? AND status='SUCCESS'
                """).param(orderId).query(BigDecimal.class).single().setScale(2, RoundingMode.HALF_UP);
    }

    /** 最终应付 = 成交租金 + 异地费 + 冻结补收，与结算单口径一致，不含押金。 */
    static BigDecimal payable(Row row) {
        BigDecimal overdue = row.overdueAmount() == null ? BigDecimal.ZERO : row.overdueAmount();
        return row.rentAmount().add(row.relocationFee()).add(overdue).setScale(2, RoundingMode.HALF_UP);
    }

    /** 差额为正补收、为负退还，零表示两清。 */
    static BigDecimal due(BigDecimal payable, BigDecimal netPaid) {
        BigDecimal diff = payable.subtract(netPaid);
        return diff.compareTo(BigDecimal.ZERO) > 0 ? diff.setScale(2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
    }

    static BigDecimal refundable(BigDecimal payable, BigDecimal netPaid) {
        BigDecimal diff = netPaid.subtract(payable);
        return diff.compareTo(BigDecimal.ZERO) > 0 ? diff.setScale(2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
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

    /** 押金：车辆押金 2,000 元（符合模拟免押资格记免押、不冻结）；违章押金 500 元对所有订单冻结，不参与免押。 */
    private void freezeDeposit(Row row, long operatorId) {
        String gearbox = db.sql("SELECT gearbox FROM vehicle WHERE id=?")
                .param(row.vehicleId()).query(String.class).single();
        if (licenses.eligibility(row.userId(), row.startDate(), row.endDate(),
                DriverLicenseService.requiredClass(gearbox)).depositFreeEligible()) {
            record(row.id(), key(row.id(), "WAIVE:" + VEHICLE), "WAIVE", DEMO_DEPOSIT, false,
                    null, null, VEHICLE, null, operatorId);
        } else {
            record(row.id(), key(row.id(), "DEPOSIT:" + VEHICLE), "FREEZE", DEMO_DEPOSIT, false,
                    null, null, VEHICLE, null, operatorId);
        }
        if (TRAFFIC_DEPOSIT.compareTo(BigDecimal.ZERO) > 0) {
            record(row.id(), key(row.id(), "DEPOSIT:" + TRAFFIC), "FREEZE", TRAFFIC_DEPOSIT, false,
                    null, null, TRAFFIC, null, operatorId);
        }
    }

    private void releaseDeposit(long orderId, long operatorId, boolean simulateFailure) {
        var frozen = db.sql("""
                SELECT id,deposit_type FROM payment_entry
                 WHERE order_id=? AND kind='FREEZE' AND status='SUCCESS'
                """).params(orderId).query((rs, n) -> new Object[]{rs.getLong("id"), rs.getString("deposit_type")}).list();
        for (Object[] row : frozen) {
            String type = (String) row[1];
            String releaseKey = key(orderId, "RELEASE:" + type);
            if (succeeded(releaseKey)) continue;
            BigDecimal amount = db.sql("SELECT amount FROM payment_entry WHERE id=?")
                    .param((Long) row[0]).query(BigDecimal.class).single();
            // 租后事项已从该类型押金扣款的金额不再解冻，只释放剩余部分。
            BigDecimal deducted = db.sql("""
                    SELECT COALESCE(SUM(amount),0) FROM payment_entry
                     WHERE order_id=? AND deposit_type=? AND kind='DEDUCT' AND status='SUCCESS'
                    """).params(orderId, type).query(BigDecimal.class).single();
            BigDecimal remaining = amount.subtract(deducted).setScale(2, RoundingMode.HALF_UP);
            if (remaining.signum() > 0) {
                record(orderId, releaseKey, "RELEASE", remaining, simulateFailure, (Long) row[0], billNo(orderId), type,
                        simulateFailure ? "模拟解押失败" : null, operatorId);
            }
        }
    }

    private boolean succeeded(String businessKey) {
        return db.sql("SELECT 1 FROM payment_entry WHERE business_key=? AND status='SUCCESS' LIMIT 1")
                .param(businessKey).query(Long.class).optional().isPresent();
    }

    private Ledger aggregate(Row row) {
        BigDecimal net = netPaid(row.id());
        BigDecimal payable = payable(row);
        List<Entry> entries = db.sql("""
                SELECT id,business_key,kind,amount,status,source_entry_id,bill_no,failure_reason,
                       created_at,succeeded_at,channel
                  FROM payment_entry WHERE order_id=? ORDER BY id
                """).param(row.id())
                .query((rs, n) -> new Entry(rs.getLong("id"), rs.getString("business_key"), rs.getString("kind"),
                        money(rs.getBigDecimal("amount")), rs.getString("status"),
                        (Long) rs.getObject("source_entry_id"), rs.getString("bill_no"),
                        rs.getString("failure_reason"), text(rs.getTimestamp("created_at")),
                        text(rs.getTimestamp("succeeded_at")), rs.getString("channel")))
                .list();
        return new Ledger(Long.toString(row.id()), row.orderNo(), row.status().name(), row.orderVersion(), billNo(row.id()),
                money(payable), money(net), money(due(payable, net)), money(refundable(payable, net)),
                depositStatus(row.id()), money(frozenDeposit(row.id())), deposits(row.id()), entries, clock.instant());
    }

    /** 押金明细：按类型列出车辆押金与违章押金，免押单也单独成行。 */
    private List<Deposit> deposits(long orderId) {
        List<Deposit> result = new ArrayList<>();
        for (String type : List.of(VEHICLE, TRAFFIC)) {
            var line = db.sql("""
                    SELECT p.kind, GREATEST(p.amount - COALESCE((
                             SELECT SUM(d.amount) FROM payment_entry d
                              WHERE d.order_id=p.order_id AND d.deposit_type=p.deposit_type
                                AND d.kind='DEDUCT' AND d.status='SUCCESS'),0),0) AS amount
                      FROM payment_entry p
                     WHERE p.order_id=? AND p.deposit_type=? AND p.status='SUCCESS' AND p.kind IN ('FREEZE','WAIVE')
                     ORDER BY p.id LIMIT 1
                    """).params(orderId, type)
                    .query((rs, n) -> new Object[]{rs.getString("kind"), rs.getBigDecimal("amount")})
                    .optional();
            if (line.isEmpty()) continue;
            String status = db.sql("""
                    SELECT 1 FROM payment_entry WHERE order_id=? AND deposit_type=? AND kind='RELEASE' AND status='SUCCESS' LIMIT 1
                    """).params(orderId, type).query(Long.class).optional().isPresent()
                    ? "RELEASED" : "WAIVE".equals(line.get()[0]) ? "WAIVED" : "FROZEN";
            BigDecimal remaining = (BigDecimal) line.get()[1];
            if ("FROZEN".equals(status)) {
                if (remaining.signum() == 0) status = "DEDUCTED";
                else if (db.sql("SELECT id FROM payment_entry WHERE order_id=? AND deposit_type=? AND kind='RELEASE' AND status='FAILED' LIMIT 1")
                        .params(orderId, type).query(Long.class).optional().isPresent()) status = "RELEASE_FAILED";
                else if (db.sql("SELECT id FROM payment_entry WHERE order_id=? AND deposit_type=? AND kind='DEDUCT' AND status='SUCCESS' LIMIT 1")
                        .params(orderId, type).query(Long.class).optional().isPresent()) status = "PARTIALLY_DEDUCTED";
            }
            result.add(new Deposit(type, money(remaining), status));
        }
        return result;
    }

    private String depositStatus(long orderId) {
        var list = deposits(orderId);
        if (list.isEmpty()) return "NONE";
        if (list.stream().anyMatch(d -> "RELEASE_FAILED".equals(d.status()))) return "RELEASE_FAILED";
        if (list.stream().anyMatch(d -> "PARTIALLY_DEDUCTED".equals(d.status()))) return "PARTIALLY_DEDUCTED";
        if (list.stream().anyMatch(d -> "FROZEN".equals(d.status()))) return "FROZEN";
        if (list.stream().anyMatch(d -> "RELEASED".equals(d.status()))) return "RELEASED";
        if (list.stream().anyMatch(d -> "DEDUCTED".equals(d.status()))) return "DEDUCTED";
        return "WAIVED";
    }

    /** 仍处于冻结状态的押金合计；免押与已解冻不计。 */
    private BigDecimal frozenDeposit(long orderId) {
        return deposits(orderId).stream().filter(d -> List.of("FROZEN", "PARTIALLY_DEDUCTED", "RELEASE_FAILED").contains(d.status()))
                .map(d -> new BigDecimal(d.amount())).reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);
    }

    /** 同一业务键复用一条流水：已成功则保持不动，失败则改为成功，未建则新建。 */
    private void record(long orderId, String businessKey, String kind, BigDecimal amount, boolean failed,
                        Long source, String billNo, String depositType, String reason, long operatorId) {
        record(orderId, businessKey, kind, amount, failed, source, billNo, depositType, reason, operatorId, null);
    }

    private void record(long orderId, String businessKey, String kind, BigDecimal amount, boolean failed,
                        Long source, String billNo, String depositType, String reason, long operatorId,
                        String channel) {
        var existing = db.sql("SELECT id,status FROM payment_entry WHERE business_key=?")
                .param(businessKey).query((rs, n) -> new Object[]{rs.getLong("id"), rs.getString("status")})
                .optional();
        if (existing.isPresent()) {
            if ("SUCCESS".equals(existing.get()[1]) || failed) return;
            // 同一业务键的金额可能在失败后被合法重算（典型是提前退款降低冻结账单后的 BALANCE）。
            // 新的一次成功支付必须按本次服务端校验的金额入账，不能把旧失败金额直接“复活”。
            db.sql("""
                    UPDATE payment_entry SET status='SUCCESS',amount=?,failure_reason=NULL,succeeded_at=NOW(3),
                        channel=COALESCE(?,channel)
                     WHERE id=?
                    """).params(amount.setScale(2, RoundingMode.HALF_UP), channel, (Long) existing.get()[0]).update();
            return;
        }
        db.sql("""
                INSERT INTO payment_entry(order_id,business_key,kind,amount,status,deposit_type,source_entry_id,
                                          bill_no,failure_reason,operator_id,succeeded_at,channel)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """).params(orderId, businessKey, kind, amount.setScale(2, RoundingMode.HALF_UP),
                failed ? "FAILED" : "SUCCESS", depositType, source, billNo, reason, operatorId,
                failed ? null : Timestamp.from(clock.instant()), channel).update();
    }

    private static String key(long orderId, String stage) {
        return orderId + ":" + stage;
    }

    /** 付款/退款/解冻成功时在付款事务内登记一条系统事件和本人站内信。 */
    private void notifyChange(long orderId, long userId, String status, Long actorId, String role,
                              String action, String content) {
        long event = events.append(orderId, action, status, status, actorId, role, null,
                "{\"notice\":\"" + action + "\"}");
        messages.write(userId, event, content);
    }

    private static String money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String text(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant().toString();
    }

    /** 订单验收归还时冻结的账单号；未验收或旧单为空。 */
    private String billNo(long orderId) {
        return db.sql("SELECT bill_no FROM rental_order WHERE id=?").param(orderId).query(String.class).optional().orElse(null);
    }
}
