package com.driveflow.modules.handover;

import com.driveflow.common.IdempotencyService;
import com.driveflow.modules.order.Availability;
import com.driveflow.modules.order.OrderData.Order;
import com.driveflow.modules.order.OrderData.Row;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.order.OrderStatus;
import com.driveflow.modules.order.ReturnAppointments;
import com.driveflow.modules.pricing.BookingPricing.Quote;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.file.FileStorageService;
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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;

/**
 * 出车与还车交接。状态迁移、事件追加与通知统一走订单服务入口，本类只核对里程、车况与凭证。
 */
@Service
public class HandoverService {
    private final OrderService orders;
    private final IdempotencyService retries;
    private final Availability availability;
    private final JdbcClient db;
    private final ObjectMapper json;
    private final Clock clock;
    private final FileStorageService files;
    private final ReturnAppointments returns;

    public HandoverService(OrderService orders, IdempotencyService retries, Availability availability,
                           JdbcClient db, ObjectMapper json, Clock clock, FileStorageService files,
                           ReturnAppointments returns) {
        this.orders = orders;
        this.retries = retries;
        this.availability = availability;
        this.db = db;
        this.json = json;
        this.clock = clock;
        this.files = files;
        this.returns = returns;
    }

    @Transactional
    public Order checkout(UserView actor, long id, UUID key, HandoverInput input) {
        var visible = orders.requireVisible(id, actor, true);
        actor.requireStore(visible.pickupStoreId());
        long actorId = Long.parseLong(actor.id());
        String route = "POST /admin/orders/" + id + "/checkout";
        return retries.execute(actorId, route, key, input, Order.class, () -> {
            Row row = orders.lockForHandover(id, actor);
            row.status().requireNext(OrderStatus.RENTING);
            long handoverId = insert(row, "OUT", actor, input, clock.instant());
            orders.fulfill(id, actor, OrderStatus.RENTING, null, evidence(row, handoverId, input.mileageKm()));
            return orders.detail(id, actor, true);
        });
    }

    @Transactional
    public Order returnCar(UserView actor, long id, UUID key, HandoverInput input) {
        var visible = orders.requireVisible(id, actor, true);
        actor.requireStore(visible.returnStoreId());
        long actorId = Long.parseLong(actor.id());
        String route = "POST /admin/orders/" + id + "/return";
        return retries.execute(actorId, route, key, input, Order.class, () -> {
            Row row = orders.lockForHandover(id, actor);
            row.status().requireNext(OrderStatus.RETURNED);
            orders.requireReturnMileage(id, input.mileageKm());
            var submission = orders.validReturnTime(row);
            Instant cutoff = submission.orElseGet(clock::instant);
            BigDecimal overdueFee;
            if (row.startAt() != null) {
                // T16 时分订单：按服务端收到的有效归还时刻计算，先扣一次宽限，再按每开始一小时补收，
                // 每开始 24 小时最多收一份成交基础日租。整备与门店复核等待不计入租时。
                OverdueRule rule = db.sql("SELECT overdue_hour_rate, grace_minutes FROM pricing_version WHERE id=?")
                        .param(row.pricingId()).query(OverdueRule.class).single();
                overdueFee = timedOverdueFee(row.endAt(), cutoff, dailyPrice(row.quoteSnapshot()),
                        rule.overdueHourRate(), rule.graceMinutes());
            } else {
                LocalDate today = submission.map(at -> at.atZone(Availability.ZONE).toLocalDate()).orElseGet(availability::today);
                long overdueDays = overdueDays(row.endDate(), today);
                overdueFee = overdueFee(dailyPrice(row.quoteSnapshot()), overdueDays);
            }
            long handoverId = insert(row, "IN", actor, input, cutoff);
            returns.expire(id);
            Map<String, Object> returnedEvidence = new java.util.LinkedHashMap<>(evidence(row, handoverId, input.mileageKm()));
            returnedEvidence.put("billCutoff", cutoff.toString());
            orders.fulfill(id, actor, OrderStatus.RETURNED, overdueFee, returnedEvidence);
            db.sql("""
                    UPDATE return_appointment SET status=IF(status='APPROVED','COMPLETED','CANCELLED')
                    WHERE active_order=?
                    """).param(id).update();
            // 人工已办理还车后，尚未复核的自助还车申请失效，避免重复入库。
            db.sql("""
                    UPDATE self_handover SET status='CANCELLED',reject_reason='门店人工已办理归还'
                     WHERE order_id=? AND kind='RETURN' AND status='PENDING_REVIEW'
                    """).param(id).update();
            if (row.pickupStoreId() != row.returnStoreId()) {
                db.sql("""
                        INSERT INTO vehicle_transfer(vehicle_id,from_store_id,to_store_id,order_id,operator_id,status,moved_at)
                        VALUES(?,?,?,?,?,'COMPLETED',NOW(3))
                        """).params(row.vehicleId(), row.pickupStoreId(), row.returnStoreId(), id, actorId).update();
            }
            db.sql("UPDATE vehicle SET current_store_id=? WHERE id=?").params(row.returnStoreId(), row.vehicleId()).update();
            if (input.maintenance()) {
                db.sql("UPDATE vehicle SET status='MAINTENANCE' WHERE id=?").param(row.vehicleId()).update();
                orders.notifyMaintenance(row, actor);
                db.sql("""
                        UPDATE vehicle_status_history SET valid_to=GREATEST(NOW(3),valid_from + INTERVAL 1000 MICROSECOND)
                        WHERE vehicle_id=? AND valid_to IS NULL
                        """).param(row.vehicleId()).update();
                db.sql("INSERT INTO vehicle_status_history(vehicle_id,status,valid_from) VALUES (?,'MAINTENANCE',NOW(3))")
                        .param(row.vehicleId()).update();
            }
            return orders.detail(id, actor, true);
        });
    }

    // 逾期天数按自然日，约定归还日当天归还不计逾期。
    static long overdueDays(LocalDate agreedEnd, LocalDate actualReturn) {
        return Math.max(0, ChronoUnit.DAYS.between(agreedEnd, actualReturn));
    }

    // 逾期费按快照基础日租原价补收，不享折扣，四舍五入到分。
    static BigDecimal overdueFee(BigDecimal dailyPrice, long overdueDays) {
        return dailyPrice.multiply(BigDecimal.valueOf(overdueDays)).setScale(2, RoundingMode.HALF_UP);
    }

    private record OverdueRule(BigDecimal overdueHourRate, int graceMinutes) {}

    /**
     * T16 超时补收：宽限内为 0；超过宽限后按每开始一小时收超时费率，
     * 并从约定归还时刻起每开始 24 小时以一份成交基础日租封顶。
     */
    public static BigDecimal timedOverdueFee(Instant agreedEnd, Instant actualReturn, BigDecimal dailyPrice,
                                      BigDecimal overdueHourRate, int graceMinutes) {
        long lateSeconds = Duration.between(agreedEnd, actualReturn).getSeconds();
        if (lateSeconds <= 0) return BigDecimal.ZERO.setScale(2);
        if (lateSeconds <= graceMinutes * 60L) return BigDecimal.ZERO.setScale(2);
        long chargeableSeconds = lateSeconds - graceMinutes * 60L;
        long startedHours = (chargeableSeconds + 3599) / 3600;
        BigDecimal fee = overdueHourRate.multiply(BigDecimal.valueOf(startedHours)).setScale(2, RoundingMode.HALF_UP);
        long startedDays = (lateSeconds + 86399) / 86400;
        BigDecimal cap = dailyPrice.multiply(BigDecimal.valueOf(startedDays)).setScale(2, RoundingMode.HALF_UP);
        return fee.compareTo(cap) > 0 ? cap : fee;
    }

    private long insert(Row row, String kind, UserView actor, HandoverInput input, Instant occurred) {
        db.sql("""
                INSERT INTO handover(order_id,kind,operator_id,occurred_at,mileage_km,condition_note,model_snapshot,store_id,energy_level,accepted_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """).params(row.id(), kind, Long.parseLong(actor.id()), Timestamp.from(occurred),
                input.mileageKm(), input.condition().strip(), row.model(),
                "OUT".equals(kind) ? row.pickupStoreId() : row.returnStoreId(),
                energy(input.energyLevel()), Timestamp.from(clock.instant())).update();
        long handoverId = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        linkPhotos(handoverId, input.photoIds(), actor);
        return handoverId;
    }

    // 关联交接凭证照片：文件编号解析、存在性、用途 HANDOVER 与磁盘内容由 C 的文件服务统一校验。
    private void linkPhotos(long handoverId, List<String> photoIds, UserView actor) {
        if (photoIds == null) throw new ResponseStatusException(BAD_REQUEST, "INVALID_PHOTO");
        for (String raw : photoIds) {
            long fileId = files.requireHandoverPhoto(raw);
            if (actor.storeId() != null && db.sql("SELECT uploader_id FROM file_asset WHERE id=?")
                    .param(fileId).query(Long.class).single() != Long.parseLong(actor.id()))
                throw new ResponseStatusException(BAD_REQUEST, "INVALID_PHOTO");
            db.sql("""
                    INSERT IGNORE INTO handover_photo(handover_id,file_id) VALUES (?,?)
                    """).params(handoverId, fileId).update();
        }
    }

    private Map<String, Object> evidence(Row row, long handoverId, Integer mileageKm) {
        return Map.of("orderNo", row.orderNo(), "handoverId", handoverId, "mileageKm", mileageKm);
    }

    private static String energy(String value) {
        if (value == null || value.isBlank()) return null;
        String text = value.strip();
        if (!text.matches("\\d{1,3}%?")) throw new ResponseStatusException(BAD_REQUEST, "INVALID_ENERGY_LEVEL");
        return text.endsWith("%") ? text : text + "%";
    }

    private BigDecimal dailyPrice(String snapshot) {
        try {
            Quote quote = json.readValue(snapshot, Quote.class);
            return new BigDecimal(quote.dailyPrice());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("报价快照无效", e);
        }
    }
}
