package com.driveflow.modules.order;

import com.driveflow.common.ApiResponse;
import com.driveflow.common.IdempotencyService;
import com.driveflow.modules.message.OrderNotifications;
import com.driveflow.modules.order.OrderData.*;
import com.driveflow.modules.pricing.BookingPricing;
import com.driveflow.modules.trace.OrderEvents;
import com.driveflow.modules.user.entity.Account.UserView;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.util.*;
import java.util.HexFormat;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/v1")
@Transactional(isolation = Isolation.READ_COMMITTED)
public class ReturnAppointments {
    private final JdbcClient db;
    private final OrderService orders;
    private final OrderStore store;
    private final BookingPricing pricing;
    private final OrderEvents events;
    private final OrderNotifications messages;
    private final IdempotencyService retries;
    private final Availability availability;
    private final ObjectMapper json;

    public ReturnAppointments(JdbcClient db, OrderService orders, OrderStore store, BookingPricing pricing,
                              OrderEvents events, OrderNotifications messages, IdempotencyService retries,
                              Availability availability, ObjectMapper json) {
        this.db = db;
        this.orders = orders;
        this.store = store;
        this.pricing = pricing;
        this.events = events;
        this.messages = messages;
        this.retries = retries;
        this.availability = availability;
        this.json = json;
    }

    public record Request(@Positive long storeId, @NotNull LocalDate date, @Min(0) @Max(23) int hour,
                          boolean abnormal, @Size(max=300) String note,
                          @NotNull @DecimalMin("0") @Digits(integer=8, fraction=2) BigDecimal fee,
                          @Positive Long previousId) {}
    public record Slot(int hour, int remaining, String estimatedOverdue) {}
    private record Capacity(int hour, int remaining) {}
    private record Rates(BigDecimal daily, BigDecimal hourly, int grace) {}
    public record Options(String fee, List<Slot> slots) {}

    private boolean ended(Appointment item, LocalDateTime time) {
        return !item.appointmentDate().atTime(item.startHour(), 0).plusHours(1).isAfter(time);
    }

    private void requireRenting(Row row) {
        if (row.status() != OrderStatus.RENTING) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
    }

    private BigDecimal charge(Row row, long target) {
        return target == row.returnStoreId() ? row.relocationFee() : pricing.fee(row.pickupStoreId(), target);
    }

    // 排除本人原预约。提交时先锁时段模板，再以 READ_COMMITTED 重查余量。
    @GetMapping("/orders/{id}/return-slots")
    public ApiResponse<Options> slots(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                      @RequestParam long storeId, @RequestParam LocalDate date) {
        Row row = orders.requireVisible(id, actor, false);
        requireRenting(row);
        var time = availability.localTime();
        Rates rates = db.sql("""
                SELECT CAST(o.quote_snapshot->>'$.dailyPrice' AS DECIMAL(12,2)) AS daily,
                       p.overdue_hour_rate AS hourly, p.grace_minutes AS grace
                FROM rental_order o JOIN pricing_version p ON p.id=o.pricing_id WHERE o.id=?
                """).param(id).query(Rates.class).single();
        var slots = db.sql("""
                SELECT t.start_hour AS hour,t.capacity-COUNT(DISTINCT a.order_id) AS remaining
                FROM store_time_slot t JOIN store s ON s.id=t.store_id
                LEFT JOIN return_appointment a ON a.store_id=t.store_id AND a.start_hour=t.start_hour
                  AND a.appointment_date=? AND a.active_order IS NOT NULL AND a.order_id<>?
                WHERE t.store_id=? AND t.start_hour>=s.open_hour AND t.start_hour<s.close_hour
                GROUP BY t.start_hour,t.capacity ORDER BY t.start_hour
                """).params(date, id, storeId).query(Capacity.class).list().stream()
                .filter(slot -> allowed(row, date, slot.hour()))
                .filter(slot -> date.atTime(slot.hour(), 0).isAfter(time))
                .map(slot -> {
                    Instant at = date.atTime(slot.hour(), 0).atZone(Availability.ZONE).toInstant();
                    BigDecimal estimate = row.endAt() == null
                            ? rates.daily().multiply(BigDecimal.valueOf(Math.max(0, date.toEpochDay() - row.endDate().toEpochDay())))
                            : com.driveflow.modules.handover.HandoverService.timedOverdueFee(
                                    row.endAt(), at, rates.daily(), rates.hourly(), rates.grace());
                    return new Slot(slot.hour(), slot.remaining(), estimate.toPlainString());
                }).toList();
        return ApiResponse.ok(new Options(charge(row, storeId).toPlainString(), slots));
    }

    private void checkRoute(Row row, long target) {
        if (target != row.pickupStoreId() && db.sql("""
                SELECT EXISTS(SELECT 1 FROM rental_order WHERE vehicle_id=? AND id<>?
                AND status IN ('PENDING','APPROVED') AND start_date>=?)
                """).params(row.vehicleId(), row.id(), availability.today()).query(Boolean.class).single())
            throw new ResponseStatusException(CONFLICT, "NEXT_PICKUP_CONFLICT");
    }

    private void reserveSlot(long orderId, Request input) {
        db.sql("SELECT id FROM store WHERE id=? FOR SHARE").param(input.storeId()).query(Long.class).single();
        int capacity = db.sql("""
                SELECT t.capacity FROM store_time_slot t JOIN store s ON s.id=t.store_id
                WHERE t.store_id=? AND t.start_hour=? AND t.start_hour>=s.open_hour AND t.start_hour<s.close_hour
                FOR UPDATE OF t
                """).params(input.storeId(), input.hour()).query(Integer.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "SLOT_FULL"));
        if (!input.date().atTime(input.hour(), 0).isAfter(availability.localTime()))
            throw new ResponseStatusException(CONFLICT, "SLOT_FULL");
        int occupied = db.sql("""
                SELECT COUNT(DISTINCT order_id) FROM return_appointment WHERE store_id=? AND appointment_date=? AND start_hour=?
                AND status IN ('PENDING','APPROVED') AND order_id<>?
                """).params(input.storeId(), input.date(), input.hour(), orderId).query(Integer.class).single();
        if (occupied >= capacity) throw new ResponseStatusException(CONFLICT, "SLOT_FULL");
    }

    private void log(Row row, UserView actor, String action, String reason, String message, Appointment appointment) {
        long event = events.append(row.id(), action, "RENTING", "RENTING", actor == null ? null : Long.valueOf(actor.id()),
                actor == null ? "SYSTEM" : actor.role(), reason, store.encode(appointment));
        messages.write(row.userId(), event, "订单 " + row.orderNo() + " " + message);
    }

    public void expire(long id) {
        expire(orders.lock(id));
    }

    private Appointment expire(Row row) {
        if (row.status() == OrderStatus.RENTING) {
            var now = availability.localTime();
            var endedItems = db.sql("""
                    SELECT id,store_id,appointment_date,start_hour,abnormal,note,fee,status,reason
                    FROM return_appointment WHERE active_order=? AND
                    (appointment_date<? OR (appointment_date=? AND start_hour<?))
                    """).params(row.id(), now.toLocalDate(), now.toLocalDate(), now.getHour()).query(Appointment.class).list();
            for (var item : endedItems) {
                db.sql("UPDATE return_appointment SET status='EXPIRED',reason='预约时段已结束' WHERE id=?").param(item.id()).update();
                log(row, null, "RETURN_EXPIRE", "预约时段已结束", "还车预约已过期，请核对当前有效时段", item);
            }
        }
        return store.appointment(row.id());
    }

    private boolean allowed(Row row, LocalDate date, int hour) {
        var now = availability.localTime();
        var deadline = row.endAt() == null ? row.endDate().plusDays(1).atStartOfDay().minusNanos(1)
                : LocalDateTime.ofInstant(row.endAt(), Availability.ZONE);
        return now.isAfter(deadline) || !date.atTime(hour, 0).isAfter(deadline);
    }

    private static boolean active(Appointment item) {
        return item != null && ("PENDING".equals(item.status()) || "APPROVED".equals(item.status()));
    }

    @PostMapping("/orders/{id}/return-appointments")
    public ApiResponse<Order> submit(@AuthenticationPrincipal UserView actor, @PathVariable long id,
            @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Request input) {
        orders.requireVisible(id, actor, false);
        return ApiResponse.ok(retries.execute(Long.parseLong(actor.id()), "POST /orders/" + id + "/return-appointments",
                key, input, Order.class, () -> {
            var row = orders.lock(id);
            requireRenting(row);
            orders.requireNoPendingReturn(id);
            if (!allowed(row, input.date(), input.hour())) throw new ResponseStatusException(CONFLICT, "EXTEND_FIRST");
            var old = expire(row);
            if (!Objects.equals(input.previousId(), old == null ? null : old.id()))
                throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
            checkRoute(row, input.storeId());
            var fee = charge(row, input.storeId());
            if (input.fee().compareTo(fee) != 0) throw new ResponseStatusException(CONFLICT, "FEE_CHANGED");
            reserveSlot(id, input);
            // The locked order protects its appointment. Avoid searching a missing unique active key before inserting.
            if (active(old) && "PENDING".equals(old.status())) db.sql("UPDATE return_appointment SET status='CANCELLED' WHERE id=?").param(old.id()).update();
            db.sql("""
                    INSERT INTO return_appointment(order_id,store_id,appointment_date,start_hour,abnormal,note,fee,status)
                    VALUES(?,?,?,?,?,?,?,'PENDING')
                    """).params(id, input.storeId(), input.date(), input.hour(), input.abnormal(),
                    input.note() == null ? "" : input.note().strip(), fee).update();
            var latest = store.appointment(id);
            log(row, actor, "RETURN_APPLY", null, "还车预约已提交", latest);
            return store.view(row, true, latest);
        }));
    }

    @PostMapping("/orders/{id}/return-appointments/{appointmentId}/cancel")
    public ApiResponse<Order> cancel(@AuthenticationPrincipal UserView actor, @PathVariable long id,
            @PathVariable long appointmentId, @RequestHeader("Idempotency-Key") UUID key) {
        orders.requireVisible(id, actor, false);
        return ApiResponse.ok(retries.execute(Long.parseLong(actor.id()), "POST /returns/" + appointmentId + "/cancel",
                key, Map.of("order", id), Order.class, () -> {
            var row = orders.lock(id);
            requireRenting(row);
            var item = expire(row);
            if (item != null && item.id() == appointmentId && ended(item, availability.localTime()))
                throw new ResponseStatusException(CONFLICT, "SLOT_EXPIRED");
            if (!active(item) || item.id() != appointmentId) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
            db.sql("UPDATE return_appointment SET status='CANCELLED' WHERE id=?").param(appointmentId).update();
            var latest = store.appointment(id);
            log(row, actor, "RETURN_CANCEL", null, "还车时段已撤销，约定还车门店不变", item);
            return store.view(row, true, latest);
        }));
    }

    @GetMapping("/admin/returns")
    public ApiResponse<?> pending(@AuthenticationPrincipal UserView actor) {
        var time = availability.localTime();
        return ApiResponse.ok(db.sql("""
                SELECT a.id,a.order_id AS orderId,o.order_no AS orderNo,a.store_id AS storeId,
                    DATE_FORMAT(a.appointment_date,'%Y-%m-%d') AS day,a.start_hour AS hour,a.note,a.abnormal,a.fee,a.status
                FROM return_appointment a JOIN rental_order o ON o.id=a.order_id
                WHERE a.active_order IS NOT NULL AND (:store IS NULL OR a.store_id=:store)
                  AND (a.appointment_date>:day OR (a.appointment_date=:day AND a.start_hour>=:hour))
                ORDER BY a.appointment_date,a.start_hour,a.id
                """).param("store", actor.storeId()).param("day", time.toLocalDate())
                .param("hour", time.getHour()).query().listOfRows());
    }

    @PostMapping("/admin/orders/{id}/return-appointments/{appointmentId}/decision")
    public ApiResponse<?> decide(@AuthenticationPrincipal UserView actor, @PathVariable long id,
            @PathVariable long appointmentId, @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Review input) {
        return ApiResponse.ok(retries.execute(Long.parseLong(actor.id()), "POST /returns/" + id + "/" + appointmentId,
                key, input, () -> {
            var row = orders.lock(id);
            requireRenting(row);
            var item = expire(row);
            if (item == null || item.id() != appointmentId || !"PENDING".equals(item.status()))
                throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
            actor.requireStore(item.storeId());
            if (ended(item, availability.localTime()))
                throw new ResponseStatusException(CONFLICT, "SLOT_EXPIRED");
            boolean approve = input.decision() == Decision.APPROVE;
            String reason = approve || input.reason() == null ? "" : input.reason().strip();
            if (!approve && (reason.isBlank() || reason.length() > 300))
                throw new ResponseStatusException(BAD_REQUEST, "INVALID_REASON");
            if (approve) {
                orders.requireNoPendingReturn(id);
                if (!allowed(row, item.appointmentDate(), item.startHour()))
                    throw new ResponseStatusException(CONFLICT, "EXTEND_FIRST");
                BigDecimal requestedFee = new BigDecimal(item.fee());
                BigDecimal currentFee = charge(row, item.storeId());
                if (currentFee.compareTo(requestedFee) != 0)
                    throw new ResponseStatusException(CONFLICT, "FEE_CHANGED");
                db.sql("UPDATE return_appointment SET status='CANCELLED',reason='改约已通过' WHERE active_order=? AND status='APPROVED'")
                        .param(id).update();
                checkRoute(row, item.storeId());
                applyReturnChange(row, item.storeId(), requestedFee);
            }
            String result = approve ? "APPROVED" : "REJECTED";
            db.sql("UPDATE return_appointment SET status=?,reason=?,reviewer_id=? WHERE id=?")
                    .params(result, reason, Long.parseLong(actor.id()), item.id()).update();
            log(row, actor, approve ? "RETURN_APPROVE" : "RETURN_REJECT", reason,
                    approve ? "还车预约已通过" : "还车预约被拒绝，" + reason,
                    new Appointment(item.id(), item.storeId(), item.appointmentDate(), item.startHour(),
                            item.abnormal(), item.note(), item.fee(), result, reason));
            return new IdempotencyService.Result(String.valueOf(appointmentId), result);
        }));
    }

    /** 改店生效时同步当前报价快照与版本，避免合同/明细仍读旧异地费和旧返回门店。 */
    private void applyReturnChange(Row row, long targetStore, BigDecimal fee) {
        if (row.returnStoreId() == targetStore && row.relocationFee().compareTo(fee) == 0) return;
        BookingPricing.Quote old;
        try {
            old = json.readValue(row.quoteSnapshot(), BookingPricing.Quote.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("订单报价快照无效", e);
        }
        String feeText = fee.setScale(2, RoundingMode.HALF_UP).toPlainString();
        List<BookingPricing.Item> items = new ArrayList<>(old.items() == null ? List.of() : old.items());
        items.removeIf(line -> "RELOCATION".equals(line.code()));
        if (fee.signum() > 0) items.add(new BookingPricing.Item("RELOCATION", "异地还车费", "1", feeText, feeText));
        String total = row.rentAmount().add(fee).setScale(2, RoundingMode.HALF_UP).toPlainString();
        String fingerprint;
        try {
            fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                    (old.quoteFingerprint() + "|RETURN:" + targetStore + ":" + feeText)
                            .getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        BookingPricing.Quote updated = new BookingPricing.Quote(old.ruleVersion(), fingerprint,
                old.dailyAmounts(), old.subtotal(), old.discount(), total, old.dailyPrice(), old.minDays(),
                old.rate(), old.pickupStoreId(), targetStore, feeText, items, total, old.deposit(),
                old.protectionPlanId(), old.protectionPlan(), old.protectionTerms(), old.packageTerms());
        try {
            db.sql("""
                    UPDATE rental_order SET return_store_id=?,relocation_fee=?,quote_snapshot=?,
                        order_version=order_version+1 WHERE id=?
                    """).params(targetStore, fee, json.writeValueAsString(updated), row.id()).update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法保存改店报价快照", e);
        }
    }
}
