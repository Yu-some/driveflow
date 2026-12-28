package com.driveflow.modules.handover;

import com.driveflow.common.IdempotencyService;
import com.driveflow.modules.order.Availability;
import com.driveflow.modules.order.OrderData.Order;
import com.driveflow.modules.order.OrderData.Row;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.order.OrderStatus;
import com.driveflow.modules.pricing.BookingPricing.Quote;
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

    public HandoverService(OrderService orders, IdempotencyService retries, Availability availability,
                           JdbcClient db, ObjectMapper json, Clock clock) {
        this.orders = orders;
        this.retries = retries;
        this.availability = availability;
        this.db = db;
        this.json = json;
        this.clock = clock;
    }

    @Transactional
    public Order checkout(UserView actor, long id, UUID key, HandoverInput input) {
        long actorId = Long.parseLong(actor.id());
        String route = "POST /admin/orders/" + id + "/checkout";
        return retries.execute(actorId, route, key, input, Order.class, () -> {
            Row row = orders.lockForHandover(id, actor);
            row.status().requireNext(OrderStatus.RENTING);
            long handoverId = insert(row, "OUT", actor, input);
            orders.fulfill(id, actor, OrderStatus.RENTING, null, evidence(row, handoverId, input.mileageKm()));
            return orders.detail(id, actor, true);
        });
    }

    @Transactional
    public Order returnCar(UserView actor, long id, UUID key, HandoverInput input) {
        long actorId = Long.parseLong(actor.id());
        String route = "POST /admin/orders/" + id + "/return";
        return retries.execute(actorId, route, key, input, Order.class, () -> {
            Row row = orders.lockForHandover(id, actor);
            row.status().requireNext(OrderStatus.RETURNED);
            Integer outMileage = db.sql("""
                    SELECT mileage_km FROM handover WHERE order_id=? AND kind='OUT'
                    """).param(id).query(Integer.class).optional()
                    .orElseThrow(() -> new ResponseStatusException(CONFLICT, "INVALID_STATE"));
            if (input.mileageKm() < outMileage) {
                throw new ResponseStatusException(BAD_REQUEST, "MILEAGE_BACKWARD");
            }
            LocalDate today = availability.today();
            long overdueDays = overdueDays(row.endDate(), today);
            BigDecimal overdueFee = overdueFee(dailyPrice(row.quoteSnapshot()), overdueDays);
            long handoverId = insert(row, "IN", actor, input);
            orders.fulfill(id, actor, OrderStatus.RETURNED, overdueFee, evidence(row, handoverId, input.mileageKm()));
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

    private long insert(Row row, String kind, UserView actor, HandoverInput input) {
        db.sql("""
                INSERT INTO handover(order_id,kind,operator_id,occurred_at,mileage_km,condition_note,model_snapshot)
                VALUES (?,?,?,?,?,?,?)
                """).params(row.id(), kind, Long.parseLong(actor.id()), Timestamp.from(clock.instant()),
                input.mileageKm(), input.condition().strip(), row.model()).update();
        long handoverId = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        linkPhotos(handoverId, input.photoIds());
        return handoverId;
    }

    // 关联交接凭证照片：空白编号直接判非法，不当成“没有照片”；文件须存在且用途为 HANDOVER；同一请求内重复编号不重复插入。
    private void linkPhotos(long handoverId, List<String> photoIds) {
        if (photoIds == null) throw invalidPhoto();
        for (String raw : photoIds) {
            if (raw == null || raw.isBlank()) throw invalidPhoto();
            long fileId;
            try {
                fileId = Long.parseLong(raw.strip());
            } catch (NumberFormatException e) {
                throw invalidPhoto();
            }
            var scope = db.sql("SELECT scope FROM file_asset WHERE id=?").param(fileId)
                    .query(String.class).optional()
                    .orElseThrow(HandoverService::invalidPhoto);
            if (!"HANDOVER".equals(scope)) {
                throw invalidPhoto();
            }
            db.sql("""
                    INSERT IGNORE INTO handover_photo(handover_id,file_id) VALUES (?,?)
                    """).params(handoverId, fileId).update();
        }
    }

    private static ResponseStatusException invalidPhoto() {
        return new ResponseStatusException(BAD_REQUEST, "INVALID_PHOTO");
    }

    private Map<String, Object> evidence(Row row, long handoverId, Integer mileageKm) {
        return Map.of("orderNo", row.orderNo(), "handoverId", handoverId, "mileageKm", mileageKm);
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
