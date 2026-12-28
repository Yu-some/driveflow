package com.driveflow.modules.order;

import com.driveflow.common.IdempotencyService;
import com.driveflow.modules.message.OrderNotifications;
import com.driveflow.modules.order.OrderData.*;
import com.driveflow.modules.pricing.BookingPricing;
import com.driveflow.modules.pricing.BookingPricing.Quote;
import com.driveflow.modules.trace.OrderEvents;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.workflow.ReservationWorkflow;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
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
    private final JdbcClient db;

    public OrderService(OrderStore store, Availability availability, BookingPricing pricing,
                        ReservationWorkflow workflow, OrderEvents events, OrderNotifications messages,
                        IdempotencyService retries, JdbcClient db) {
        this.store = store;
        this.availability = availability;
        this.pricing = pricing;
        this.workflow = workflow;
        this.events = events;
        this.messages = messages;
        this.retries = retries;
        this.db = db;
    }

    public static class PriceChanged extends RuntimeException {
        public final Quote quote;
        PriceChanged(Quote quote) { this.quote = quote; }
    }

    public Quote quote(Dates input) {
        availability.validate(input.startDate(), input.endDate());
        var vehicle = pricing.lockVehicle(Long.parseLong(input.vehicleId()));
        return pricing.route(vehicle, input.startDate(), input.endDate(), input.pickupStoreId(), input.returnStoreId()).quote();
    }

    public Order book(UserView actor, UUID key, Booking input) {
        if (!"USER".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        long userId = Long.parseLong(actor.id());
        return retries.execute(userId, "POST /orders", key, input, Order.class, () -> {
            var vehicle = pricing.lockVehicle(Long.parseLong(input.vehicleId()));
            if (!availability.blocked(List.of(vehicle.id()), input.startDate(), input.endDate(), input.returnStoreId()).isEmpty()) {
                throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
            }
            var priced = pricing.route(vehicle, input.startDate(), input.endDate(), input.pickupStoreId(), input.returnStoreId());
            if (!priced.quote().quoteFingerprint().equals(input.quoteFingerprint())) {
                throw new PriceChanged(priced.quote());
            }
            String number = UUID.randomUUID().toString().replace("-", "");
            var row = store.insert(number, userId, vehicle, input, priced, workflow.start(number));
            events.append(row.id(), "SUBMIT", null, PENDING.name(), userId, actor.role(), null,
                    store.encode(Map.of("orderNo", number, "quote", priced.quote(), "model", vehicle.model())));
            return store.view(row, false);
        });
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
        long vehicleId = store.find(id, false).vehicleId();
        pricing.lockVehicle(vehicleId);
        return store.find(id, true);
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
        requireVisible(id, actor, admin);
        var route = "POST " + (admin ? "/admin" : "") + "/orders/" + id + "/cancel";
        String reason = reason(input.reason(), true);
        return retries.execute(Long.parseLong(actor.id()), route, key, input, Order.class, () -> {
            var row = lock(id);
            if (admin) actor.requireStore(row.pickupStoreId());
            requireActive(row, CANCELLED);
            if (row.status() == PENDING) workflow.terminate(row.processId(), "CANCELLED");
            return change(row, actor, CANCELLED, "CANCEL", reason, "已取消");
        });
    }

    private void requireActive(Row row, OrderStatus next) {
        row.status().requireNext(next);
        if (row.startDate().isBefore(availability.today())) {
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        }
    }

    private Order change(Row row, UserView actor, OrderStatus next, String action, String reason, String result) {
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
        if ((row.status() != PENDING && row.status() != APPROVED) || !row.startDate().isBefore(availability.today())) return;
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

    @Transactional(propagation = Propagation.MANDATORY)
    public void fulfill(long id, UserView actor, OrderStatus next, BigDecimal overdue, Map<String, ?> evidence) {
        var row = lockForHandover(id, actor);
        row.status().requireNext(next);
        String action = switch (next) {
            case RENTING -> {
                if (pricing.location(row.vehicleId()) != row.pickupStoreId()
                        || !"LISTED".equals(pricing.lockVehicle(row.vehicleId()).status())
                        || !row.startDate().equals(availability.today()) || !db.sql("""
                        SELECT id FROM rental_order WHERE vehicle_id=? AND status='RENTING' FOR UPDATE
                        """).param(row.vehicleId()).query(Long.class).list().isEmpty()) {
                    throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                }
                yield "CHECKOUT";
            }
            case RETURNED -> {
                if (overdue == null || overdue.signum() < 0 || overdue.scale() > 2)
                    throw new ResponseStatusException(BAD_REQUEST, "INVALID_AMOUNT");
                db.sql("UPDATE rental_order SET overdue_amount=? WHERE id=?").params(overdue, id).update();
                yield "RETURN";
            }
            case SETTLED -> "SETTLE";
            default -> throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        };
        store.transition(row, next);
        long event = events.append(id, action, row.status().name(), next.name(), Long.valueOf(actor.id()),
                actor.role(), null, store.encode(evidence));
        if (next == SETTLED) messages.write(row.userId(), event, "订单 " + row.orderNo() + " 已结算");
    }
}
