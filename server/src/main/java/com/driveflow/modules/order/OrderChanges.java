package com.driveflow.modules.order;

import com.driveflow.common.IdempotencyService;
import com.driveflow.modules.message.OrderNotifications;
import com.driveflow.modules.order.OrderData.Decision;
import com.driveflow.modules.order.OrderData.Page;
import com.driveflow.modules.order.OrderData.Row;
import com.driveflow.modules.pricing.BookingPricing;
import com.driveflow.modules.pricing.BookingPricing.ChangeLine;
import com.driveflow.modules.pricing.BookingPricing.Item;
import com.driveflow.modules.pricing.BookingPricing.Priced;
import com.driveflow.modules.pricing.BookingPricing.Quote;
import com.driveflow.modules.pricing.PromotionPricing;
import com.driveflow.modules.trace.OrderEvents;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.file.FileStorageService;
import com.driveflow.modules.user.license.DriverLicenseService;
import com.driveflow.modules.vehicle.VehicleLifecycle;
import com.driveflow.modules.workflow.ReservationWorkflow.Scope;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.springframework.http.HttpStatus.*;
import static com.driveflow.modules.pricing.BookingPricing.CHANGE_QUOTE_TTL;

/**
 * T17 取车前改单、在租续租与故障换车。每单同时最多一笔待处理申请，提交不预占新增时段，
 * 审核/确认时锁车重查订单版本、时限、库存、路线与报价；任一步失败保留有效原单。
 */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class OrderChanges {
    private static final ZoneId ZONE = Availability.ZONE;
    private static final long MAX_MINUTES = 90L * 24 * 60;

    public enum Kind { MODIFY, EXTEND, SWAP }
    public record Target(OffsetDateTime startAt, OffsetDateTime endAt, Long returnStoreId, Long vehicleId,
                         Long planVersionId) {}
    public record QuoteInput(Kind kind, Target target) {}
    public record SubmitInput(Kind kind, Target target, Integer orderVersion, String quoteFingerprint,
                              Boolean releaseConfirm) {}
    public record SwapInspection(Integer mileageKm, String condition, List<String> photoIds) {}
    public record SwapEvidence(SwapInspection original, SwapInspection replacement, Long operatorId) {
        public SwapEvidence(SwapInspection original, SwapInspection replacement) {
            this(original, replacement, null);
        }
    }
    public record SwapInput(Long vehicleId, String reason, SwapEvidence evidence) {}
    public record SwapClosure(String reason) {}
    public record SwapCandidate(String id, String model, String category, String dailyPrice) {}
    public record Review(Decision decision, String reason,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Boolean simulatePaymentFailure) {
        public Review(Decision decision, String reason) {
            this(decision, reason, null);
        }
    }
    public record AppointmentView(long id, long storeId, LocalDate appointmentDate, int startHour, String status) {}
    public record QuoteView(String kind, int orderVersion, String originalPayable, String proposedPayable,
                            String delta, Quote originalQuote, Quote proposedQuote,
                            List<AppointmentView> affectedAppointments, boolean releaseRequired, Instant validUntil,
                            List<ChangeLine> lines) {}
    public record ChangeView(long id, long orderId, String kind, String status, int orderVersion,
                             OffsetDateTime newStartAt, OffsetDateTime newEndAt, Long newReturnStoreId,
                             Long newVehicleId, String delta, List<Long> releaseAppointments,
                             boolean releaseConfirmed, String reason, String createdAt, String decidedAt,
                             Quote newQuote, @JsonInclude(JsonInclude.Include.NON_NULL) Instant validUntil,
                             @JsonInclude(JsonInclude.Include.NON_NULL) SwapEvidence swapEvidence,
                             @JsonInclude(JsonInclude.Include.NON_NULL) List<ChangeLine> lines)
            implements IdempotencyService.Resource {
        public String resourceId() { return String.valueOf(id); }
    }
    public record Task(String taskId, String orderId, String orderNo, Instant createdAt, String status, Instant validUntil) {}

    private final OrderStore store;
    private final OrderService orders;
    private final Availability availability;
    private final BookingPricing pricing;
    private final PromotionPricing promotions;
    private final OrderEvents events;
    private final OrderNotifications messages;
    private final IdempotencyService retries;
    private final OrderPaymentPort payments;
    private final DriverLicenseService licenses;
    private final VehicleLifecycle lifecycle;
    private final FileStorageService files;
    private final JdbcClient db;
    private final ObjectMapper json;

    public OrderChanges(OrderStore store, OrderService orders, Availability availability, BookingPricing pricing,
                        PromotionPricing promotions,
                        OrderEvents events, OrderNotifications messages, IdempotencyService retries,
                        OrderPaymentPort payments, DriverLicenseService licenses, VehicleLifecycle lifecycle,
                        FileStorageService files, JdbcClient db, ObjectMapper json) {
        this.store = store;
        this.orders = orders;
        this.availability = availability;
        this.pricing = pricing;
        this.promotions = promotions;
        this.events = events;
        this.messages = messages;
        this.retries = retries;
        this.payments = payments;
        this.licenses = licenses;
        this.lifecycle = lifecycle;
        this.files = files;
        this.db = db;
        this.json = json;
    }

    private record Proposal(Kind kind, Instant newStartAt, Instant newEndAt, Long returnStoreId, Long vehicleId,
                            Long planId, long pricingId, Quote oldQuote, Quote newQuote, BigDecimal delta,
                            BigDecimal rentAmount, BigDecimal relocationFee, String vehicleSnapshot,
                            List<Long> affectedIds) {}
    private record AppointmentRow(long id, long storeId, LocalDate appointmentDate, int startHour, String status) {}
    private record QuoteTicket(String priceFingerprint, String releaseAppointments, Timestamp validUntil) {}
    private record ChangeRow(long id, long orderId, Kind kind, String status, int orderVersion, Timestamp newStartAt,
                             Timestamp newEndAt, Long newReturnStoreId, Long newVehicleId, Long planVersionId,
                             boolean releaseConfirm, String releaseAppointments, String oldQuoteSnapshot,
                             String newQuoteSnapshot, String quoteFingerprint, BigDecimal delta, String reason,
                             Long reviewerId, Timestamp decidedAt, Timestamp createdAt, Timestamp quoteValidUntil,
                             String swapEvidence) {}

    // ---------- 查询 ----------

    @Transactional(readOnly = true)
    public Page<Task> tasks(UserView actor, Kind kind, Scope scope, int page, int size) {
        requireAdmin(actor);
        if (kind == Kind.SWAP) throw new ResponseStatusException(BAD_REQUEST, "INVALID_KIND");
        String taskStatus = """
                CASE WHEN c.status='PENDING' AND c.quote_valid_until<=:now THEN 'EXPIRED' ELSE c.status END
                """;
        String from = """
                 FROM order_change c JOIN rental_order o ON o.id=c.order_id
                 WHERE c.kind=:kind AND (:storeId IS NULL OR o.pickup_store_id=:storeId) AND
                """ + " (" + taskStatus + ") " + (scope == Scope.PENDING ? "= 'PENDING'" : "<> 'PENDING'");
        var count = db.sql("SELECT COUNT(*)" + from);
        var query = db.sql("SELECT c.id,c.order_id,o.order_no,c.created_at,c.quote_valid_until, "
                + taskStatus + " AS task_status" + from
                + " ORDER BY c.created_at DESC,c.id DESC LIMIT :size OFFSET :offset");
        var now = Timestamp.from(availability.now());
        for (var statement : List.of(count, query)) {
            statement.param("kind", kind.name()).param("storeId", actor.storeId()).param("now", now);
        }
        return new Page<>(query.param("size", size).param("offset", (page - 1L) * size)
                .query((rs, n) -> new Task(rs.getString("id"), rs.getString("order_id"), rs.getString("order_no"),
                        rs.getTimestamp("created_at").toInstant(), rs.getString("task_status"),
                        instant(rs.getTimestamp("quote_valid_until")))).list(), page, size, count.query(Long.class).single());
    }

    public List<ChangeView> list(UserView actor, long orderId) {
        orders.requireVisible(orderId, actor, "ADMIN".equals(actor.role()));
        return db.sql("""
                SELECT id,order_id,kind,status,order_version,new_start_at,new_end_at,new_return_store_id,new_vehicle_id,
                       plan_version_id,release_confirm,release_appointments,old_quote_snapshot,new_quote_snapshot,
                       quote_fingerprint,delta,reason,reviewer_id,decided_at,created_at,quote_valid_until,swap_evidence
                  FROM order_change WHERE order_id=? ORDER BY id DESC
                """).param(orderId).query(this::mapChange).list().stream().map(this::view).toList();
    }

    public QuoteView quote(UserView actor, long id, QuoteInput input) {
        if (input == null || input.kind() == null || input.target() == null) throw new ResponseStatusException(BAD_REQUEST, "INVALID_TARGET");
        if (!"USER".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        if (input.kind() == Kind.SWAP) throw new ResponseStatusException(BAD_REQUEST, "INVALID_KIND");
        Row row = orders.requireVisible(id, actor, false);
        Proposal p = proposal(row, input.kind(), input.target());
        String token = UUID.randomUUID().toString();
        Instant validUntil = availability.now().plus(CHANGE_QUOTE_TTL).truncatedTo(ChronoUnit.MILLIS);
        db.sql("""
                INSERT INTO order_change_quote(token,order_id,order_version,kind,price_fingerprint,release_appointments,valid_until)
                VALUES (?,?,?,?,?,?,?)
                """).params(token, id, row.orderVersion(), input.kind().name(), p.newQuote().quoteFingerprint(),
                appointmentIds(p.affectedIds()), Timestamp.from(validUntil)).update();
        BigDecimal original = row.rentAmount().add(row.relocationFee()).setScale(2, RoundingMode.HALF_UP);
        return new QuoteView(input.kind().name(), row.orderVersion(), original.toPlainString(),
                p.newQuote().total(), p.delta().toPlainString(), p.oldQuote(), p.newQuote().withFingerprint(token),
                affectedView(p.affectedIds()), !p.affectedIds().isEmpty(), validUntil,
                BookingPricing.quoteDifference(p.oldQuote(), p.newQuote()));
    }

    // ---------- 用户提交改单 / 续租 ----------

    public ChangeView submit(UserView actor, long id, UUID key, SubmitInput input) {
        if (!"USER".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        long userId = Long.parseLong(actor.id());
        return retries.execute(userId, "POST /orders/" + id + "/changes", key, input, ChangeView.class, () -> {
            Row row = orders.lock(id);
            if (row.userId() != userId) throw new ResponseStatusException(NOT_FOUND, "ORDER_NOT_FOUND");
            if (input == null || input.kind() == null || input.target() == null || input.orderVersion() == null
                    || input.quoteFingerprint() == null || input.quoteFingerprint().isBlank()) {
                throw new ResponseStatusException(BAD_REQUEST, "INVALID_TARGET");
            }
            if (input.kind() == Kind.SWAP) throw new ResponseStatusException(BAD_REQUEST, "INVALID_KIND");
            if (input.orderVersion() != row.orderVersion()) throw new ResponseStatusException(CONFLICT, "ORDER_VERSION_CHANGED");
            var ticket = db.sql("""
                    SELECT price_fingerprint,release_appointments,valid_until FROM order_change_quote
                     WHERE token=? AND order_id=? AND order_version=? AND kind=?
                    """).params(input.quoteFingerprint(), id, row.orderVersion(), input.kind().name())
                    .query((rs, n) -> new QuoteTicket(rs.getString(1), rs.getString(2), rs.getTimestamp(3))).optional()
                    .orElseThrow(() -> new ResponseStatusException(CONFLICT, "CHANGE_QUOTE_EXPIRED"));
            requireUnexpired(ticket.validUntil());
            Proposal p = proposal(row, input.kind(), input.target());
            if (!p.newQuote().quoteFingerprint().equals(ticket.priceFingerprint())) {
                throw new ResponseStatusException(CONFLICT, "PRICE_CHANGED");
            }
            if (!appointmentIds(p.affectedIds()).equals(ticket.releaseAppointments())) {
                throw new ResponseStatusException(CONFLICT, "CHANGE_APPOINTMENTS_CHANGED");
            }
            checkAvailability(row, p);
            if (!p.affectedIds().isEmpty() && !Boolean.TRUE.equals(input.releaseConfirm())) {
                throw new ResponseStatusException(CONFLICT, "RELEASE_CONFIRM_REQUIRED");
            }
            String action = input.kind() == Kind.MODIFY ? "CHANGE_SUBMIT" : "EXTEND_SUBMIT";
            String text = input.kind() == Kind.MODIFY
                    ? "订单 " + row.orderNo() + " 已提交改单申请，等待门店审核"
                    : "订单 " + row.orderNo() + " 已提交续租申请，等待门店审核";
            requireUnexpired(ticket.validUntil());
            expirePending(id);
            return insertPending(row, p, input.kind(), userId, actor.role(),
                    action, text, p.affectedIds(), Boolean.TRUE.equals(input.releaseConfirm()), null, ticket.validUntil(), null);
        });
    }

    // ---------- 门店审核改单 / 续租 ----------

    public ChangeView decide(UserView actor, long id, long changeId, UUID key, Review input) {
        requireAdmin(actor);
        return retries.execute(Long.parseLong(actor.id()), "POST /admin/orders/" + id + "/changes/" + changeId + "/decision",
                key, input, ChangeView.class, () -> {
                    if (input == null || input.decision() == null) throw new ResponseStatusException(BAD_REQUEST, "INVALID_REASON");
                    Row row = orders.lock(id);
                    actor.requireStore(row.pickupStoreId());
                    ChangeRow ch = load(changeId);
                    if (ch.orderId() != id) throw new ResponseStatusException(BAD_REQUEST, "INVALID_CHANGE");
                    if (!"PENDING".equals(ch.status())) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                    if (ch.kind() == Kind.SWAP) throw new ResponseStatusException(BAD_REQUEST, "SWAP_CONFIRMED_BY_USER");
                    requireUnexpired(ch.quoteValidUntil());
                    if (ch.orderVersion() != row.orderVersion()) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                    String reason = reason(input.reason(), input.decision() == Decision.REJECT);
                    String label = ch.kind() == Kind.MODIFY ? "改单" : "续租";
                    if (input.decision() == Decision.REJECT) {
                        finish(ch, "REJECTED", reason, Long.parseLong(actor.id()));
                        long event = events.append(id, ch.kind() == Kind.MODIFY ? "CHANGE_REJECT" : "EXTEND_REJECT",
                                row.status().name(), row.status().name(), Long.parseLong(actor.id()), actor.role(), reason,
                                store.encode(Map.of("changeId", changeId)));
                        messages.write(row.userId(), event, "订单 " + row.orderNo() + " 的" + label + "申请已被拒绝"
                                + (reason == null ? "" : "：" + reason));
                        return view(load(changeId));
                    }
                    Target target = targetOf(ch);
                    Proposal p = proposal(row, ch.kind(), target);
                    if (!p.newQuote().quoteFingerprint().equals(ch.quoteFingerprint())) {
                        throw new ResponseStatusException(CONFLICT, "PRICE_CHANGED");
                    }
                    if (!p.affectedIds().equals(releaseAppointments(ch))) {
                        throw new ResponseStatusException(CONFLICT, "CHANGE_APPOINTMENTS_CHANGED");
                    }
                    checkAvailability(row, p);
                    requireUnexpired(ch.quoteValidUntil());
                    apply(actor, row, ch, p, reason, Boolean.TRUE.equals(input.simulatePaymentFailure()));
                    return view(load(changeId));
                });
    }

    // ---------- 门店提议换车（故障换车，用户确认） ----------

    @Transactional(readOnly = true)
    public List<SwapCandidate> swapCandidates(UserView actor, long id) {
        Row row = orders.requireVisible(id, actor, true);
        actor.requireStore(row.pickupStoreId());
        Instant now = availability.now();
        requireSwappable(row, now);
        var candidates = db.sql("""
                SELECT CAST(v.id AS CHAR) AS id,v.model,v.category,CAST(v.daily_price AS CHAR) AS daily_price
                  FROM vehicle v JOIN vehicle original ON original.id=?
                 WHERE v.id<>original.id AND v.current_store_id=? AND v.status='LISTED' AND v.daily_price>=?
                 ORDER BY (v.category=original.category) DESC,v.daily_price,v.id
                """).params(row.vehicleId(), row.pickupStoreId(), new BigDecimal(readQuote(row).dailyPrice()))
                .query(SwapCandidate.class).list();
        Instant from = row.status() == OrderStatus.RENTING ? now : row.startAt();
        var blocked = availability.blockedAt(candidates.stream().map(c -> Long.valueOf(c.id())).toList(),
                from, row.endAt(), row.returnStoreId());
        return candidates.stream().filter(c -> !blocked.contains(Long.valueOf(c.id()))).toList();
    }

    public ChangeView proposeSwap(UserView actor, long id, UUID key, SwapInput input) {
        requireAdmin(actor);
        return retries.execute(Long.parseLong(actor.id()), "POST /admin/orders/" + id + "/changes", key, input,
                ChangeView.class, () -> {
                    if (input == null || input.vehicleId() == null) throw new ResponseStatusException(BAD_REQUEST, "INVALID_TARGET");
                    String reason = reason(input.reason(), true);
                    actor.requireStore(orders.requireVisible(id, actor, true).pickupStoreId());
                    Row row = orders.lock(id, input.vehicleId());
                    actor.requireStore(row.pickupStoreId());
                    Proposal p = proposal(row, Kind.SWAP, new Target(null, null, null, input.vehicleId(), null));
                    long actorId = Long.parseLong(actor.id());
                    SwapEvidence evidence = requireEvidence(row, input.evidence(), actorId);
                    checkAvailability(row, p);
                    String text = "订单 " + row.orderNo() + " 因车辆故障提供替代车辆，请确认是否接受";
                    expirePending(id);
                    return insertPending(row, p, Kind.SWAP, actorId, actor.role(),
                            "SWAP_PROPOSE", text, List.of(), false, reason, null, evidence);
                });
    }

    public ChangeView closeSwap(UserView actor, long id, long changeId, UUID key, SwapClosure input, boolean withdraw) {
        if (withdraw) requireAdmin(actor);
        else if (!"USER".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        long actorId = Long.parseLong(actor.id());
        String action = withdraw ? "SWAP_WITHDRAW" : "SWAP_REJECT";
        return retries.execute(actorId, action + " /orders/" + id + "/changes/" + changeId, key, input,
                ChangeView.class, () -> {
                    Row row = orders.lock(id);
                    if (withdraw) actor.requireStore(row.pickupStoreId());
                    else if (row.userId() != actorId) throw new ResponseStatusException(NOT_FOUND, "ORDER_NOT_FOUND");
                    ChangeRow ch = load(changeId);
                    requirePendingSwap(ch, id);
                    String note = reason(input == null ? null : input.reason(), true);
                    finish(ch, withdraw ? "CANCELLED" : "REJECTED", note, actorId);
                    long event = events.append(id, action, row.status().name(), row.status().name(),
                            actorId, actor.role(), note, store.encode(Map.of("changeId", changeId)));
                    messages.write(row.userId(), event, "订单 " + row.orderNo()
                            + (withdraw ? " 的换车提议已撤回：" : " 的换车提议已拒绝：") + note);
                    return view(load(changeId));
                });
    }

    private static void requirePendingSwap(ChangeRow ch, long id) {
        if (ch.orderId() != id) throw new ResponseStatusException(NOT_FOUND, "CHANGE_NOT_FOUND");
        if (!"PENDING".equals(ch.status()) || ch.kind() != Kind.SWAP)
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
    }

    private SwapEvidence requireEvidence(Row row, SwapEvidence evidence, long actorId) {
        if (evidence == null) throw new ResponseStatusException(BAD_REQUEST, "SWAP_EVIDENCE_REQUIRED");
        SwapInspection original = requireInspection(evidence.original(), actorId);
        SwapInspection replacement = requireInspection(evidence.replacement(), actorId);
        if (original.photoIds().stream().anyMatch(replacement.photoIds()::contains))
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_PHOTO");
        if (row.status() == OrderStatus.RENTING) orders.requireReturnMileage(row.id(), original.mileageKm());
        return new SwapEvidence(original, replacement, actorId);
    }

    private SwapInspection requireInspection(SwapInspection inspection, long actorId) {
        if (inspection == null || inspection.mileageKm() == null || inspection.mileageKm() < 0
                || inspection.condition() == null || inspection.condition().isBlank()
                || inspection.condition().strip().length() > 500 || inspection.photoIds() == null
                || inspection.photoIds().isEmpty() || inspection.photoIds().size() > 8) {
            throw new ResponseStatusException(BAD_REQUEST, "SWAP_EVIDENCE_REQUIRED");
        }
        List<String> ids = inspection.photoIds().stream().map(id -> Long.toString(files.requireOwnHandoverPhoto(id, actorId))).toList();
        if (new HashSet<>(ids).size() != ids.size()) throw new ResponseStatusException(BAD_REQUEST, "INVALID_PHOTO");
        return new SwapInspection(inspection.mileageKm(), inspection.condition().strip(), ids);
    }

    public ChangeView confirmSwap(UserView actor, long id, long changeId, UUID key) {
        if (!"USER".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        long userId = Long.parseLong(actor.id());
        return retries.execute(userId, "POST /orders/" + id + "/changes/" + changeId + "/confirm", key,
                Map.of("changeId", changeId), ChangeView.class, () -> {
                    orders.requireVisible(id, actor, false);
                    ChangeRow candidate = load(changeId);
                    if (candidate.orderId() != id) throw new ResponseStatusException(BAD_REQUEST, "INVALID_CHANGE");
                    Row row = orders.lock(id, candidate.newVehicleId());
                    ChangeRow ch = load(changeId);
                    requirePendingSwap(ch, id);
                    if (ch.swapEvidence() == null) throw new ResponseStatusException(CONFLICT, "SWAP_EVIDENCE_REQUIRED");
                    if (ch.orderVersion() != row.orderVersion()) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                    Proposal p = proposal(row, Kind.SWAP, targetOf(ch));
                    if (!p.newQuote().quoteFingerprint().equals(ch.quoteFingerprint())) {
                        throw new ResponseStatusException(CONFLICT, "PRICE_CHANGED");
                    }
                    checkAvailability(row, p);
                    apply(actor, row, ch, p, ch.reason(), false);
                    return view(load(changeId));
                });
    }

    // ---------- 报价与校验 ----------

    /** 按目标租期、实际车辆挡位重新校验驾驶资格，开始日和归还日均含。 */
    private void requireLicense(Row row, Instant from, Instant through, long vehicleId, String reason) {
        LocalDate start = from.atZone(ZONE).toLocalDate();
        LocalDate end = through.atZone(ZONE).toLocalDate();
        String gearbox = db.sql("SELECT gearbox FROM vehicle WHERE id=?")
                .param(vehicleId).query(String.class).single();
        if (!licenses.eligibility(row.userId(), start, end, DriverLicenseService.requiredClass(gearbox)).eligible()) {
            throw new ResponseStatusException(CONFLICT, reason);
        }
    }

    private Proposal proposal(Row row, Kind kind, Target t) {
        if (row.startAt() == null) throw new ResponseStatusException(BAD_REQUEST, "ONLY_TIMED_ORDER");
        Instant now = availability.now();
        return switch (kind) {
            case MODIFY -> modifyProposal(row, t, now);
            case EXTEND -> extendProposal(row, t, now);
            case SWAP -> swapProposal(row, t, now);
        };
    }

    private Proposal modifyProposal(Row row, Target t, Instant now) {
        if (row.status() != OrderStatus.APPROVED) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        if (!now.isBefore(row.startAt())) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        if (t == null || t.startAt() == null || t.endAt() == null || (t.vehicleId() != null && t.vehicleId() != row.vehicleId())) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_TARGET");
        }
        long dest = t.returnStoreId() == null ? row.returnStoreId() : t.returnStoreId();
        availability.validateTime(t.startAt(), t.endAt());
        availability.validateBusinessHours(row.pickupStoreId(), t.startAt());
        availability.validateBusinessHours(dest, t.endAt());
        requireLicense(row, t.startAt().toInstant(), t.endAt().toInstant(), row.vehicleId(), "LICENSE_REQUIRED");
        Quote old = readQuote(row);
        Long planId = t.planVersionId() != null ? t.planVersionId() : old.protectionPlanId();
        var vehicle = pricing.lockVehicle(row.vehicleId());
        Priced priced = pricing.routeAt(vehicle, t.startAt(), t.endAt(), row.pickupStoreId(), dest, planId, row.userId());
        Quote nq = promotions.retainPromotions(old, priced.quote(), row.couponCode());
        BigDecimal oldPayable = row.rentAmount().add(row.relocationFee());
        BigDecimal total = new BigDecimal(nq.total()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal delta = total.subtract(oldPayable).setScale(2, RoundingMode.HALF_UP);
        BigDecimal rent = total.subtract(new BigDecimal(nq.relocationFee())).setScale(2, RoundingMode.HALF_UP);
        List<Long> affected = dest != row.returnStoreId()
                ? activeAppointments(row.id()).stream().map(AppointmentRow::id).toList() : List.of();
        return new Proposal(Kind.MODIFY, t.startAt().toInstant(), t.endAt().toInstant(), dest, row.vehicleId(),
                planId, priced.pricingId(), old, nq, delta, rent, new BigDecimal(nq.relocationFee()),
                store.encode(new BookingPricing.Vehicle(row.vehicleId(), null, null, row.model(),
                        new BigDecimal(nq.dailyPrice()), "LISTED")), affected);
    }

    private Proposal extendProposal(Row row, Target t, Instant now) {
        if (row.status() != OrderStatus.RENTING) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        if (db.sql("""
                SELECT 1 FROM self_handover WHERE order_id=? AND kind='RETURN' AND status='PENDING_REVIEW' LIMIT 1
                """).param(row.id()).query(Long.class).optional().isPresent()) {
            throw new ResponseStatusException(CONFLICT, "SELF_RETURN_PENDING");
        }
        if (!now.isBefore(row.endAt())) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        if (t == null || t.endAt() == null) throw new ResponseStatusException(BAD_REQUEST, "INVALID_TIME_RANGE");
        if ((t.startAt() != null && !t.startAt().toInstant().equals(row.startAt()))
                || (t.returnStoreId() != null && t.returnStoreId() != row.returnStoreId())
                || (t.vehicleId() != null && t.vehicleId() != row.vehicleId())) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_TARGET");
        }
        if (!t.endAt().toInstant().isAfter(row.endAt()) || !t.endAt().toInstant().isAfter(now)) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_TIME_RANGE");
        }
        OffsetDateTime origStart = OffsetDateTime.ofInstant(row.startAt(), ZONE);
        availability.validateSpan(origStart, t.endAt());
        availability.validateBusinessHours(row.returnStoreId(), t.endAt());
        requireLicense(row, row.startAt(), t.endAt().toInstant(), row.vehicleId(), "RENEWAL_LICENSE_REQUIRED");
        Quote old = withCurrentReturn(row, readQuote(row));
        var vehicle = pricing.lockVehicle(row.vehicleId());
        Priced priced = pricing.routeRenewal(vehicle, row.pricingId(), old.protectionPlanId(),
                OffsetDateTime.ofInstant(row.endAt(), ZONE), t.endAt());
        Quote seg = priced.quote();
        Quote merged = merge(old, seg);
        BigDecimal delta = new BigDecimal(seg.total()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal rent = row.rentAmount().add(delta).setScale(2, RoundingMode.HALF_UP);
        LocalDateTime newEndLocal = LocalDateTime.ofInstant(t.endAt().toInstant(), ZONE);
        List<Long> affected = activeAppointments(row.id()).stream()
                .filter(a -> a.appointmentDate().atTime(a.startHour(), 0).isBefore(newEndLocal))
                .map(AppointmentRow::id).toList();
        return new Proposal(Kind.EXTEND, row.startAt(), t.endAt().toInstant(), row.returnStoreId(), row.vehicleId(),
                old.protectionPlanId(), row.pricingId(), old, merged, delta, rent, row.relocationFee(),
                store.encode(vehicle), affected);
    }

    private static void requireSwappable(Row row, Instant now) {
        if (row.startAt() == null) throw new ResponseStatusException(BAD_REQUEST, "ONLY_TIMED_ORDER");
        if ((row.status() != OrderStatus.APPROVED && row.status() != OrderStatus.RENTING)
                || !now.isBefore(row.status() == OrderStatus.APPROVED ? Availability.pickupDeadline(row) : row.endAt())) {
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        }
    }

    private Proposal swapProposal(Row row, Target t, Instant now) {
        requireSwappable(row, now);
        if (t == null || t.vehicleId() == null || t.vehicleId() == row.vehicleId()
                || t.startAt() != null || t.endAt() != null
                || (t.returnStoreId() != null && t.returnStoreId() != row.returnStoreId())) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_TARGET");
        }
        var nv = pricing.lockVehicle(t.vehicleId());
        if (!"LISTED".equals(nv.status()) || pricing.location(nv.id()) != row.pickupStoreId()) {
            throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        }
        requireLicense(row, row.startAt(), row.endAt(), nv.id(), "LICENSE_REQUIRED");
        Quote old = readQuote(row);
        if (nv.dailyPrice().compareTo(new BigDecimal(old.dailyPrice())) < 0) {
            throw new ResponseStatusException(BAD_REQUEST, "VEHICLE_DOWNGRADE");
        }
        OffsetDateTime startAt = OffsetDateTime.ofInstant(row.startAt(), ZONE);
        OffsetDateTime endAt = OffsetDateTime.ofInstant(row.endAt(), ZONE);
        Priced priced = pricing.routeAt(nv, startAt, endAt, row.pickupStoreId(), row.returnStoreId(),
                old.protectionPlanId(), row.userId());
        Quote nq = promotions.retainPromotions(old, priced.quote(), row.couponCode());
        BigDecimal oldPayable = row.rentAmount().add(row.relocationFee());
        BigDecimal total = new BigDecimal(nq.total()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal delta = total.subtract(oldPayable).setScale(2, RoundingMode.HALF_UP);
        BigDecimal rent = total.subtract(new BigDecimal(nq.relocationFee())).setScale(2, RoundingMode.HALF_UP);
        return new Proposal(Kind.SWAP, row.startAt(), row.endAt(), row.returnStoreId(), t.vehicleId(),
                old.protectionPlanId(), priced.pricingId(), old, nq, delta, rent, new BigDecimal(nq.relocationFee()),
                store.encode(nv), List.of());
    }

    private void checkAvailability(Row row, Proposal p) {
        Instant now = availability.now();
        switch (p.kind()) {
            case MODIFY -> {
                if (!availability.blockedAt(List.of(row.vehicleId()), p.newStartAt(), p.newEndAt(), p.returnStoreId(),
                        row.id()).isEmpty()) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
            }
            case EXTEND -> {
                if (!availability.blockedAt(List.of(row.vehicleId()), row.endAt(), p.newEndAt(), row.returnStoreId(),
                        row.id()).isEmpty()) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
            }
            case SWAP -> {
                Instant from = row.status() == OrderStatus.RENTING ? now : p.newStartAt();
                if (!availability.blockedAt(List.of(p.vehicleId()), from, p.newEndAt(), p.returnStoreId(), null).isEmpty()) {
                    throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
                }
            }
        }
    }

    // ---------- 写入 ----------

    private void expirePending(long orderId) {
        var now = Timestamp.from(availability.now());
        db.sql("""
                UPDATE order_change SET status='EXPIRED',decided_at=quote_valid_until
                 WHERE order_id=? AND status='PENDING' AND quote_valid_until<=?
                """).params(orderId, now).update();
    }

    private static String appointmentIds(List<Long> ids) {
        return ids.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
    }

    private boolean expired(Timestamp validUntil) {
        return validUntil != null && !validUntil.toInstant().isAfter(availability.now());
    }

    private void requireUnexpired(Timestamp validUntil) {
        if (expired(validUntil)) throw new ResponseStatusException(CONFLICT, "CHANGE_QUOTE_EXPIRED");
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private ChangeView insertPending(Row row, Proposal p, Kind kind, long actorId, String role,
                                     String action, String notification, List<Long> affected, boolean releaseConfirm,
                                     String reason, Timestamp quoteValidUntil, SwapEvidence evidence) {
        try {
            db.sql("""
                    INSERT INTO order_change(order_id,kind,order_version,status,old_start_at,old_end_at,old_return_store_id,old_vehicle_id,new_start_at,new_end_at,
                      new_return_store_id,new_vehicle_id,plan_version_id,release_confirm,release_appointments,
                      old_quote_snapshot,new_quote_snapshot,quote_fingerprint,delta,reason,quote_valid_until,swap_evidence)
                    VALUES (?,?,?,'PENDING',?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """).params(row.id(), kind.name(), row.orderVersion(),
                    row.startAt() == null ? null : Timestamp.from(row.startAt()),
                    row.endAt() == null ? null : Timestamp.from(row.endAt()), row.returnStoreId(), row.vehicleId(),
                    Timestamp.from(p.newStartAt()), Timestamp.from(p.newEndAt()),
                    p.returnStoreId(), p.vehicleId(), p.planId(), releaseConfirm,
                    affected.isEmpty() ? null : appointmentIds(affected),
                    store.encode(p.oldQuote()), store.encode(p.newQuote()), p.newQuote().quoteFingerprint(),
                    p.delta().setScale(2, RoundingMode.HALF_UP), reason, quoteValidUntil,
                    evidence == null ? null : store.encode(evidence)).update();
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(CONFLICT, "CHANGE_PENDING");
        }
        long changeId = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        long event = events.append(row.id(), action, row.status().name(), row.status().name(), actorId, role, null,
                store.encode(Map.of("changeId", changeId, "kind", kind.name(), "delta", p.delta().toPlainString())));
        messages.write(row.userId(), event, notification);
        return view(load(changeId));
    }

    private void finish(ChangeRow ch, String status, String reason, long actorId) {
        int updated = db.sql("""
                UPDATE order_change SET status=?,reason=COALESCE(?,reason),reviewer_id=?,decided_at=NOW(3)
                 WHERE id=? AND status='PENDING'
                """).params(status, reason, actorId, ch.id()).update();
        if (updated != 1) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
    }

    private void apply(UserView actor, Row row, ChangeRow ch, Proposal p, String reason, boolean simulatePaymentFailure) {
        long actorId = Long.parseLong(actor.id());
        int updated;
        switch (p.kind()) {
            case MODIFY -> {
                updated = db.sql("""
                        UPDATE rental_order SET start_at=?,end_at=?,start_date=?,end_date=?,return_store_id=?,
                               relocation_fee=?,rent_amount=?,quote_snapshot=?,pricing_id=?,order_version=order_version+1
                         WHERE id=? AND order_version=?
                        """).params(Timestamp.from(p.newStartAt()), Timestamp.from(p.newEndAt()),
                        p.newStartAt().atZone(ZONE).toLocalDate(), p.newEndAt().atZone(ZONE).toLocalDate(),
                        p.returnStoreId(), p.relocationFee(), p.rentAmount(), store.encode(p.newQuote()), p.pricingId(),
                        row.id(), row.orderVersion()).update();
            }
            case EXTEND -> {
                updated = db.sql("""
                        UPDATE rental_order SET end_at=?,end_date=?,rent_amount=?,quote_snapshot=?,
                               order_version=order_version+1
                         WHERE id=? AND order_version=?
                        """).params(Timestamp.from(p.newEndAt()), p.newEndAt().atZone(ZONE).toLocalDate(),
                        p.rentAmount(), store.encode(p.newQuote()), row.id(), row.orderVersion()).update();
            }
            case SWAP -> {
                updated = db.sql("""
                        UPDATE rental_order SET vehicle_id=?,vehicle_snapshot=?,pricing_id=?,relocation_fee=?,
                               rent_amount=?,quote_snapshot=?,order_version=order_version+1
                         WHERE id=? AND order_version=?
                        """).params(p.vehicleId(), p.vehicleSnapshot(), p.pricingId(), p.relocationFee(), p.rentAmount(),
                        store.encode(p.newQuote()), row.id(), row.orderVersion()).update();
                if (updated == 1) {
                    lifecycle.enterMaintenance(row.vehicleId());
                    recordSwapHandover(row, ch, p);
                }
            }
            default -> throw new ResponseStatusException(BAD_REQUEST, "INVALID_KIND");
        }
        if (updated != 1) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        for (long appointmentId : p.affectedIds()) {
            db.sql("""
                    UPDATE return_appointment SET status='CANCELLED',reason=?
                     WHERE id=? AND order_id=? AND status IN ('PENDING','APPROVED')
                    """).params("改单或续租生效已释放，请按新行程重新预约还车", appointmentId, row.id()).update();
        }
        updated = db.sql("""
                UPDATE order_change SET status='APPROVED',reason=COALESCE(?,reason),reviewer_id=?,decided_at=NOW(3),
                       new_quote_snapshot=?,delta=?
                 WHERE id=? AND status='PENDING'
                """).params(reason, actorId, store.encode(p.newQuote()), p.delta().setScale(2, RoundingMode.HALF_UP),
                ch.id()).update();
        if (updated != 1) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        payments.recordChangeDelta(row.id(), ch.id(), p.delta(), actorId, simulatePaymentFailure);
        String action = switch (p.kind()) { case MODIFY -> "CHANGE"; case EXTEND -> "EXTEND"; case SWAP -> "SWAP"; };
        long event = events.append(row.id(), action, row.status().name(), row.status().name(), actorId, actor.role(),
                reason, store.encode(Map.of("changeId", ch.id(), "kind", p.kind().name(),
                        "delta", p.delta().toPlainString(), "orderVersion", row.orderVersion() + 1)));
        String text = switch (p.kind()) {
            case MODIFY -> "订单 " + row.orderNo() + " 改单已生效，请按新行程取还车";
            case EXTEND -> "订单 " + row.orderNo() + " 续租已生效，新的约定归还时刻已更新";
            case SWAP -> "订单 " + row.orderNo() + " 换车已确认，请按替代车辆办理交接";
        };
        if (!p.affectedIds().isEmpty()) text += "；原还车预约已释放，请重新预约";
        messages.write(row.userId(), event, text);
    }

    // ---------- 工具 ----------

    private void recordSwapHandover(Row row, ChangeRow ch, Proposal p) {
        SwapEvidence evidence = readSwapEvidence(ch.swapEvidence());
        String model;
        try {
            model = json.readTree(p.vehicleSnapshot()).path("model").asText(row.model());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("换车车辆快照无效", e);
        }
        db.sql("""
                INSERT INTO handover(order_id,kind,operator_id,occurred_at,mileage_km,condition_note,
                                     model_snapshot,store_id,accepted_at,swap_change_id)
                VALUES (?,'SWAP',?,NOW(3),?,?,?,?,NOW(3),?)
                """)
                .params(row.id(), evidence.operatorId(), evidence.replacement().mileageKm(),
                        "原车 " + row.model() + "（" + evidence.original().mileageKm() + " km）→ 替代车 " + model,
                        model, row.pickupStoreId(), ch.id()).update();
        long handoverId = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        for (SwapInspection inspection : List.of(evidence.original(), evidence.replacement())) {
            for (String photoId : inspection.photoIds()) {
                db.sql("INSERT INTO handover_photo(handover_id,file_id) VALUES (?,?)")
                        .params(handoverId, Long.valueOf(photoId)).update();
            }
        }
    }

    private ChangeRow load(long changeId) {
        return db.sql("""
                SELECT id,order_id,kind,status,order_version,new_start_at,new_end_at,new_return_store_id,new_vehicle_id,
                       plan_version_id,release_confirm,release_appointments,old_quote_snapshot,new_quote_snapshot,
                       quote_fingerprint,delta,reason,reviewer_id,decided_at,created_at,quote_valid_until,swap_evidence
                  FROM order_change WHERE id=?
                """).param(changeId).query(this::mapChange).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "CHANGE_NOT_FOUND"));
    }

    private ChangeRow mapChange(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new ChangeRow(rs.getLong("id"), rs.getLong("order_id"), Kind.valueOf(rs.getString("kind")),
                rs.getString("status"), rs.getInt("order_version"), rs.getTimestamp("new_start_at"),
                rs.getTimestamp("new_end_at"), (Long) rs.getObject("new_return_store_id"),
                (Long) rs.getObject("new_vehicle_id"), (Long) rs.getObject("plan_version_id"),
                rs.getBoolean("release_confirm"), rs.getString("release_appointments"),
                rs.getString("old_quote_snapshot"), rs.getString("new_quote_snapshot"),
                rs.getString("quote_fingerprint"), rs.getBigDecimal("delta"), rs.getString("reason"),
                (Long) rs.getObject("reviewer_id"), rs.getTimestamp("decided_at"), rs.getTimestamp("created_at"),
                rs.getTimestamp("quote_valid_until"), rs.getString("swap_evidence"));
    }

    private Target targetOf(ChangeRow ch) {
        return switch (ch.kind()) {
            case MODIFY -> new Target(ch.newStartAt() == null ? null : ch.newStartAt().toInstant().atZone(ZONE).toOffsetDateTime(),
                    ch.newEndAt() == null ? null : ch.newEndAt().toInstant().atZone(ZONE).toOffsetDateTime(),
                    ch.newReturnStoreId(), null, ch.planVersionId());
            case EXTEND -> new Target(null,
                    ch.newEndAt() == null ? null : ch.newEndAt().toInstant().atZone(ZONE).toOffsetDateTime(), null, null, null);
            case SWAP -> new Target(null, null, null, ch.newVehicleId(), null);
        };
    }

    private static List<Long> releaseAppointments(ChangeRow ch) {
        List<Long> released = new ArrayList<>();
        if (ch.releaseAppointments() != null && !ch.releaseAppointments().isBlank()) {
            for (String id : ch.releaseAppointments().split(",")) released.add(Long.parseLong(id.trim()));
        }
        return released;
    }

    private ChangeView view(ChangeRow ch) {
        String status = "PENDING".equals(ch.status()) && expired(ch.quoteValidUntil()) ? "EXPIRED" : ch.status();
        Instant decidedAt = instant("EXPIRED".equals(status) ? ch.quoteValidUntil() : ch.decidedAt());
        Quote next = readJson(ch.newQuoteSnapshot());
        return new ChangeView(ch.id(), ch.orderId(), ch.kind().name(), status, ch.orderVersion(),
                ch.newStartAt() == null ? null : ch.newStartAt().toInstant().atZone(ZONE).toOffsetDateTime(),
                ch.newEndAt() == null ? null : ch.newEndAt().toInstant().atZone(ZONE).toOffsetDateTime(),
                ch.newReturnStoreId(), ch.newVehicleId(), ch.delta() == null ? "0.00" : ch.delta().setScale(2).toPlainString(),
                releaseAppointments(ch), ch.releaseConfirm(), ch.reason(),
                ch.createdAt() == null ? null : ch.createdAt().toInstant().toString(),
                decidedAt == null ? null : decidedAt.toString(),
                next, instant(ch.quoteValidUntil()), readSwapEvidence(ch.swapEvidence()),
                BookingPricing.quoteDifference(readJson(ch.oldQuoteSnapshot()), next));
    }

    private Quote readQuote(Row row) { return readJson(row.quoteSnapshot()); }

    private SwapEvidence readSwapEvidence(String raw) {
        if (raw == null) return null;
        try {
            return json.readValue(raw, SwapEvidence.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("换车交接凭证无效", e);
        }
    }

    private static Quote withCurrentReturn(Row row, Quote saved) {
        String fee = row.relocationFee().toPlainString();
        if (row.returnStoreId() == saved.returnStoreId()
                && row.relocationFee().compareTo(new BigDecimal(saved.relocationFee())) == 0) return saved;
        var items = new ArrayList<>(saved.items());
        items.removeIf(item -> "RELOCATION".equals(item.code()));
        if (row.relocationFee().signum() > 0) items.add(new Item("RELOCATION", "异地还车费", "1", fee, fee));
        String total = row.rentAmount().add(row.relocationFee()).toPlainString();
        String fingerprint = sha256(saved.quoteFingerprint() + "|RETURN:" + row.returnStoreId() + ":" + fee);
        return new Quote(saved.ruleVersion(), fingerprint, saved.dailyAmounts(), saved.subtotal(), saved.discount(),
                total, saved.dailyPrice(), saved.minDays(), saved.rate(), saved.pickupStoreId(), row.returnStoreId(),
                fee, items, total, saved.deposit(), saved.protectionPlanId(), saved.protectionPlan(), saved.protectionTerms(),
                saved.packageTerms());
    }

    private Quote readJson(String raw) {
        try {
            return json.readValue(raw, Quote.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("报价快照无效", e);
        }
    }

    private List<AppointmentRow> activeAppointments(long orderId) {
        return db.sql("""
                SELECT id,store_id,appointment_date,start_hour,status FROM return_appointment
                 WHERE order_id=? AND status IN ('PENDING','APPROVED') ORDER BY id
                """).param(orderId).query((rs, n) -> new AppointmentRow(rs.getLong("id"), rs.getLong("store_id"),
                rs.getObject("appointment_date", LocalDate.class), rs.getInt("start_hour"), rs.getString("status"))).list();
    }

    private List<AppointmentView> affectedView(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return db.sql("""
                SELECT id,store_id,appointment_date,start_hour,status FROM return_appointment WHERE id IN (:ids) ORDER BY id
                """).param("ids", ids).query((rs, n) -> new AppointmentView(rs.getLong("id"), rs.getLong("store_id"),
                rs.getObject("appointment_date", LocalDate.class), rs.getInt("start_hour"), rs.getString("status"))).list();
    }

    /** 续租累计快照：保留原报价分项，追加新增时段分项，合计与指纹重新计算。 */
    private Quote merge(Quote old, Quote seg) {
        List<Item> items = new ArrayList<>(old.items() == null ? List.of() : old.items());
        if (seg.items() != null) items.addAll(seg.items());
        List<String> amounts = new ArrayList<>(old.dailyAmounts() == null ? List.of() : old.dailyAmounts());
        amounts.addAll(seg.dailyAmounts() == null ? List.of() : seg.dailyAmounts());
        BigDecimal subtotal = new BigDecimal(old.subtotal()).add(new BigDecimal(seg.subtotal())).setScale(2, RoundingMode.HALF_UP);
        BigDecimal discount = new BigDecimal(old.discount()).add(new BigDecimal(seg.discount())).setScale(2, RoundingMode.HALF_UP);
        BigDecimal total = new BigDecimal(old.total()).add(new BigDecimal(seg.total())).setScale(2, RoundingMode.HALF_UP);
        String fingerprint = sha256(old.quoteFingerprint() + ":" + seg.quoteFingerprint());
        return new Quote(old.ruleVersion(), fingerprint, amounts, subtotal.toPlainString(), discount.toPlainString(),
                total.toPlainString(), old.dailyPrice(), old.minDays(), old.rate(), old.pickupStoreId(),
                old.returnStoreId(), old.relocationFee(), items, total.toPlainString(), old.deposit(),
                old.protectionPlanId(), old.protectionPlan(), old.protectionTerms(), old.packageTerms());
    }

    private static String sha256(String material) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String reason(String value, boolean required) {
        String text = value == null ? "" : value.strip();
        if ((required && text.isBlank()) || text.length() > 300) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_REASON");
        }
        return text.isEmpty() ? null : text;
    }

    private static void requireAdmin(UserView actor) {
        if (!"ADMIN".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
    }
}
