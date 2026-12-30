package com.driveflow.modules.service;

import com.driveflow.common.IdempotencyService;
import com.driveflow.common.PageResult;
import com.driveflow.modules.message.OrderNotifications;
import com.driveflow.modules.order.OrderData.Row;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.order.OrderStatus;
import com.driveflow.modules.trace.OrderEvents;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.file.FileStorageService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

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

/** C4：在租用户故障/事故报备与模拟救援、客服请求；独立处理记录，不改订单状态或真实派单。 */
@Service
public class ServiceRequestService {
    private static final Set<String> TYPES = Set.of("FAULT", "ACCIDENT", "RESCUE", "SUPPORT");
    private static final Set<String> STATUSES = Set.of("SUBMITTED", "ACCEPTED", "CLOSED");
    private final JdbcClient db;
    private final OrderService orders;
    private final IdempotencyService retries;
    private final OrderEvents events;
    private final OrderNotifications messages;
    private final FileStorageService files;
    private final ObjectMapper json;

    public ServiceRequestService(JdbcClient db, OrderService orders, IdempotencyService retries,
                                 OrderEvents events, OrderNotifications messages, FileStorageService files,
                                 ObjectMapper json) {
        this.db = db;
        this.orders = orders;
        this.retries = retries;
        this.events = events;
        this.messages = messages;
        this.files = files;
        this.json = json;
    }

    public record RequestInput(@NotBlank String type, @NotBlank @Size(max = 300) String locationNote,
                               @NotBlank @Size(max = 500) String description,
                               @Size(max = 6) List<@NotBlank String> photoIds) {
        public RequestInput(String type, String locationNote, String description) {
            this(type, locationNote, description, List.of());
        }
    }
    public record DecisionInput(@NotBlank String action, @NotBlank @Size(max = 500) String feedback) {}
    public record Progress(long id, String action, Long operatorId, String feedback, Instant createdAt) {}
    public record View(long id, long orderId, long storeId, String type, String locationNote,
                       String description, String status, Instant createdAt, Instant updatedAt,
                       List<Progress> progress, List<String> photoIds) implements IdempotencyService.Resource {
        @Override public String resourceId() { return Long.toString(id); }
    }
    private record RowData(long id, long orderId, long storeId, long requesterId, String type,
                           String status, String locationNote, String description) {}
    private record OrderLock(long userId, OrderStatus status) {}

    private RowData row(long id, boolean lock) {
        return db.sql("""
                SELECT id,order_id,store_id,requester_id,type,status,location_note,description
                  FROM service_request WHERE id=?""" + (lock ? " FOR UPDATE" : ""))
                .param(id).query((rs, n) -> new RowData(rs.getLong("id"), rs.getLong("order_id"),
                        rs.getLong("store_id"), rs.getLong("requester_id"), rs.getString("type"),
                        rs.getString("status"), rs.getString("location_note"), rs.getString("description")))
                .optional().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "SERVICE_REQUEST_NOT_FOUND"));
    }

    private static String type(String value) {
        String type = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
        if (!TYPES.contains(type)) throw new ResponseStatusException(BAD_REQUEST, "INVALID_SERVICE_TYPE");
        return type;
    }

    private List<Progress> progress(long requestId) {
        return db.sql("""
                SELECT id,action,operator_id,feedback,created_at FROM service_request_event
                 WHERE request_id=? ORDER BY id
                """).param(requestId).query((rs, n) -> new Progress(rs.getLong("id"), rs.getString("action"),
                rs.getObject("operator_id", Long.class), rs.getString("feedback"),
                rs.getTimestamp("created_at").toInstant())).list();
    }

    private List<String> photos(long requestId) {
        return db.sql("SELECT file_id FROM service_request_photo WHERE request_id=? ORDER BY file_id")
                .param(requestId).query(Long.class).list().stream().map(String::valueOf).toList();
    }

    private View view(long id) {
        RowData value = row(id, false);
        var times = db.sql("SELECT created_at,updated_at FROM service_request WHERE id=?").param(id)
                .query((rs, n) -> new Instant[]{rs.getTimestamp(1).toInstant(), rs.getTimestamp(2).toInstant()})
                .single();
        return new View(value.id(), value.orderId(), value.storeId(), value.type(), value.locationNote(),
                value.description(), value.status(), times[0], times[1], progress(id), photos(id));
    }

    private String payload(long requestId, String type, String status) {
        try {
            return json.writeValueAsString(Map.of("serviceRequestId", requestId, "type", type, "status", status));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("无法保存服务请求事件快照", ex);
        }
    }

    @Transactional
    public View submit(UserView actor, long orderId, UUID key, RequestInput input) {
        Row visible = orders.requireVisible(orderId, actor, false);
        long actorId = Long.parseLong(actor.id());
        String value = type(input.type());
        if (input.locationNote().isBlank() || input.description().isBlank()) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_SERVICE_REQUEST");
        }
        return retries.execute(actorId, "POST /orders/" + orderId + "/service-requests", key, input, View.class, () -> {
            OrderLock order = db.sql("SELECT user_id,status FROM rental_order WHERE id=? FOR UPDATE")
                    .param(orderId).query((rs, n) -> new OrderLock(rs.getLong(1), OrderStatus.valueOf(rs.getString(2))))
                    .single();
            if (order.status() != OrderStatus.RENTING) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
            List<Long> photoIds = new ArrayList<>();
            for (String raw : input.photoIds() == null ? List.<String>of() : input.photoIds()) {
                long fileId = files.requireServiceRequestPhoto(raw, actorId);
                if (!photoIds.contains(fileId)) photoIds.add(fileId);
            }
            long store = db.sql("SELECT return_store_id FROM rental_order WHERE id=?").param(orderId)
                    .query(Long.class).single();
            db.sql("""
                    INSERT INTO service_request(order_id,store_id,requester_id,type,location_note,description,status)
                    VALUES (?,?,?,?,?,?,'SUBMITTED')
                    """).params(orderId, store, actorId, value, input.locationNote().strip(),
                    input.description().strip()).update();
            long id = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
            db.sql("INSERT INTO service_request_event(request_id,action,operator_id) VALUES (?, 'SUBMIT', ?)")
                    .params(id, actorId).update();
            for (long fileId : photoIds) {
                db.sql("INSERT INTO service_request_photo(request_id,file_id) VALUES (?,?)")
                        .params(id, fileId).update();
            }
            events.append(orderId, "SERVICE_SUBMIT", order.status().name(), order.status().name(), actorId,
                    actor.role(), value, payload(id, value, "SUBMITTED"));
            return view(id);
        });
    }

    public List<View> forOrder(UserView actor, long orderId) {
        boolean admin = "ADMIN".equals(actor.role());
        if (!admin) {
            orders.requireVisible(orderId, actor, false);
        } else if (actor.storeId() == null) {
            orders.requireVisible(orderId, actor, true);
        }
        // 工单归属按提交时的受理店（service_request.store_id）固定；后续订单改店不转移。
        // 因此管理员授权必须看请求自身 store_id，不能先按订单当前取还店做 requireVisible。
        if (admin && actor.storeId() != null) {
            return db.sql("SELECT id FROM service_request WHERE order_id=? AND store_id=? ORDER BY id DESC")
                    .params(orderId, actor.storeId()).query(Long.class).list().stream().map(this::view).toList();
        }
        return db.sql("SELECT id FROM service_request WHERE order_id=? ORDER BY id DESC").param(orderId)
                .query(Long.class).list().stream().map(this::view).toList();
    }

    public PageResult<View> list(UserView actor, String status, int page, int size) {
        if (actor == null || !"ADMIN".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        String filter = status == null || status.isBlank() ? null : status.strip().toUpperCase(Locale.ROOT);
        if (filter != null && !STATUSES.contains(filter)) throw new ResponseStatusException(BAD_REQUEST, "INVALID_STATUS");
        String where = " WHERE (:store IS NULL OR store_id=:store) AND (:status IS NULL OR status=:status)";
        long total = db.sql("SELECT COUNT(*) FROM service_request" + where).param("store", actor.storeId())
                .param("status", filter).query(Long.class).single();
        List<View> items = db.sql("SELECT id FROM service_request" + where + " ORDER BY id DESC LIMIT :size OFFSET :offset")
                .param("store", actor.storeId()).param("status", filter).param("size", size)
                .param("offset", (page - 1L) * size).query(Long.class).list().stream().map(this::view).toList();
        return new PageResult<>(items, page, size, total);
    }

    @Transactional
    public View decide(UserView actor, long id, UUID key, DecisionInput input) {
        if (actor == null || !"ADMIN".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        RowData request = row(id, false);
        if (actor.storeId() != null && actor.storeId() != request.storeId()) {
            throw new ResponseStatusException(NOT_FOUND, "SERVICE_REQUEST_NOT_FOUND");
        }
        String action = input.action() == null ? "" : input.action().strip().toUpperCase(Locale.ROOT);
        if (!Set.of("ACCEPT", "CLOSE").contains(action)) throw new ResponseStatusException(BAD_REQUEST, "INVALID_SERVICE_ACTION");
        String feedback = input.feedback() == null ? "" : input.feedback().strip();
        if (feedback.isEmpty() || feedback.length() > 500) throw new ResponseStatusException(BAD_REQUEST, "INVALID_FEEDBACK");
        long actorId = Long.parseLong(actor.id());
        return retries.execute(actorId, "POST /admin/service-requests/" + id + "/decision", key, input, View.class, () -> {
            Row order = orders.lockForServiceRequest(request.orderId());
            RowData current = row(id, true);
            String next;
            if ("ACCEPT".equals(action)) {
                if (!"SUBMITTED".equals(current.status())) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                next = "ACCEPTED";
            } else {
                if (!"ACCEPTED".equals(current.status())) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
                next = "CLOSED";
            }
            db.sql("UPDATE service_request SET status=? WHERE id=?").params(next, id).update();
            db.sql("INSERT INTO service_request_event(request_id,action,operator_id,feedback) VALUES (?,?,?,?)")
                    .params(id, action, actorId, feedback).update();
            long event = events.append(current.orderId(), "SERVICE_" + action, order.status().name(), order.status().name(),
                    actorId, actor.role(), feedback, payload(id, current.type(), next));
            String notice = "服务请求 #" + id + ("ACCEPT".equals(action) ? " 已受理：" : " 已办结：") + feedback;
            if (notice.length() > 500) notice = notice.substring(0, 499) + "…";
            messages.write(order.userId(), event, notice);
            return view(id);
        });
    }
}
