package com.driveflow.modules.order;

import com.driveflow.common.IdempotencyService;
import com.driveflow.modules.message.OrderNotifications;
import com.driveflow.modules.order.OrderData.*;
import com.driveflow.modules.pricing.BookingPricing;
import com.driveflow.modules.pricing.BookingPricing.Quote;
import com.driveflow.modules.pricing.PromotionPricing;
import com.driveflow.modules.trace.OrderEvents;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.license.DriverLicenseService;
import com.driveflow.modules.user.service.CouponWalletService;
import com.driveflow.modules.user.service.PointWalletService;
import com.driveflow.modules.workflow.ReservationWorkflow;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.driveflow.modules.order.OrderStatus.*;
import static org.springframework.http.HttpStatus.*;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class OrderService {
    private final OrderStore store;
    private final Availability availability;
    private final BookingPricing pricing;
    private final ReservationWorkflow workflow;
    private final OrderEvents events;
    private final OrderNotifications messages;
    private final IdempotencyService retries;
    private final DriverLicenseService licenses;
    private final OrderPaymentPort payments;
    private final PromotionPricing promotions;
    private final CouponWalletService coupons;
    private final PointWalletService points;
    private final JdbcClient db;
    private final ObjectMapper json;

    public OrderService(OrderStore store, Availability availability, BookingPricing pricing,
                        ReservationWorkflow workflow, OrderEvents events, OrderNotifications messages,
                        IdempotencyService retries, DriverLicenseService licenses, OrderPaymentPort payments,
                        PromotionPricing promotions, CouponWalletService coupons, PointWalletService points,
                        JdbcClient db, ObjectMapper json) {
        this.store = store;
        this.availability = availability;
        this.pricing = pricing;
        this.workflow = workflow;
        this.events = events;
        this.messages = messages;
        this.retries = retries;
        this.licenses = licenses;
        this.payments = payments;
        this.promotions = promotions;
        this.coupons = coupons;
        this.points = points;
        this.db = db;
        this.json = json;
    }

    public static class PriceChanged extends RuntimeException {
        public final Quote quote;
        PriceChanged(Quote quote) { this.quote = quote; }
    }

    /** 新单二选一：只能传一对日期或一对带偏移的时刻，混传、缺项均返回 400。 */
    private static void requireOneForm(LocalDate startDate, LocalDate endDate,
                                       OffsetDateTime startAt, OffsetDateTime endAt) {
        boolean anyTime = startAt != null || endAt != null;
        boolean anyDate = startDate != null || endDate != null;
        if (anyTime == anyDate) {
            throw new ResponseStatusException(BAD_REQUEST, anyTime ? "INVALID_TIME_RANGE" : "INVALID_DATES");
        }
        if (anyTime && (startAt == null || endAt == null)) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_TIME_RANGE");
        }
        if (!anyTime && (startDate == null || endDate == null)) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_DATES");
        }
    }

    private BookingPricing.Priced price(BookingPricing.Vehicle vehicle,
                                        LocalDate startDate, LocalDate endDate,
                                        OffsetDateTime startAt, OffsetDateTime endAt,
                                        Long pickupStoreId, Long returnStoreId, Long protectionPlanId, Long userId) {
        requireOneForm(startDate, endDate, startAt, endAt);
        if (startAt != null) {
            long current = pricing.location(vehicle.id());
            long pickup = pickupStoreId == null ? current : pickupStoreId;
            long destination = returnStoreId == null ? current : returnStoreId;
            availability.validateTime(startAt, endAt);
            availability.validateBusinessHours(pickup, startAt);
            availability.validateBusinessHours(destination, endAt);
            return pricing.routeAt(vehicle, startAt, endAt, pickup, destination, protectionPlanId, userId);
        }
        availability.validate(startDate, endDate);
        return pricing.route(vehicle, startDate, endDate, pickupStoreId, returnStoreId, protectionPlanId, userId);
    }

    public Quote quote(Dates input) {
        return quote(input, null);
    }

    public Quote quote(Dates input, Long userId) {
        var vehicle = pricing.lockVehicle(Long.parseLong(input.vehicleId()));
        Quote base = price(vehicle, input.startDate(), input.endDate(), input.startAt(), input.endAt(),
                input.pickupStoreId(), input.returnStoreId(), input.protectionPlanId(), userId).quote();
        return withPromotions(base, input.packageCode(), input.couponCode(), userId, input.usePoints());
    }

    private Quote withPromotions(Quote base, String packageCode, String couponCode, Long userId, boolean usePoints) {
        String code = couponCode == null || couponCode.isBlank() ? null : couponCode.strip();
        if (code != null && userId == null) throw new ResponseStatusException(FORBIDDEN, "COUPON_NOT_ELIGIBLE");
        Quote quote = promotions.applyForOrder(base, packageCode,
                code == null ? List.of() : coupons.eligibleCouponCodes(userId), code);
        if (!usePoints) return quote;
        if (userId == null) throw new ResponseStatusException(FORBIDDEN, "POINTS_NOT_ELIGIBLE");
        return PromotionPricing.applyPoints(quote, points.available(userId));
    }

    public Order book(UserView actor, UUID key, Booking input) {
        if (!"USER".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        long userId = Long.parseLong(actor.id());
        return retries.execute(userId, "POST /orders", key, input, Order.class, () -> {
            var vehicle = pricing.lockVehicle(Long.parseLong(input.vehicleId()));
            if (input.usePoints()) points.lock(userId);
            requireOneForm(input.startDate(), input.endDate(), input.startAt(), input.endAt());
            boolean timed = input.startAt() != null;
            // UC02：提交预约前即校验本人驾驶资格，有效期覆盖新单全租期，准驾车型按车辆挡位判定。
            LocalDate licenseFrom = timed
                    ? input.startAt().atZoneSameInstant(Availability.ZONE).toLocalDate()
                    : input.startDate();
            LocalDate licenseThrough = timed
                    ? input.endAt().atZoneSameInstant(Availability.ZONE).toLocalDate()
                    : input.endDate();
            String gearbox = db.sql("SELECT gearbox FROM vehicle WHERE id=?")
                    .param(vehicle.id()).query(String.class).single();
            licenses.requireEligible(userId, licenseFrom, licenseThrough, DriverLicenseService.requiredClass(gearbox));
            long current = pricing.location(vehicle.id());
            Long destination = input.returnStoreId() == null ? (timed ? current : null) : input.returnStoreId();
            if (timed) {
                Instant startAt = input.startAt().toInstant(), endAt = input.endAt().toInstant();
                if (!availability.blockedAt(List.of(vehicle.id()), startAt, endAt, destination).isEmpty()) {
                    throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
                }
            } else if (!availability.blocked(List.of(vehicle.id()), input.startDate(), input.endDate(), destination).isEmpty()) {
                throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
            }
            var priced = price(vehicle, input.startDate(), input.endDate(), input.startAt(), input.endAt(),
                    input.pickupStoreId(), input.returnStoreId(), input.protectionPlanId(), userId);
            String couponCode = input.couponCode() == null || input.couponCode().isBlank()
                    ? null : input.couponCode().strip();
            promotions.lockPackage(input.packageCode());
            Quote quote = withPromotions(priced.quote(), input.packageCode(), couponCode, userId, input.usePoints());
            if (!quote.quoteFingerprint().equals(input.quoteFingerprint())) {
                throw new PriceChanged(quote);
            }
            String number = UUID.randomUUID().toString().replace("-", "");
            LocalDate startDate = input.startDate();
            LocalDate endDate = input.endDate();
            Instant startAt = null, endAt = null;
            if (timed) {
                startAt = input.startAt().toInstant();
                endAt = input.endAt().toInstant();
                startDate = startAt.atZone(Availability.ZONE).toLocalDate();
                endDate = endAt.atZone(Availability.ZONE).toLocalDate();
            }
            if (timed) requireDriver(userId, vehicle.id(), endDate);
            var row = store.insert(number, userId, vehicle, startDate, endDate, startAt, endAt,
                    new BookingPricing.Priced(priced.pricingId(), quote), workflow.start(number), couponCode);
            if (couponCode != null) {
                coupons.hold(userId, row.id(), couponCode);
                // hold 锁住券及规则，按锁定后的规则再校验成交指纹。
                Quote held = promotions.applyForOrder(priced.quote(), input.packageCode(),
                        List.of(couponCode), couponCode);
                if (input.usePoints()) held = PromotionPricing.applyPoints(held, points.available(userId));
                if (!held.quoteFingerprint().equals(quote.quoteFingerprint())) throw new PriceChanged(held);
            }
            if (quote.usedPoints() != null && quote.usedPoints() > 0) {
                points.hold(userId, row.id(), quote.usedPoints(), quote.pointsDiscount());
            }
            events.append(row.id(), "SUBMIT", null, PENDING.name(), userId, actor.role(), null,
                    store.encode(Map.of("orderNo", number, "quote", quote, "model", vehicle.model())));
            return store.view(row, false);
        });
    }

    boolean eligibleDriver(long user, String gear, LocalDate through) {
        return ("AUTO".equals(gear) || "MANUAL".equals(gear))
                && licenses.eligibility(user, through, DriverLicenseService.requiredClass(gear)).eligible();
    }

    void requireDriver(long user, long vehicle, LocalDate through) {
        String gear = db.sql("SELECT gearbox FROM vehicle WHERE id=?").param(vehicle).query(String.class).single();
        if (!eligibleDriver(user, gear, through)) throw new ResponseStatusException(CONFLICT, "LICENSE_REQUIRED");
    }

    public void notifyOrder(Row row, UserView actor, String action, String note, Map<String, ?> details) {
        long event = events.append(row.id(), action, row.status().name(), row.status().name(),
                Long.valueOf(actor.id()), actor.role(), note, store.encode(details));
        messages.write(row.userId(), event, "订单 " + row.orderNo() + " " + note);
        db.sql("SELECT id FROM user_account WHERE role='ADMIN' AND status='ACTIVE' AND (store_id IS NULL OR store_id IN (?,?))")
                .params(row.pickupStoreId(), row.returnStoreId()).query(Long.class).list()
                .forEach(admin -> messages.write(admin, event, "订单 " + row.orderNo() + " " + note));
    }

    public void notifyFailedFunds(Row row, UserView actor) {
        if (db.sql("SELECT id FROM payment_entry WHERE order_id=? AND kind IN ('REFUND','RELEASE') AND status='FAILED' LIMIT 1")
                .param(row.id()).query(Long.class).optional().isPresent())
            notifyOrder(row, actor, "FUNDS_PENDING", "退款或解押未完成，请门店在资金流水中重试", Map.of("orderNo", row.orderNo()));
    }

    public void notifyMaintenance(Row returned, UserView actor) {
        var affected = db.sql("""
                SELECT id FROM rental_order WHERE vehicle_id=? AND id<>? AND status IN ('PENDING','APPROVED')
                ORDER BY id FOR UPDATE
                """).params(returned.vehicleId(), returned.id()).query(Long.class).list();
        for (long id : affected) {
            Row next = store.find(id, true);
            notifyOrder(next, actor, "VEHICLE_REPAIR", "车辆送修，请联系门店安排免费换车、改期或取消退款",
                    Map.of("vehicleId", returned.vehicleId()));
        }
    }

    public boolean legacyCashier(long id) {
        return db.sql("SELECT legacy_cashier FROM rental_order WHERE id=?").param(id).query(Boolean.class).single();
    }

    public java.util.Optional<Instant> validReturnTime(Row row) {
        return db.sql("""
                SELECT store_id,submitted_vehicle,submitted_version,submitted_at FROM self_handover
                WHERE order_id=? AND kind='RETURN' AND status='PENDING_REVIEW' FOR UPDATE
                """).param(row.id()).query((rs, i) -> {
            if (rs.getLong(1) != row.returnStoreId() || rs.getLong(2) != row.vehicleId()
                    || rs.getObject(3) == null || rs.getInt(3) != row.orderVersion())
                throw new ResponseStatusException(CONFLICT, "RETURN_EVIDENCE_CHANGED");
            return rs.getTimestamp(4).toInstant();
        }).optional();
    }

    void requireNoPendingReturn(long id) {
        if (db.sql("SELECT id FROM self_handover WHERE order_id=? AND kind='RETURN' AND status='PENDING_REVIEW' LIMIT 1")
                .param(id).query(Long.class).optional().isPresent())
            throw new ResponseStatusException(CONFLICT, "SELF_RETURN_PENDING");
    }

    public Row requireVisible(long id, UserView actor, boolean admin) {
        if (admin) requireAdmin(actor);
        var row = store.find(id, false);
        if ((!admin && row.userId() != Long.parseLong(actor.id())) ||
                (admin && actor.storeId() != null && actor.storeId() != row.pickupStoreId()
                        && actor.storeId() != row.returnStoreId())) {
            throw new ResponseStatusException(NOT_FOUND, "ORDER_NOT_FOUND");
        }
        return row;
    }

    /** 自助取还只允许订单本人操作；调用方仍须在同一事务内完成状态与材料校验。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Row lockForSelfService(long id, UserView actor) {
        if (!"USER".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        var row = lock(id);
        if (row.userId() != Long.parseLong(actor.id())) throw new ResponseStatusException(NOT_FOUND, "ORDER_NOT_FOUND");
        return row;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void requireReturnMileage(long id, int mileageKm) {
        int previous = db.sql("""
                SELECT mileage_km FROM handover
                 WHERE order_id=? AND (kind='OUT' OR (kind='SWAP' AND swap_change_id IS NOT NULL))
                 ORDER BY id DESC LIMIT 1
                """).param(id).query(Integer.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "INVALID_STATE"));
        if (mileageKm < previous) throw new ResponseStatusException(BAD_REQUEST, "MILEAGE_BACKWARD");
    }

    public Row lockForPayment(long id, UserView actor) {
        Row row = lock(id);
        if ("ADMIN".equals(actor.role())) {
            if (actor.storeId() != null && actor.storeId() != row.pickupStoreId()
                    && actor.storeId() != row.returnStoreId()) {
                throw new ResponseStatusException(NOT_FOUND, "ORDER_NOT_FOUND");
            }
        } else if (row.userId() != Long.parseLong(actor.id())) {
            throw new ResponseStatusException(NOT_FOUND, "ORDER_NOT_FOUND");
        }
        if (row.status() == APPROVED) {
            requireActive(row, CANCELLED);
            if ("MAINTENANCE".equals(pricing.lockVehicle(row.vehicleId()).status()))
                throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        }
        return row;
    }

    private static void requireAdmin(UserView actor) {
        if (!"ADMIN".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
    }

    public Order detail(long id, UserView actor, boolean admin) {
        return store.view(requireVisible(id, actor, admin), true);
    }

    public Page<Order> list(UserView actor, boolean admin, OrderStatus status, String number, int page, int size) {
        if (admin) requireAdmin(actor);
        return store.list(admin ? null : Long.valueOf(actor.id()), actor.storeId(), status, number, page, size);
    }

    Row lock(long id) {
        return lock(id, null);
    }

    Row lock(long id, Long replacement) {
        long current = store.vehicleId(id);
        if (replacement != null && replacement != current) {
            pricing.lockVehicle(Math.min(current, replacement));
            pricing.lockVehicle(Math.max(current, replacement));
        } else {
            pricing.lockVehicle(current);
        }
        Row row = store.find(id, true);
        if (row.vehicleId() != current) throw new ResponseStatusException(CONFLICT, "ORDER_VERSION_CHANGED");
        return row;
    }

    private static String reason(String value, boolean required) {
        String text = value == null ? "" : value.strip();
        if ((required && text.isBlank()) || text.length() > 300) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_REASON");
        }
        return text.isEmpty() ? null : text;
    }

    public Order decide(long id, UserView actor, UUID key, Review review) {
        requireAdmin(actor);
        // 幂等重放不能再走 supplier 内的授权；门店调动后必须按当前门店范围拒绝旧结果。
        var visible = store.find(id, false);
        actor.requireStore(visible.pickupStoreId());
        boolean approve = review.decision() == Decision.APPROVE;
        String reason = reason(review.reason(), !approve);
        return retries.execute(Long.parseLong(actor.id()), "POST /admin/orders/" + id + "/decision", key,
                review, Order.class, () -> {
                    var row = lock(id);
                    actor.requireStore(row.pickupStoreId());
                    var next = approve ? APPROVED : REJECTED;
                    requireActive(row, next);
                    workflow.decide(row.processId(), actor.id(), review.decision().name());
                    return change(row, actor, next, review.decision().name(), reason, approve ? "已通过" : "已拒绝");
                });
    }

    public Order cancel(long id, UserView actor, boolean admin, UUID key, Cancellation input) {
        var visible = requireVisible(id, actor, admin);
        if (admin) actor.requireStore(visible.pickupStoreId());
        var route = "POST " + (admin ? "/admin" : "") + "/orders/" + id + "/cancel";
        String reason = reason(input.reason(), true);
        return retries.execute(Long.parseLong(actor.id()), route, key, input, Order.class, () -> {
            var row = lock(id);
            if (admin) actor.requireStore(row.pickupStoreId());
            requireActive(row, CANCELLED);
            if (row.status() == PENDING) workflow.terminate(row.processId(), "CANCELLED");
            return change(row, actor, CANCELLED, "CANCEL", reason, "已取消", Boolean.TRUE.equals(input.simulateRefundFailure()));
        });
    }

    private void requireActive(Row row, OrderStatus next) {
        row.status().requireNext(next);
        if (row.startAt() != null) {
            if (!availability.now().isBefore(Availability.pickupDeadline(row.startAt(), row.endAt()))) {
                throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
            }
            return;
        }
        if (row.startDate().isBefore(availability.today())) {
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        }
    }

    private Order change(Row row, UserView actor, OrderStatus next, String action, String reason, String result) {
        return change(row, actor, next, action, reason, result, false);
    }

    private Order change(Row row, UserView actor, OrderStatus next, String action, String reason, String result, boolean simulateRefundFailure) {
        if (row.couponCode() != null && (next == CANCELLED || next == EXPIRED || next == REJECTED)) {
            coupons.release(row.id());
        }
        if (next == CANCELLED || next == EXPIRED || next == REJECTED) points.release(row.id());
        if (next == CANCELLED || next == EXPIRED) {
            // 交车前取消或过期：调用收银台按净已付退款并解冻押金；待处理的改单/续租申请一并失效。
            payments.refundOnClosed(row.id(), actor == null ? row.userId() : Long.parseLong(actor.id()), simulateRefundFailure);
            if (simulateRefundFailure) notifyFailedFunds(row, actor);
            db.sql("UPDATE order_change SET status='CANCELLED',decided_at=NOW(3) WHERE order_id=? AND status='PENDING'")
                    .param(row.id()).update();
        }
        store.transition(row, next);
        long event = events.append(row.id(), action, row.status().name(), next.name(),
                actor == null ? null : Long.valueOf(actor.id()), actor == null ? "SYSTEM" : actor.role(), reason,
                store.encode(Map.of("orderNo", row.orderNo(), "instanceId", row.processId())));
        // 与用户时间轴保持一致，审批通过的内部意见仅供管理员查看。
        String suffix = reason != null && (next == REJECTED || next == CANCELLED) ? "，" + reason : "";
        messages.write(row.userId(), event, "预约 " + row.orderNo() + " " + result + suffix);
        return store.view(store.find(row.id(), false), false);
    }

    public void expire(long id) {
        var row = lock(id);
        if (row.status() != PENDING && row.status() != APPROVED) return;
        boolean due = row.startAt() != null
                ? !availability.now().isBefore(Availability.pickupDeadline(row.startAt(), row.endAt()))
                : row.startDate().isBefore(availability.today());
        if (!due) return;
        if (row.status() == PENDING) workflow.terminate(row.processId(), "EXPIRED");
        change(row, null, EXPIRED, "EXPIRE", null, "已过期");
    }

    // D 在同一事务内持锁核对凭证与费用，再调用履约入口。异常须向外抛出。
    @Transactional(propagation = Propagation.MANDATORY)
    public Row lockForHandover(long id, UserView actor) {
        requireAdmin(actor);
        var row = lock(id);
        actor.requireStore(row.status() == APPROVED ? row.pickupStoreId() : row.returnStoreId());
        return row;
    }

    /** 工单等关联记录先锁车辆/订单，再锁子记录，统一并发加锁顺序。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Row lockForServiceRequest(long id) {
        return lock(id);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void fulfill(long id, UserView actor, OrderStatus next, BigDecimal overdue, Map<String, ?> evidence) {
        // 门店/总部经办沿用原校验；自助取车（OWNER 触发 RENTING）允许订单本人，资格、付款、押金与库存校验不变。
        Row row;
        if ("ADMIN".equals(actor.role())) {
            row = lockForHandover(id, actor);
        } else if (next == OrderStatus.RENTING) {
            row = lockForSelfService(id, actor);
        } else {
            throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        }
        row.status().requireNext(next);
        BigDecimal earlyReturnRefund = BigDecimal.ZERO.setScale(2);
        Map<String, Object> eventEvidence = new LinkedHashMap<>(evidence);
        String action = switch (next) {
            case RENTING -> {
                Instant now = availability.now();
                boolean pickupWindow = row.startAt() != null
                        ? Availability.withinPickupWindow(row.startAt(), row.endAt(), now)
                        : row.startDate().equals(availability.today());
                // 提前出车不能抢占更早一笔尚未完成的预约；正常的相邻订单仍须等待前单出车、归还或释放。
                boolean earlierActiveClaim = row.startAt() != null && db.sql("""
                        SELECT EXISTS(
                          SELECT 1 FROM rental_order o
                           WHERE o.vehicle_id=? AND o.id<>? AND o.status IN ('PENDING','APPROVED')
                             AND o.start_at IS NOT NULL AND o.start_at < ?
                             AND ? < LEAST(DATE_ADD(o.start_at, INTERVAL 2 HOUR), o.end_at))
                        """).params(row.vehicleId(), row.id(), Timestamp.from(row.startAt()), Timestamp.from(now))
                        .query(Boolean.class).single();
                boolean previousSettledInPrep = row.startAt() == null || db.sql("""
                        SELECT EXISTS(
                          SELECT 1 FROM rental_order o
                            JOIN handover h ON h.order_id=o.id AND h.kind='IN'
                            JOIN pricing_version p ON p.id=o.pricing_id
                           WHERE o.vehicle_id=? AND o.id<>? AND o.status IN ('RETURNED','SETTLED')
                             AND h.accepted_at IS NOT NULL
                             AND DATE_ADD(h.accepted_at, INTERVAL p.prep_minutes MINUTE) > ?)
                        """).params(row.vehicleId(), row.id(), java.sql.Timestamp.from(now)).query(Boolean.class).single() == false;
                if (pricing.location(row.vehicleId()) != row.pickupStoreId()
                        || !"LISTED".equals(pricing.lockVehicle(row.vehicleId()).status())
                        || !pickupWindow || earlierActiveClaim || !previousSettledInPrep || !db.sql("""
                        SELECT id FROM rental_order WHERE vehicle_id=? AND status='RENTING' FOR UPDATE
                        """).param(row.vehicleId()).query(Long.class).list().isEmpty()) {
                    throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                }
                // 历史自然日旧单由 V27 迁移标记豁免；其余新单（含新的自然日订单）交车前统一校验驾驶资格。
                boolean legacyNaturalDay = row.startAt() == null && db.sql(
                                "SELECT license_check_exempt FROM rental_order WHERE id=?")
                        .param(row.id()).query(Boolean.class).single();
                if (!legacyNaturalDay) {
                    // 重新核对完整租期（含生效日与到期日）；时分单还要满足已付首款及押金条件。
                    LocalDate licenseFrom = row.startAt() != null
                            ? row.startAt().atZone(Availability.ZONE).toLocalDate() : row.startDate();
                    LocalDate licenseThrough = row.endAt() != null
                            ? row.endAt().atZone(Availability.ZONE).toLocalDate() : row.endDate();
                    String gearbox = db.sql("SELECT gearbox FROM vehicle WHERE id=?")
                            .param(row.vehicleId()).query(String.class).single();
                    if (!licenses.eligibility(row.userId(), licenseFrom, licenseThrough,
                            DriverLicenseService.requiredClass(gearbox)).eligible()) {
                        throw new ResponseStatusException(CONFLICT, "LICENSE_REQUIRED");
                    }
                }
                // V30 的支付兼容和 V27 的资格豁免独立判断。
                if ((row.startAt() != null || !legacyCashier(id)) && !payments.paidAndDeposited(id)) {
                    throw new ResponseStatusException(CONFLICT, "PAYMENT_REQUIRED");
                }
                yield "CHECKOUT";
            }
            case RETURNED -> {
                if (overdue == null || overdue.signum() < 0 || overdue.scale() > 2)
                    throw new ResponseStatusException(BAD_REQUEST, "INVALID_AMOUNT");
                BigDecimal rentAmount = row.rentAmount();
                if (hasEvent(id, "EARLY_REFUND_REQUEST") && evidence.get("billCutoff") instanceof String cutoff) {
                    EarlyAdjustment adjustment = earlyReturnAdjustment(row, Instant.parse(cutoff));
                    if (adjustment != null && adjustment.refundAmount().signum() > 0) {
                        rentAmount = adjustment.rentAmount();
                        earlyReturnRefund = adjustment.refundAmount();
                        eventEvidence.put("originalRentAmount", adjustment.originalRentAmount().toPlainString());
                        eventEvidence.put("earlyReturnRefund", earlyReturnRefund.toPlainString());
                    }
                }
                db.sql("UPDATE rental_order SET overdue_amount=?, rent_amount=? WHERE id=?")
                        .params(overdue, rentAmount, id).update();
                freezeBill(id, row, overdue, rentAmount, earlyReturnRefund);
                yield "RETURN";
            }
            case SETTLED -> "SETTLE";
            default -> throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        };
        store.transition(row, next);
        if (next == RENTING) {
            // 一旦出车，尚未生效的取车前改单与换车申请不得再覆盖新状态。
            db.sql("""
                    UPDATE order_change SET status='CANCELLED',decided_at=NOW(3)
                     WHERE order_id=? AND status='PENDING' AND kind IN ('MODIFY','SWAP')
                    """).param(id).update();
        }
        if (next == RETURNED) {
            db.sql("""
                    UPDATE order_change SET status='CANCELLED',decided_at=NOW(3)
                     WHERE order_id=? AND status='PENDING'
                    """).param(id).update();
        }
        long event = events.append(id, action, row.status().name(), next.name(), Long.valueOf(actor.id()),
                actor.role(), null, store.encode(eventEvidence));
        if (next == RETURNED && earlyReturnRefund.signum() > 0) {
            messages.write(row.userId(), event, "订单 " + row.orderNo() + " 提前还车退款 ¥"
                    + earlyReturnRefund.toPlainString() + " 已计入待退差额，结算时原路退回。");
        }
        if (next == SETTLED) {
            points.redeem(id);
            if (row.couponCode() != null) coupons.redeem(row.id());
            messages.write(row.userId(), event, "订单 " + row.orderNo() + " 已结算");
        }
    }

    /**
     * T18：门店验收归还时冻结最终账单（只冻结一次），生成唯一账单号与应收/净已付/待补待退快照。
     * 冻结后金额不随后续调价改变；历史已验收旧单不回填。
     */
    private void freezeBill(long id, Row row, BigDecimal overdue, BigDecimal rentAmount, BigDecimal earlyReturnRefund) {
        String existing = db.sql("SELECT bill_no FROM rental_order WHERE id=?").param(id).query(String.class).optional().orElse(null);
        if (existing != null) return;
        String billNo = "BILL-" + row.orderNo();
        Map<String, Object> snapshot = billSnapshot(row, overdue, rentAmount, earlyReturnRefund,
                availability.now().toString());
        db.sql("UPDATE rental_order SET bill_no=?,final_bill_snapshot=?,bill_frozen_at=NOW(3) WHERE id=?")
                .params(billNo, store.encode(snapshot), id).update();
    }

    private Map<String, Object> billSnapshot(Row row, BigDecimal overdue, BigDecimal rentAmount,
                                             BigDecimal earlyReturnRefund, String frozenAt) {
        BigDecimal net = payments.netPaid(row.id());
        BigDecimal receivable = rentAmount.add(row.relocationFee()).add(overdue).setScale(2, RoundingMode.HALF_UP);
        BigDecimal outstandingPayment = receivable.subtract(net).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        BigDecimal outstandingRefund = net.subtract(receivable).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("billNo", "BILL-" + row.orderNo());
        snapshot.put("rentAmount", rentAmount);
        snapshot.put("relocationFee", row.relocationFee());
        snapshot.put("overdueAmount", overdue);
        snapshot.put("receivable", receivable);
        snapshot.put("netPaid", net);
        snapshot.put("outstandingPayment", outstandingPayment);
        snapshot.put("outstandingRefund", outstandingRefund);
        snapshot.put("pricingId", row.pricingId());
        snapshot.put("frozenAt", frozenAt);
        if (earlyReturnRefund != null && earlyReturnRefund.signum() > 0) {
            snapshot.put("originalRentAmount", row.rentAmount());
            snapshot.put("earlyReturnRefund", earlyReturnRefund);
            snapshot.put("earlyReturnAdjustedAt", availability.now().toString());
        }
        return snapshot;
    }

    private record EarlyAdjustment(BigDecimal originalRentAmount, BigDecimal rentAmount, BigDecimal refundAmount,
                                   Instant actualReturnAt) {}
    private record RenewalPeriod(Instant oldEnd, Instant newEnd, String oldQuoteSnapshot) {}

    private boolean hasEvent(long orderId, String action) {
        return db.sql("SELECT 1 FROM order_event WHERE order_id=? AND action=? LIMIT 1")
                .params(orderId, action).query(Long.class).optional().isPresent();
    }

    /** 实际归还早于约定时才重算；重新计算更贵的极端情况封顶原租金，保证提前还车不增加应收。 */
    private EarlyAdjustment earlyReturnAdjustment(Row row, Instant actualReturn) {
        boolean early = row.startAt() != null
                ? actualReturn.isBefore(row.endAt())
                : actualReturn.atZone(Availability.ZONE).toLocalDate().isBefore(row.endDate());
        if (!early) return null;
        Quote original = readQuote(row.quoteSnapshot());
        List<RenewalPeriod> renewals = row.startAt() == null ? List.of() : approvedRenewals(row.id());
        BigDecimal recalculatedRent;
        if (renewals.isEmpty()) {
            Quote recalculated = row.startAt() != null
                    ? pricing.earlyReturnQuote(original, row.startAt(), actualReturn, row.relocationFee())
                    : pricing.earlyReturnQuote(original, row.startDate(),
                    actualReturn.atZone(Availability.ZONE).toLocalDate(), row.relocationFee());
            recalculatedRent = new BigDecimal(recalculated.total()).subtract(row.relocationFee());
        } else {
            // 续租后的快照是各段合并值。重算必须回到续租前的首段报价并分别计算每个新增时段，
            // 否则实际总天数跨过长租门槛时会把更高折扣追溯套到已履行的首段。
            Quote initial = readQuote(renewals.get(0).oldQuoteSnapshot());
            Instant firstRenewalStart = renewals.get(0).oldEnd();
            if (actualReturn.isBefore(firstRenewalStart)) {
                Quote recalculated = pricing.earlyReturnQuote(initial, row.startAt(), actualReturn,
                        row.relocationFee());
                recalculatedRent = new BigDecimal(recalculated.total()).subtract(row.relocationFee());
            } else {
                recalculatedRent = new BigDecimal(initial.total())
                        .subtract(new BigDecimal(initial.relocationFee()));
                for (RenewalPeriod renewal : renewals) {
                    if (!actualReturn.isAfter(renewal.oldEnd())) continue;
                    Instant usedEnd = actualReturn.isBefore(renewal.newEnd()) ? actualReturn : renewal.newEnd();
                    Quote part = pricing.earlyRenewalQuote(initial, renewal.oldEnd(), usedEnd);
                    recalculatedRent = recalculatedRent.add(new BigDecimal(part.total()));
                }
            }
        }
        BigDecimal newRent = recalculatedRent.max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        BigDecimal originalRent = row.rentAmount().setScale(2, RoundingMode.HALF_UP);
        BigDecimal actualRent = newRent.min(originalRent);
        return new EarlyAdjustment(originalRent, actualRent,
                originalRent.subtract(actualRent).setScale(2, RoundingMode.HALF_UP), actualReturn);
    }

    /** 已生效的续租逐笔记录新增时段；old_end_at 是新时段的起点，首条 old_quote_snapshot 是续租前首段报价。 */
    private List<RenewalPeriod> approvedRenewals(long orderId) {
        return db.sql("""
                SELECT old_end_at,new_end_at,old_quote_snapshot
                  FROM order_change
                 WHERE order_id=? AND kind='EXTEND' AND status='APPROVED'
                 ORDER BY id
                """).param(orderId).query((rs, n) -> new RenewalPeriod(
                        rs.getTimestamp("old_end_at").toInstant(),
                        rs.getTimestamp("new_end_at").toInstant(),
                        rs.getString("old_quote_snapshot"))).list();
    }

    private Quote readQuote(String raw) {
        try {
            return json.readValue(raw, Quote.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("报价快照无效", e);
        }
    }

    /** 归还后、结算前按用户申请更新租金与冻结账单快照；只降低应收，资金流水留给结算原路退款。 */
    private void applyEarlyReturnChange(Row row, EarlyAdjustment adjustment) {
        BigDecimal overdue = row.overdueAmount() == null ? BigDecimal.ZERO.setScale(2) : row.overdueAmount();
        String frozenAt = db.sql("SELECT final_bill_snapshot->>'$.frozenAt' FROM rental_order WHERE id=?")
                .param(row.id()).query(String.class).optional().orElse(availability.now().toString());
        Map<String, Object> snapshot = billSnapshot(row, overdue, adjustment.rentAmount(),
                adjustment.refundAmount(), frozenAt);
        db.sql("UPDATE rental_order SET rent_amount=?,final_bill_snapshot=? WHERE id=?")
                .params(adjustment.rentAmount(), store.encode(snapshot), row.id()).update();
    }

    /**
     * 用户申请提前还车退款：在租时登记申请，归还时自动重算；已归还待结算时立即重算并更新待退差额。
     * 真正的原路退款沿用结算退款流水，失败由门店按原流水重试。
     */
    @Transactional
    public EarlyReturnRefund earlyReturnRefund(UserView actor, long id, UUID key) {
        if (actor == null || !"USER".equals(actor.role()))
            throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        long userId = Long.parseLong(actor.id());
        requireVisible(id, actor, false);
        return retries.execute(userId, "POST /orders/" + id + "/early-return-refund", key, Map.of(),
                EarlyReturnRefund.class, () -> {
                    Row row = lockForSelfService(id, actor);
                    if (row.status() == RENTING) {
                        Instant now = availability.now();
                        EarlyAdjustment adjustment = earlyReturnAdjustment(row, now);
                        if (adjustment == null)
                            throw new ResponseStatusException(CONFLICT, "NOT_EARLY");
                        recordEarlyRefundRequest(row, actor, now, adjustment);
                        String text = adjustment.refundAmount().signum() > 0
                                ? "已登记提前还车退款申请。按当前时刻测算预计可退 ¥"
                                + adjustment.refundAmount().toPlainString() + "；实际以归还时刻重算为准，验收后结算时原路退回。"
                                : "已登记提前还车退款申请。按当前时刻测算暂无可退差额；实际以归还时刻为准。";
                        return new EarlyReturnRefund(Long.toString(id), true, false,
                                adjustment.originalRentAmount().toPlainString(),
                                adjustment.rentAmount().toPlainString(), adjustment.refundAmount().toPlainString(),
                                null, text);
                    }
                    if (row.status() != RETURNED)
                        throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                    var done = db.sql("""
                            SELECT final_bill_snapshot->>'$.originalRentAmount' AS original_rent,
                                   final_bill_snapshot->>'$.earlyReturnRefund' AS early_refund
                              FROM rental_order WHERE id=?
                               AND final_bill_snapshot->>'$.earlyReturnRefund' IS NOT NULL
                            """).param(id).query((rs, n) -> new String[]{rs.getString("original_rent"),
                            rs.getString("early_refund")}).optional();
                    Instant actualReturn = db.sql("""
                            SELECT occurred_at FROM handover WHERE order_id=? AND kind='IN'
                             ORDER BY id DESC LIMIT 1
                            """).param(id).query(Timestamp.class).optional().map(Timestamp::toInstant).orElse(null);
                    if (done.isPresent()) {
                        BigDecimal original = new BigDecimal(done.get()[0]).setScale(2, RoundingMode.HALF_UP);
                        BigDecimal refund = new BigDecimal(done.get()[1]).setScale(2, RoundingMode.HALF_UP);
                        return new EarlyReturnRefund(Long.toString(id), true, true, original.toPlainString(),
                                original.subtract(refund).toPlainString(), refund.toPlainString(), actualReturn,
                                "该订单已按实际提前归还时刻重算，退款已计入待退差额。");
                    }
                    if (actualReturn == null) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                    EarlyAdjustment adjustment = earlyReturnAdjustment(row, actualReturn);
                    if (adjustment == null)
                        throw new ResponseStatusException(CONFLICT, "NOT_EARLY");
                    // 归还后申请也要留申请事件；零差额时虽不生成退款流水，仍应让详情页可靠显示“已登记”。
                    recordEarlyRefundRequest(row, actor, availability.now(), adjustment);
                    if (adjustment.refundAmount().signum() <= 0) {
                        return new EarlyReturnRefund(Long.toString(id), true, false,
                                adjustment.originalRentAmount().toPlainString(),
                                adjustment.rentAmount().toPlainString(), "0.00", actualReturn,
                                "按实际归还时刻重算后没有可退差额。");
                    }
                    applyEarlyReturnChange(row, adjustment);
                    long event = events.append(id, "EARLY_RETURN_REFUND", row.status().name(), row.status().name(),
                            userId, actor.role(), "提前还车按实际租期重算退款", store.encode(Map.of(
                                    "originalRentAmount", adjustment.originalRentAmount().toPlainString(),
                                    "rentAmount", adjustment.rentAmount().toPlainString(),
                                    "earlyReturnRefund", adjustment.refundAmount().toPlainString())));
                    messages.write(row.userId(), event, "订单 " + row.orderNo() + " 提前还车退款 ¥"
                            + adjustment.refundAmount().toPlainString() + " 已计入待退差额，结算时原路退回。");
                    return new EarlyReturnRefund(Long.toString(id), true, true,
                            adjustment.originalRentAmount().toPlainString(),
                            adjustment.rentAmount().toPlainString(), adjustment.refundAmount().toPlainString(),
                            actualReturn, "已按实际租期重算并登记退款，结算时原路退回。");
                });
    }

    private void recordEarlyRefundRequest(Row row, UserView actor, Instant requestedAt, EarlyAdjustment adjustment) {
        if (hasEvent(row.id(), "EARLY_REFUND_REQUEST")) return;
        events.append(row.id(), "EARLY_REFUND_REQUEST", row.status().name(), row.status().name(),
                Long.valueOf(actor.id()), actor.role(), "申请提前还车退款", store.encode(Map.of(
                        "requestedAt", requestedAt.toString(),
                        "estimatedRentAmount", adjustment.rentAmount().toPlainString(),
                        "estimatedRefundAmount", adjustment.refundAmount().toPlainString())));
    }
}
