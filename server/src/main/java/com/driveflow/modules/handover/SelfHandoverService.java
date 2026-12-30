package com.driveflow.modules.handover;

import com.driveflow.common.IdempotencyService;
import com.driveflow.modules.message.OrderNotifications;
import com.driveflow.modules.order.Availability;
import com.driveflow.modules.order.OrderData.Row;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.order.OrderStatus;
import com.driveflow.modules.order.ReturnAppointments;
import com.driveflow.modules.trace.OrderEvents;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.file.FileStorageService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.springframework.http.HttpStatus.*;

/**
 * T21 自助取还：模拟解锁/锁车，复用交接凭证与正式交接服务。
 * 自助还可提交后仍由原单占用车辆、不迁移库存；门店复核通过才生成唯一正式凭证，并按提交时刻计费。
 */
@Service
public class SelfHandoverService {
    private static final ZoneId ZONE = Availability.ZONE;

    public record Input(Integer mileageKm, String energyLevel, String condition, String parkingSpot, List<String> photoIds, Boolean simulateFailure,
                        Long vehicleId, Integer orderVersion) {
        public Input(Integer mileageKm, String energyLevel, String condition, String parkingSpot, List<String> photoIds, Boolean failure) {
            this(mileageKm, energyLevel, condition, parkingSpot, photoIds, failure, null, null);
        }
        public Input(Integer mileageKm, String energyLevel, String condition, String parkingSpot, List<String> photoIds) {
            this(mileageKm, energyLevel, condition, parkingSpot, photoIds, null);
        }
    }
    public record Review(String decision, String reason, Boolean maintenance) {}
    public record View(long id, long orderId, String kind, String status, Instant submittedAt, int mileageKm,
                       String energyLevel, String conditionNote, String parkingSpot, List<String> photoIds,
                       String rejectReason, Long reviewerId, Instant reviewedAt, Long handoverId, Instant createdAt) implements IdempotencyService.Resource {
        public String resourceId() { return String.valueOf(id); }
    }

    private final JdbcClient db;
    private final OrderService orders;
    private final IdempotencyService retries;
    private final FileStorageService files;
    private final OrderEvents events;
    private final OrderNotifications messages;
    private final ReturnAppointments returns;
    private final Availability availability;
    private final Clock clock;
    private final ObjectMapper json;

    public SelfHandoverService(JdbcClient db, OrderService orders, IdempotencyService retries,
                               FileStorageService files, OrderEvents events, OrderNotifications messages,
                               ReturnAppointments returns, Availability availability, Clock clock, ObjectMapper json) {
        this.db = db;
        this.orders = orders;
        this.retries = retries;
        this.files = files;
        this.events = events;
        this.messages = messages;
        this.returns = returns;
        this.availability = availability;
        this.clock = clock;
        this.json = json;
    }

    // ---------- 门店自助能力 ----------

    public Map<String, Object> capability(long storeId) {
        return db.sql("SELECT self_pickup AS selfCheckout, self_return AS selfReturn FROM store WHERE id=?")
                .param(storeId).query((rs, n) -> {
                    Map<String, Object> map = new java.util.LinkedHashMap<>();
                    map.put("storeId", storeId);
                    map.put("selfCheckout", rs.getBoolean("selfCheckout"));
                    map.put("selfReturn", rs.getBoolean("selfReturn"));
                    return map;
                }).optional().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "INVALID_STORE"));
    }

    @Transactional
    public Map<String, Object> configure(UserView actor, long storeId, Map<String, Object> body) {
        if (!"ADMIN".equals(actor.role()) || actor.storeId() != null)
            throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        if (body == null) body = Map.of();
        // PATCH 只改本次明确传入的开关；未出现的字段必须保持原值，否则勾一个会静默关掉另一个。
        if (body.containsKey("selfCheckout")) {
            db.sql("UPDATE store SET self_pickup=? WHERE id=?")
                    .params(Boolean.TRUE.equals(body.get("selfCheckout")), storeId).update();
        }
        if (body.containsKey("selfReturn")) {
            db.sql("UPDATE store SET self_return=? WHERE id=?")
                    .params(Boolean.TRUE.equals(body.get("selfReturn")), storeId).update();
        }
        return capability(storeId);
    }

    // ---------- 自助取车（模拟解锁后直接出车） ----------

    @Transactional
    public View selfCheckout(UserView owner, long orderId, UUID key, Input input) {
        if (owner == null || !"USER".equals(owner.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        orders.requireVisible(orderId, owner, false);
        long userId = Long.parseLong(owner.id());
        return retries.execute(userId, "POST /orders/" + orderId + "/self-checkout", key, input, View.class, () -> {
            Row row = orders.lockForSelfService(orderId, owner);
            if (row.status() != OrderStatus.APPROVED)
                throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
            requireFlag(row.pickupStoreId(), "self_pickup", "SELF_CHECKOUT_UNSUPPORTED");
            validate(input);
            Instant now = clock.instant();
            if (Boolean.TRUE.equals(input.simulateFailure()))
                throw new ResponseStatusException(CONFLICT, "UNLOCK_FAILED");
            boolean window = row.startAt() != null
                    ? !now.isBefore(row.startAt()) && now.isBefore(Availability.pickupDeadline(row.startAt(), row.endAt()))
                    : row.startDate().equals(availability.today());
            if (!window) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
            requireCurrentVehicle(row, input);
            List<Long> photos = validatedPhotos(userId, input.photoIds());
            long handoverId = insertHandover(row, "OUT", userId, row.pickupStoreId(), input, now, photos);
            orders.fulfill(orderId, owner, OrderStatus.RENTING, null,
                    Map.of("orderNo", row.orderNo(), "handoverId", handoverId, "mileageKm", input.mileageKm(), "selfService", true));
            long id = insertSubmission(row, userId, row.pickupStoreId(), "CHECKOUT", "APPROVED", input, now, photos, handoverId, userId);
            addEvent(row, "SELF_CHECKOUT", owner.role(), "用户自助取车，模拟解锁成功", Map.of("handoverId", handoverId, "submissionId", id));
            return view(id);
        });
    }

    // ---------- 自助还车提交（仅登记申请，不释放车辆） ----------

    @Transactional
    public View selfReturn(UserView owner, long orderId, UUID key, Input input) {
        if (owner == null || !"USER".equals(owner.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        orders.requireVisible(orderId, owner, false);
        long userId = Long.parseLong(owner.id());
        return retries.execute(userId, "POST /orders/" + orderId + "/self-return", key, input, View.class, () -> {
            Row row = orders.lockForSelfService(orderId, owner);
            if (row.status() != OrderStatus.RENTING)
                throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
            requireFlag(row.returnStoreId(), "self_return", "SELF_RETURN_UNSUPPORTED");
            validate(input);
            requireCurrentVehicle(row, input);
            orders.requireReturnMileage(orderId, input.mileageKm());
            if (Boolean.TRUE.equals(input.simulateFailure()))
                throw new ResponseStatusException(CONFLICT, "LOCK_FAILED");
            if (pendingReturn(orderId))
                throw new ResponseStatusException(CONFLICT, "SELF_RETURN_PENDING");
            List<Long> photos = validatedPhotos(userId, input.photoIds());
            long id = insertSubmission(row, userId, row.returnStoreId(), "RETURN", "PENDING_REVIEW", input, clock.instant(),
                    photos, null, null);
            long event = addEvent(row, "SELF_RETURN_SUBMIT", owner.role(), "用户提交自助还车资料，等待门店复核",
                    Map.of("submissionId", id));
            notifyReturnStore(row, event, "自助还车资料待复核，请核对车辆与后单");
            return view(id);
        });
    }

    // ---------- 门店复核自助还车 ----------

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public View decide(UserView actor, long orderId, long submissionId, UUID key, Review input) {
        requireAdmin(actor);
        var visible = orders.requireVisible(orderId, actor, true);
        actor.requireStore(visible.returnStoreId());
        return retries.execute(Long.parseLong(actor.id()),
                "POST /admin/orders/" + orderId + "/self-returns/" + submissionId + "/decision", key, input, View.class, () -> {
                    Row row = orders.lockForHandover(orderId, actor);
                    View sub = load(submissionId);
                    if (sub.orderId() != orderId || !"RETURN".equals(sub.kind()))
                        throw new ResponseStatusException(BAD_REQUEST, "INVALID_SUBMISSION");
                    if (!"PENDING_REVIEW".equals(sub.status()))
                        throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                    boolean approve = "APPROVE".equalsIgnoreCase(input == null ? null : input.decision());
                    String reason = text(input == null ? null : input.reason(), !approve);
                    if (!approve) {
                        db.sql("""
                                UPDATE self_handover SET status='REJECTED',reject_reason=?,reviewer_id=?,reviewed_at=NOW(3)
                                 WHERE id=? AND status='PENDING_REVIEW'
                                """).params(reason, Long.parseLong(actor.id()), submissionId).update();
                        long event = events.append(orderId, "SELF_RETURN_REJECT", row.status().name(), row.status().name(),
                                Long.parseLong(actor.id()), actor.role(), reason, encode(Map.of("submissionId", submissionId)));
                        messages.write(row.userId(), event, "订单 " + row.orderNo() + " 自助还车复核退回：" + reason + "，可补交资料或转人工");
                        return view(submissionId);
                    }
                    if (row.status() != OrderStatus.RENTING) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                    if (db.sql("SELECT 1 FROM handover WHERE order_id=? AND kind='IN' LIMIT 1").param(orderId)
                            .query(Long.class).optional().isPresent())
                        throw new ResponseStatusException(CONFLICT, "DUPLICATE_HANDOVER");
                    orders.validReturnTime(row);
            Instant occurredAt = sub.submittedAt();
                    long handoverId = insertHandoverFromSub(row, submissionId, Long.parseLong(actor.id()), sub);
                    BigDecimal overdue = overdueFee(row, occurredAt);
                    boolean maintenance = Boolean.TRUE.equals(input.maintenance());
                    orders.fulfill(orderId, actor, OrderStatus.RETURNED, overdue,
                            Map.of("orderNo", row.orderNo(), "handoverId", handoverId, "mileageKm", sub.mileageKm(),
                                    "selfService", true, "submissionId", submissionId, "billCutoff", occurredAt.toString()));
                    returns.expire(orderId);
                    db.sql("""
                            UPDATE return_appointment SET status=IF(status='APPROVED','COMPLETED','CANCELLED')
                             WHERE active_order=?
                            """).param(orderId).update();
                    if (row.pickupStoreId() != row.returnStoreId()) {
                        db.sql("""
                                INSERT INTO vehicle_transfer(vehicle_id,from_store_id,to_store_id,order_id,operator_id,status,moved_at)
                                VALUES(?,?,?,?,?,'COMPLETED',NOW(3))
                                """).params(row.vehicleId(), row.pickupStoreId(), row.returnStoreId(), orderId,
                                Long.parseLong(actor.id())).update();
                    }
                    db.sql("UPDATE vehicle SET current_store_id=? WHERE id=?").params(row.returnStoreId(), row.vehicleId()).update();
                    if (maintenance) {
                        db.sql("UPDATE vehicle SET status='MAINTENANCE' WHERE id=?").param(row.vehicleId()).update();
                        orders.notifyMaintenance(row, actor);
                        db.sql("""
                                UPDATE vehicle_status_history SET valid_to=GREATEST(NOW(3),valid_from + INTERVAL 1000 MICROSECOND)
                                WHERE vehicle_id=? AND valid_to IS NULL
                                """).param(row.vehicleId()).update();
                        db.sql("INSERT INTO vehicle_status_history(vehicle_id,status,valid_from) VALUES (?,'MAINTENANCE',NOW(3))")
                                .param(row.vehicleId()).update();
                    }
                    db.sql("""
                            UPDATE self_handover SET status='APPROVED',reviewer_id=?,reviewed_at=NOW(3),handover_id=?
                             WHERE id=? AND status='PENDING_REVIEW'
                            """).params(Long.parseLong(actor.id()), handoverId, submissionId).update();
                    db.sql("""
                            UPDATE self_handover SET status='CANCELLED',reject_reason='已采用其他提交'
                             WHERE order_id=? AND kind='RETURN' AND id<>? AND status='PENDING_REVIEW'
                            """).params(orderId, submissionId).update();
                    long event = events.append(orderId, "SELF_RETURN_APPROVE", row.status().name(), OrderStatus.RETURNED.name(),
                            Long.parseLong(actor.id()), actor.role(), reason,
                            encode(Map.of("submissionId", submissionId, "handoverId", handoverId, "billCutoff", occurredAt.toString())));
                    messages.write(row.userId(), event, "订单 " + row.orderNo() + " 自助还车复核通过，账单已按提交时刻冻结");
                    return view(submissionId);
                });
    }

    public List<View> list(UserView actor, long orderId) {
        orders.requireVisible(orderId, actor, "ADMIN".equals(actor.role()));
        return db.sql("SELECT * FROM self_handover WHERE order_id=? ORDER BY id DESC")
                .param(orderId).query(this::map).list().stream().map(this::viewOf).toList();
    }

    public List<View> pendingReturns(UserView actor, String status) {
        requireAdmin(actor);
        String wanted = status == null || status.isBlank() ? "PENDING_REVIEW" : status;
        long storeFilter = actor.storeId() == null ? -1L : actor.storeId();
        return db.sql("""
                SELECT * FROM self_handover WHERE kind='RETURN' AND status=?
                 AND (? < 0 OR store_id=?) ORDER BY id DESC
                """).params(wanted, storeFilter, storeFilter).query(this::map).list().stream()
                .map(this::viewOf).toList();
    }

    // ---------- 内部 ----------

    private boolean pendingReturn(long orderId) {
        return db.sql("""
                SELECT 1 FROM self_handover WHERE order_id=? AND kind='RETURN' AND status='PENDING_REVIEW' LIMIT 1
                """).param(orderId).query(Long.class).optional().isPresent();
    }

    private void requireFlag(long storeId, String column, String code) {
        Boolean flag = db.sql("SELECT " + column + " FROM store WHERE id=?").param(storeId).query(Boolean.class).optional().orElse(false);
        if (!Boolean.TRUE.equals(flag)) throw new ResponseStatusException(BAD_REQUEST, code);
    }

    private static void validate(Input input) {
        if (input == null || input.mileageKm() == null || input.mileageKm() < 0 || input.condition() == null
                || input.condition().isBlank() || input.photoIds() == null || input.photoIds().isEmpty()) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_SELF_HANDOVER");
        }
    }

    /** 自助操作必须基于用户当前看到的车辆与订单版本，故障换车后旧页面不能继续提交原车资料。 */
    private void requireCurrentVehicle(Row row, Input input) {
        boolean swapped = db.sql("SELECT id FROM handover WHERE order_id=? AND kind='SWAP' LIMIT 1")
                .param(row.id()).query(Long.class).optional().isPresent();
        if ((input.vehicleId() != null && input.vehicleId() != row.vehicleId())
                || (input.orderVersion() != null && input.orderVersion() != row.orderVersion())
                || (input.vehicleId() == null && swapped))
            throw new ResponseStatusException(CONFLICT, "ORDER_VERSION_CHANGED");
    }

    private static String energy(String value) {
        if (value == null || value.isBlank()) return null;
        String text = value.strip();
        if (!text.matches("\\d{1,3}%?")) throw new ResponseStatusException(BAD_REQUEST, "INVALID_ENERGY_LEVEL");
        return text.endsWith("%") ? text : text + "%";
    }

    private List<Long> validatedPhotos(long userId, List<String> photoIds) {
        Set<Long> ids = new LinkedHashSet<>();
        for (String raw : photoIds) {
            long fileId = files.requireHandoverPhoto(raw);
            Long uploader = db.sql("SELECT uploader_id FROM file_asset WHERE id=?").param(fileId)
                    .query(Long.class).optional().orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "INVALID_PHOTO"));
            if (uploader != userId) throw new ResponseStatusException(BAD_REQUEST, "INVALID_PHOTO");
            ids.add(fileId);
        }
        return new ArrayList<>(ids);
    }

    private long insertHandover(Row row, String kind, long operatorId, long storeId, Input input, Instant at, List<Long> photos) {
        db.sql("""
                INSERT INTO handover(order_id,kind,operator_id,occurred_at,mileage_km,condition_note,model_snapshot,store_id,energy_level,accepted_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """).params(row.id(), kind, operatorId, Timestamp.from(at), input.mileageKm(), input.condition().strip(),
                row.model(), storeId, energy(input.energyLevel()), Timestamp.from(at)).update();
        long handoverId = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        for (long fileId : photos) {
            db.sql("INSERT IGNORE INTO handover_photo(handover_id,file_id) VALUES (?,?)").params(handoverId, fileId).update();
        }
        return handoverId;
    }

    private long insertHandoverFromSub(Row row, long submissionId, long reviewerId, View sub) {
        db.sql("""
                INSERT INTO handover(order_id,kind,operator_id,occurred_at,mileage_km,condition_note,model_snapshot,store_id,energy_level,accepted_at)
                VALUES (?,'IN',?,?,?,?,?,?,?,?)
                """).params(row.id(), reviewerId, Timestamp.from(sub.submittedAt()), sub.mileageKm(),
                sub.conditionNote(), row.model(), row.returnStoreId(), energy(sub.energyLevel()),
                Timestamp.from(clock.instant())).update();
        long handoverId = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        for (String raw : sub.photoIds()) {
            long fileId = files.requireHandoverPhoto(raw);
            db.sql("INSERT IGNORE INTO handover_photo(handover_id,file_id) VALUES (?,?)").params(handoverId, fileId).update();
        }
        return handoverId;
    }

    private long insertSubmission(Row row, long userId, long storeId, String kind, String status, Input input, Instant at,
                                  List<Long> photos, Long handoverId, Long reviewerId) {
        db.sql("""
                INSERT INTO self_handover(order_id,user_id,store_id,kind,status,submitted_at,mileage_km,energy_level,
                  condition_note,parking_spot,photo_ids,reviewer_id,reviewed_at,handover_id,submitted_vehicle,submitted_version)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """).params(row.id(), userId, storeId, kind, status, Timestamp.from(at), input.mileageKm(),
                energy(input.energyLevel()), input.condition().strip(), input.parkingSpot() == null ? null : input.parkingSpot().strip(),
                encode(photos), reviewerId, reviewerId == null ? null : Timestamp.from(at), handoverId, row.vehicleId(), row.orderVersion()).update();
        return db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
    }

    private BigDecimal overdueFee(Row row, Instant actualReturn) {
        try {
            JsonNode quote = json.readTree(row.quoteSnapshot());
            BigDecimal dailyPrice = new BigDecimal(quote.get("dailyPrice").asText());
            if (row.startAt() != null) {
                var rule = db.sql("SELECT overdue_hour_rate, grace_minutes FROM pricing_version WHERE id=?")
                        .param(row.pricingId()).query((rs, n) -> new Object[]{rs.getBigDecimal("overdue_hour_rate"),
                        rs.getInt("grace_minutes")}).single();
                return HandoverService.timedOverdueFee(row.endAt(), actualReturn, dailyPrice,
                        (BigDecimal) rule[0], (Integer) rule[1]);
            }
            long days = HandoverService.overdueDays(row.endDate(), actualReturn.atZone(ZONE).toLocalDate());
            return HandoverService.overdueFee(dailyPrice, days);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("报价快照无效", e);
        }
    }

    private long addEvent(Row row, String action, String role, String reason, Map<String, Object> payload) {
        long event = events.append(row.id(), action, row.status().name(), row.status().name(),
                null, role, reason, encode(payload));
        notifications(row, event, reason);
        return event;
    }

    private void notifications(Row row, long event, String text) {
        messages.write(row.userId(), event, "订单 " + row.orderNo() + " " + text);
    }

    /** 待复核会暂停该车后续新约，通知目标还车店（总部同步可见）及时处理，避免后单被搁置。 */
    private void notifyReturnStore(Row row, long event, String text) {
        db.sql("""
                SELECT id FROM user_account
                 WHERE role='ADMIN' AND status='ACTIVE' AND (store_id IS NULL OR store_id=?)
                """).param(row.returnStoreId()).query(Long.class).list()
                .forEach(admin -> messages.write(admin, event, "订单 " + row.orderNo() + " " + text));
    }

    private View load(long id) {
        return db.sql("SELECT * FROM self_handover WHERE id=?").param(id).query(this::map).optional()
                .map(this::viewOf).orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "SUBMISSION_NOT_FOUND"));
    }

    private record RowSub(long id, long orderId, long userId, long storeId, String kind, String status,
                          Timestamp submittedAt, int mileageKm, String energyLevel, String conditionNote,
                          String parkingSpot, String photoIds, String rejectReason, Long reviewerId,
                          Timestamp reviewedAt, Long handoverId, Timestamp createdAt) {}

    private RowSub map(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new RowSub(rs.getLong("id"), rs.getLong("order_id"), rs.getLong("user_id"), rs.getLong("store_id"),
                rs.getString("kind"), rs.getString("status"), rs.getTimestamp("submitted_at"), rs.getInt("mileage_km"),
                rs.getString("energy_level"), rs.getString("condition_note"), rs.getString("parking_spot"),
                rs.getString("photo_ids"), rs.getString("reject_reason"), (Long) rs.getObject("reviewer_id"),
                rs.getTimestamp("reviewed_at"), (Long) rs.getObject("handover_id"), rs.getTimestamp("created_at"));
    }

    private List<String> photoList(String raw) {
        try {
            List<Long> ids = json.readValue(raw, json.getTypeFactory().constructCollectionType(List.class, Long.class));
            return ids.stream().map(String::valueOf).toList();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("照片列表无效", e);
        }
    }

    private View viewOf(RowSub s) {
        return new View(s.id(), s.orderId(), s.kind(), s.status(), s.submittedAt().toInstant(), s.mileageKm(),
                s.energyLevel(), s.conditionNote(), s.parkingSpot(), photoList(s.photoIds()), s.rejectReason(),
                s.reviewerId(), s.reviewedAt() == null ? null : s.reviewedAt().toInstant(), s.handoverId(),
                s.createdAt() == null ? null : s.createdAt().toInstant());
    }

    private View view(long id) { return load(id); }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String text(String value, boolean required) {
        String text = value == null ? "" : value.strip();
        if ((required && text.isBlank()) || text.length() > 300)
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_REASON");
        return text.isEmpty() ? null : text;
    }

    private static void requireAdmin(UserView actor) {
        if (!"ADMIN".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
    }
}
