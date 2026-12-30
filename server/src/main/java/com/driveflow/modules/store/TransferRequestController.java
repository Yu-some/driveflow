package com.driveflow.modules.store;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.Availability;
import com.driveflow.modules.pricing.BookingPricing;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.service.AdminAuditService;
import com.driveflow.modules.vehicle.VehicleData.Status;
import com.driveflow.modules.vehicle.VehicleLifecycle;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * 车辆调入申请：缺车门店发起，总部匹配车辆并批准（车辆进入待入库），
 * 调出店确认发车，调入店先确认到店（车辆仍待入库），检查并记录最终状态后才入库。
 * 原有的单车直接调度接口保留，新的申请单流程不复用旧接口的状态机。
 */
@RestController
@RequestMapping("/api/v1")
@Transactional(isolation = Isolation.READ_COMMITTED)
public class TransferRequestController {
    private final JdbcClient db;
    private final BookingPricing pricing;
    private final Availability availability;
    private final VehicleLifecycle lifecycle;
    private final AdminAuditService audit;

    public TransferRequestController(JdbcClient db, BookingPricing pricing, Availability availability,
                                     VehicleLifecycle lifecycle, AdminAuditService audit) {
        this.db = db;
        this.pricing = pricing;
        this.availability = availability;
        this.lifecycle = lifecycle;
        this.audit = audit;
    }

    public record CreateInput(
            @NotBlank @Size(max = 60) String model,
            @NotNull @Min(1) @Max(100) Integer quantity,
            @NotNull LocalDateTime expectedArrivalAt,
            @NotBlank @Size(max = 300) String reason) {}

    public record Decision(
            @NotNull Boolean approve,
            List<@Positive Long> vehicleIds,
            @Size(max = 300) String note) {}

    public record InboundInput(@NotBlank String status, @Size(max = 300) String note) {}

    public record Candidate(long vehicleId, String plateNo, String brand, String model, String category,
                            long homeStoreId, long currentStoreId) {}

    public record ItemView(long id, long vehicleId, String plateNo, String model, String category,
                           long fromStoreId, long toStoreId, String status,
                           Long dispatchedBy, String dispatchedByName, LocalDateTime dispatchedAt,
                           Long arrivedBy, String arrivedByName, LocalDateTime arrivedAt,
                           Long receivedBy, String receivedByName, LocalDateTime receivedAt,
                           LocalDateTime movedAt, String inboundStatus, String inspectionNote) {}

    public record RequestView(long id, long requestingStoreId, String model, int quantity,
                              LocalDateTime expectedArrivalAt, String reason, String status,
                              long createdBy, String createdByName, LocalDateTime createdAt,
                              Long reviewedBy, String reviewedByName, LocalDateTime reviewedAt,
                              String reviewNote, List<ItemView> items) {}

    public record Board(List<RequestView> requests, List<String> models) {}

    private record RequestRow(long id, long requestingStoreId, String model, int quantity, String status,
                              long createdBy) {}

    private record TransferRow(long id, long requestId, long vehicleId, long fromStoreId, long toStoreId,
                               String status) {}

    @GetMapping("/admin/transfer-requests")
    public ApiResponse<Board> board(@AuthenticationPrincipal UserView actor) {
        requireManager(actor);
        Long branch = actor.storeId();
        var requestIds = db.sql("""
                SELECT r.id
                  FROM vehicle_transfer_request r
                 WHERE :branch IS NULL
                    OR r.requesting_store_id=:branch
                    OR EXISTS (
                        SELECT 1 FROM vehicle_transfer t
                         WHERE t.request_id=r.id AND (t.from_store_id=:branch OR t.to_store_id=:branch)
                    )
                 ORDER BY CASE r.status WHEN 'PENDING' THEN 0 WHEN 'APPROVED' THEN 1
                                        WHEN 'COMPLETED' THEN 2 ELSE 3 END, r.id DESC
                """).param("branch", branch).query(Long.class).list();
        var requests = requestIds.stream().map(this::view).toList();
        var models = db.sql("SELECT DISTINCT model FROM vehicle WHERE status='LISTED' ORDER BY model")
                .query(String.class).list();
        return ApiResponse.ok(new Board(requests, models));
    }

    @PostMapping("/admin/transfer-requests")
    public ApiResponse<RequestView> create(@AuthenticationPrincipal UserView actor,
                                            @Valid @RequestBody CreateInput input) {
        requireBranchCreator(actor);
        LocalDateTime now = availability.localTime();
        if (input.expectedArrivalAt().isBefore(now))
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_ARRIVAL_TIME");
        String model = input.model().strip();
        String reason = input.reason().strip();
        db.sql("""
                INSERT INTO vehicle_transfer_request(
                    requesting_store_id,model,quantity,expected_arrival_at,reason,status,created_by)
                VALUES(?,?,?,?,?,'PENDING',?)
                """).params(actor.storeId(), model, input.quantity(), input.expectedArrivalAt(), reason,
                Long.valueOf(actor.id())).update();
        long id = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        audit.record(Long.parseLong(actor.id()), "TRANSFER_REQUEST_CREATED", "TRANSFER_REQUEST", id,
                Map.of("model", model, "quantity", input.quantity(), "requestingStoreId", actor.storeId()));
        return ApiResponse.ok(view(id));
    }

    @GetMapping("/admin/transfer-requests/{id}/candidates")
    public ApiResponse<List<Candidate>> candidates(@AuthenticationPrincipal UserView actor,
                                                    @PathVariable long id) {
        requireHeadquarters(actor);
        RequestRow request = requestRow(id, false);
        if (!"PENDING".equals(request.status()))
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        var rows = db.sql("""
                SELECT id,plate_no,brand,model,category,home_store_id,current_store_id
                  FROM vehicle
                 WHERE status='LISTED' AND model=? AND current_store_id<>?
                 ORDER BY current_store_id,id
                """).params(request.model(), request.requestingStoreId())
                .query((rs, n) -> new Candidate(rs.getLong("id"), rs.getString("plate_no"),
                        rs.getString("brand"), rs.getString("model"), rs.getString("category"),
                        rs.getLong("home_store_id"), rs.getLong("current_store_id"))).list();
        var candidates = rows.stream().filter(c -> !availability.hasActiveOrders(c.vehicleId())
                && !hasActiveTransfer(c.vehicleId())).toList();
        return ApiResponse.ok(candidates);
    }

    @PostMapping("/admin/transfer-requests/{id}/decision")
    public ApiResponse<RequestView> decide(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                           @Valid @RequestBody Decision input) {
        requireHeadquarters(actor);
        RequestRow request = requestRow(id, false);
        if (!"PENDING".equals(request.status()))
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");

        if (!Boolean.TRUE.equals(input.approve())) {
            String note = input.note() == null ? "" : input.note().strip();
            if (note.isEmpty()) throw new ResponseStatusException(BAD_REQUEST, "REJECT_REASON_REQUIRED");
            lockRequest(id);
            db.sql("""
                    UPDATE vehicle_transfer_request
                       SET status='REJECTED',reviewed_by=?,reviewed_at=NOW(3),review_note=?
                     WHERE id=? AND status='PENDING'
                    """).params(Long.valueOf(actor.id()), note, id).update();
            audit.record(Long.parseLong(actor.id()), "TRANSFER_REQUEST_REJECTED", "TRANSFER_REQUEST", id,
                    Map.of("note", note));
            return ApiResponse.ok(view(id));
        }

        List<Long> requested = input.vehicleIds() == null ? List.of() : input.vehicleIds();
        LinkedHashSet<Long> distinct = new LinkedHashSet<>(requested);
        if (requested.size() != request.quantity() || distinct.size() != requested.size()
                || requested.stream().anyMatch(v -> v == null || v <= 0))
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_VEHICLE_COUNT");

        record LockedVehicle(long id, long fromStoreId) {}
        List<LockedVehicle> lockedVehicles = new ArrayList<>();
        for (long vehicleId : distinct.stream().sorted().toList()) {
            var vehicle = pricing.lockVehicle(vehicleId);
            long from = pricing.location(vehicleId);
            if (!"LISTED".equals(vehicle.status())
                    || !request.model().equals(vehicle.model())
                    || from == request.requestingStoreId()
                    || availability.hasActiveOrders(vehicleId)
                    || hasActiveTransfer(vehicleId))
                throw new ResponseStatusException(CONFLICT, "TRANSFER_CONFLICT");
            lockedVehicles.add(new LockedVehicle(vehicleId, from));
        }

        RequestRow lockedRequest = lockRequest(id);
        if (!"PENDING".equals(lockedRequest.status()))
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        for (LockedVehicle vehicle : lockedVehicles) {
            lifecycle.changeStatus(vehicle.id(), Status.PENDING_INBOUND);
            db.sql("""
                    INSERT INTO vehicle_transfer(
                        request_id,vehicle_id,from_store_id,to_store_id,operator_id,reviewer_id,status)
                    VALUES(?,?,?,?,?,?,'MATCHED')
                    """).params(id, vehicle.id(), vehicle.fromStoreId(), request.requestingStoreId(),
                    request.createdBy(), Long.valueOf(actor.id())).update();
        }
        db.sql("""
                UPDATE vehicle_transfer_request
                   SET status='APPROVED',reviewed_by=?,reviewed_at=NOW(3),review_note=NULL
                 WHERE id=? AND status='PENDING'
                """).params(Long.valueOf(actor.id()), id).update();
        audit.record(Long.parseLong(actor.id()), "TRANSFER_REQUEST_APPROVED", "TRANSFER_REQUEST", id,
                Map.of("vehicleIds", List.copyOf(distinct)));
        return ApiResponse.ok(view(id));
    }

    @PostMapping("/admin/transfer-requests/{requestId}/items/{itemId}/dispatch")
    public ApiResponse<RequestView> dispatch(@AuthenticationPrincipal UserView actor, @PathVariable long requestId,
                                             @PathVariable long itemId) {
        requireManager(actor);
        TransferRow snapshot = transferRow(requestId, itemId, false);
        pricing.lockVehicle(snapshot.vehicleId());
        TransferRow item = transferRow(requestId, itemId, true);
        requireBranchStore(actor, item.fromStoreId());
        RequestRow request = lockRequest(requestId);
        if (!"APPROVED".equals(request.status()) || !"MATCHED".equals(item.status()))
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        var vehicle = pricing.lockVehicle(item.vehicleId());
        if (!"PENDING_INBOUND".equals(vehicle.status()) || pricing.location(item.vehicleId()) != item.fromStoreId())
            throw new ResponseStatusException(CONFLICT, "TRANSFER_CONFLICT");
        db.sql("""
                UPDATE vehicle_transfer
                   SET status='DISPATCHED',dispatched_by=?,dispatched_at=NOW(3)
                 WHERE id=? AND status='MATCHED'
                """).params(Long.valueOf(actor.id()), itemId).update();
        audit.record(Long.parseLong(actor.id()), "TRANSFER_DISPATCHED", "TRANSFER", itemId,
                Map.of("requestId", requestId, "vehicleId", item.vehicleId()));
        return ApiResponse.ok(view(requestId));
    }

    @PostMapping("/admin/transfer-requests/{requestId}/items/{itemId}/receive")
    public ApiResponse<RequestView> receive(@AuthenticationPrincipal UserView actor, @PathVariable long requestId,
                                            @PathVariable long itemId) {
        requireManager(actor);
        TransferRow snapshot = transferRow(requestId, itemId, false);
        pricing.lockVehicle(snapshot.vehicleId());
        TransferRow item = transferRow(requestId, itemId, true);
        requireBranchStore(actor, item.toStoreId());
        RequestRow request = lockRequest(requestId);
        if (!"APPROVED".equals(request.status()) || !"DISPATCHED".equals(item.status()))
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        var vehicle = pricing.lockVehicle(item.vehicleId());
        if (!"PENDING_INBOUND".equals(vehicle.status()) || pricing.location(item.vehicleId()) != item.fromStoreId())
            throw new ResponseStatusException(CONFLICT, "TRANSFER_CONFLICT");
        db.sql("""
                UPDATE vehicle_transfer
                   SET status='ARRIVED',arrived_by=?,arrived_at=NOW(3)
                 WHERE id=? AND status='DISPATCHED'
                """).params(Long.valueOf(actor.id()), itemId).update();
        audit.record(Long.parseLong(actor.id()), "TRANSFER_ARRIVED", "TRANSFER", itemId,
                Map.of("requestId", requestId, "vehicleId", item.vehicleId(), "toStoreId", item.toStoreId()));
        return ApiResponse.ok(view(requestId));
    }

    @PostMapping("/admin/transfer-requests/{requestId}/items/{itemId}/inbound")
    public ApiResponse<RequestView> inbound(@AuthenticationPrincipal UserView actor, @PathVariable long requestId,
                                            @PathVariable long itemId, @Valid @RequestBody InboundInput input) {
        requireManager(actor);
        Status finalStatus = inboundStatus(input.status());
        String note = input.note() == null || input.note().isBlank() ? null : input.note().strip();
        TransferRow snapshot = transferRow(requestId, itemId, false);
        pricing.lockVehicle(snapshot.vehicleId());
        TransferRow item = transferRow(requestId, itemId, true);
        requireBranchStore(actor, item.toStoreId());
        RequestRow request = lockRequest(requestId);
        if (!"APPROVED".equals(request.status()) || !"ARRIVED".equals(item.status()))
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        var vehicle = pricing.lockVehicle(item.vehicleId());
        if (!"PENDING_INBOUND".equals(vehicle.status()) || pricing.location(item.vehicleId()) != item.fromStoreId())
            throw new ResponseStatusException(CONFLICT, "TRANSFER_CONFLICT");
        lifecycle.relocate(item.vehicleId(), item.toStoreId());
        lifecycle.changeStatus(item.vehicleId(), finalStatus);
        db.sql("""
                UPDATE vehicle_transfer
                   SET status='COMPLETED',received_by=?,received_at=NOW(3),moved_at=NOW(3),
                       inbound_status=?,inspection_note=?
                 WHERE id=? AND status='ARRIVED'
                """).params(Long.valueOf(actor.id()), finalStatus.name(), note, itemId).update();
        int remaining = db.sql("SELECT COUNT(*) FROM vehicle_transfer WHERE request_id=? AND status<>'COMPLETED'")
                .param(requestId).query(Integer.class).single();
        if (remaining == 0)
            db.sql("UPDATE vehicle_transfer_request SET status='COMPLETED' WHERE id=? AND status='APPROVED'")
                    .param(requestId).update();
        audit.record(Long.parseLong(actor.id()), "TRANSFER_RECEIVED", "TRANSFER", itemId,
                Map.of("requestId", requestId, "vehicleId", item.vehicleId(), "toStoreId", item.toStoreId(),
                        "inboundStatus", finalStatus.name(), "inspectionNote", note == null ? "" : note));
        return ApiResponse.ok(view(requestId));
    }

    private RequestRow requestRow(long id, boolean lock) {
        String suffix = lock ? " FOR UPDATE" : "";
        return db.sql("""
                SELECT id,requesting_store_id,model,quantity,status,created_by
                  FROM vehicle_transfer_request WHERE id=?""" + suffix)
                .param(id).query((rs, n) -> new RequestRow(rs.getLong("id"), rs.getLong("requesting_store_id"),
                        rs.getString("model"), rs.getInt("quantity"), rs.getString("status"),
                        rs.getLong("created_by"))).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "TRANSFER_REQUEST_NOT_FOUND"));
    }

    private RequestRow lockRequest(long id) {
        return requestRow(id, true);
    }

    private TransferRow transferRow(long requestId, long itemId, boolean lock) {
        String suffix = lock ? " FOR UPDATE" : "";
        return db.sql("""
                SELECT id,request_id,vehicle_id,from_store_id,to_store_id,status
                  FROM vehicle_transfer WHERE id=? AND request_id=?""" + suffix)
                .params(itemId, requestId).query((rs, n) -> new TransferRow(rs.getLong("id"),
                        rs.getLong("request_id"), rs.getLong("vehicle_id"), rs.getLong("from_store_id"),
                        rs.getLong("to_store_id"), rs.getString("status"))).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "TRANSFER_REQUEST_ITEM_NOT_FOUND"));
    }

    private RequestView view(long id) {
        return db.sql("""
                SELECT r.id,r.requesting_store_id,r.model,r.quantity,r.expected_arrival_at,r.reason,r.status,
                       r.created_by,r.created_at,r.reviewed_by,r.reviewed_at,r.review_note,
                       cu.nickname AS created_name,ru.nickname AS reviewed_name
                  FROM vehicle_transfer_request r
                  LEFT JOIN user_account cu ON cu.id=r.created_by
                  LEFT JOIN user_account ru ON ru.id=r.reviewed_by
                 WHERE r.id=?
                """).param(id).query((rs, n) -> new RequestView(
                        rs.getLong("id"), rs.getLong("requesting_store_id"), rs.getString("model"),
                        rs.getInt("quantity"), rs.getObject("expected_arrival_at", LocalDateTime.class),
                        rs.getString("reason"), rs.getString("status"),
                        rs.getLong("created_by"), rs.getString("created_name"),
                        rs.getObject("created_at", LocalDateTime.class),
                        rs.getObject("reviewed_by", Long.class), rs.getString("reviewed_name"),
                        rs.getObject("reviewed_at", LocalDateTime.class), rs.getString("review_note"),
                        db.sql("""
                SELECT t.id,t.vehicle_id,v.plate_no,v.model,v.category,t.from_store_id,t.to_store_id,
                       t.status,t.dispatched_by,t.dispatched_at,t.arrived_by,t.arrived_at,
                       t.received_by,t.received_at,t.moved_at,
                       t.inbound_status,t.inspection_note,
                       du.nickname AS dispatched_name,au.nickname AS arrived_name,
                       ru.nickname AS received_name
                  FROM vehicle_transfer t
                  JOIN vehicle v ON v.id=t.vehicle_id
                  LEFT JOIN user_account du ON du.id=t.dispatched_by
                  LEFT JOIN user_account au ON au.id=t.arrived_by
                  LEFT JOIN user_account ru ON ru.id=t.received_by
                                 WHERE t.request_id=? ORDER BY t.id
                                """).param(id).query((tr, m) -> new ItemView(
                                tr.getLong("id"), tr.getLong("vehicle_id"), tr.getString("plate_no"),
                                tr.getString("model"), tr.getString("category"), tr.getLong("from_store_id"),
                                tr.getLong("to_store_id"), tr.getString("status"),
                                tr.getObject("dispatched_by", Long.class), tr.getString("dispatched_name"),
                                tr.getObject("dispatched_at", LocalDateTime.class),
                                tr.getObject("arrived_by", Long.class), tr.getString("arrived_name"),
                                tr.getObject("arrived_at", LocalDateTime.class),
                                tr.getObject("received_by", Long.class), tr.getString("received_name"),
                                tr.getObject("received_at", LocalDateTime.class),
                                tr.getObject("moved_at", LocalDateTime.class),
                                tr.getString("inbound_status"), tr.getString("inspection_note"))).list()))
                .single();
    }

    private boolean hasActiveTransfer(long vehicleId) {
        return db.sql("""
                SELECT COUNT(*) FROM vehicle_transfer
                 WHERE vehicle_id=? AND status IN ('PENDING','MATCHED','DISPATCHED','ARRIVED')
                """).param(vehicleId).query(Integer.class).single() > 0;
    }

    private static Status inboundStatus(String value) {
        return switch (value == null ? "" : value.strip().toUpperCase(Locale.ROOT)) {
            case "LISTED" -> Status.LISTED;
            case "MAINTENANCE" -> Status.MAINTENANCE;
            case "OFFLINE" -> Status.OFFLINE;
            default -> throw new ResponseStatusException(BAD_REQUEST, "INVALID_INBOUND_STATUS");
        };
    }

    private static void requireManager(UserView actor) {
        if (actor == null || !"ADMIN".equals(actor.role()))
            throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
    }

    private static void requireHeadquarters(UserView actor) {
        if (actor == null || !"ADMIN".equals(actor.role()) || actor.storeId() != null)
            throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
    }

    private static void requireBranchCreator(UserView actor) {
        if (actor == null || !"ADMIN".equals(actor.role()) || actor.storeId() == null)
            throw new ResponseStatusException(FORBIDDEN, "STORE_REQUIRED");
    }

    private static void requireBranchStore(UserView actor, long storeId) {
        if (actor == null || !"ADMIN".equals(actor.role()) || actor.storeId() == null
                || actor.storeId() != storeId)
            throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
    }
}
