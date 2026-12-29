package com.driveflow.modules.order;

import com.driveflow.modules.order.OrderData.*;
import com.driveflow.modules.pricing.BookingPricing.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.math.BigDecimal;

import static org.springframework.http.HttpStatus.*;

@Repository
public class OrderStore {
    private static final String SELECT = """
            SELECT id,order_no,user_id,vehicle_id,start_date,end_date,status,process_id,
                   vehicle_snapshot->>'$.model' AS model,rent_amount,overdue_amount,quote_snapshot,pickup_store_id,return_store_id,relocation_fee
              FROM rental_order
            """;
    private final JdbcClient db;
    private final ObjectMapper json;

    public OrderStore(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    public String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    Row insert(String number, long user, Vehicle vehicle, Booking input, Priced priced, String process) {
        db.sql("""
                INSERT INTO rental_order(order_no,user_id,vehicle_id,pricing_id,start_date,end_date,status,
                                         process_id,vehicle_snapshot,quote_snapshot,rent_amount,
                                         pickup_store_id,return_store_id,relocation_fee)
                VALUES (?,?,?,?,?,?,'PENDING',?,?,?,?,?,?,?)
                """).params(number, user, vehicle.id(), priced.pricingId(), input.startDate(), input.endDate(),
                process, encode(vehicle), encode(priced.quote()), new BigDecimal(priced.quote().total()).subtract(new BigDecimal(priced.quote().relocationFee())),
                priced.quote().pickupStoreId(), priced.quote().returnStoreId(), priced.quote().relocationFee()).update();
        return find(db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single(), false);
    }

    Row find(long id, boolean lock) {
        return db.sql(SELECT + " WHERE id=?" + (lock ? " FOR UPDATE" : "")).param(id).query(Row.class)
                .optional().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "ORDER_NOT_FOUND"));
    }

    long vehicleId(long id) {
        return db.sql("SELECT vehicle_id FROM rental_order WHERE id=?").param(id).query(Long.class)
                .optional().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "ORDER_NOT_FOUND"));
    }

    void transition(Row row, OrderStatus next) {
        if (db.sql("UPDATE rental_order SET status=? WHERE id=? AND status=?")
                .params(next.name(), row.id(), row.status().name()).update() != 1) {
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        }
    }

    Page<Order> list(Long owner, Long branch, OrderStatus status, String number, int page, int size) {
        String where = " WHERE (:owner IS NULL OR user_id=:owner) AND (:status IS NULL OR status=:status)"
                + " AND (:branch IS NULL OR :branch IN (pickup_store_id,return_store_id))"
                + " AND (:number IS NULL OR order_no=:number)";
        var query = db.sql(SELECT + where + " ORDER BY created_at DESC,id DESC LIMIT :size OFFSET :offset")
                .param("size", size).param("offset", (page - 1L) * size);
        var count = db.sql("SELECT COUNT(*) FROM rental_order" + where);
        for (var statement : List.of(query, count)) {
            statement.param("branch", branch).param("owner", owner).param("status", status == null ? null : status.name())
                    .param("number", number == null || number.isBlank() ? null : number.strip());
        }
        return new Page<>(query.query(Row.class).list().stream().map(row -> view(row, false)).toList(),
                page, size, count.query(Long.class).single());
    }

    Appointment appointment(long id) {
        return db.sql("""
                SELECT id,store_id,appointment_date,start_hour,abnormal,note,fee,status,reason
                FROM return_appointment WHERE order_id=? ORDER BY id DESC LIMIT 1
                """).param(id).query(Appointment.class).optional().orElse(null);
    }

    Order view(Row row, boolean detail) {
        return view(row, detail, null);
    }

    Order view(Row row, boolean detail, Appointment latestAppointment) {
        Settlement paid = null;
        List<Receipt> receipts = null;
        String reason = null;
        if (detail) {
            paid = db.sql("SELECT receipt_no,paid_at,paid_amount FROM settlement WHERE order_id=?")
                    .param(row.id()).query((rs, n) -> new Settlement(rs.getString(1), rs.getTimestamp(2).toInstant(),
                            rs.getString(3))).optional().orElse(null);
            receipts = db.sql("""
                    SELECT h.*, (SELECT GROUP_CONCAT(file_id ORDER BY id) FROM handover_photo
                        WHERE handover_id=h.id) AS photos FROM handover h WHERE order_id=? ORDER BY occurred_at,id
                    """).param(row.id()).query((rs, n) -> new Receipt(rs.getString("kind"),
                    rs.getTimestamp("occurred_at").toInstant(), rs.getInt("mileage_km"), rs.getString("condition_note"),
                    rs.getString("photos") == null ? List.of() : List.of(rs.getString("photos").split(",")))).list();
            reason = db.sql("""
                    SELECT reason FROM order_event WHERE order_id=? AND after_status IN ('REJECTED','CANCELLED')
                    AND reason IS NOT NULL ORDER BY seq DESC LIMIT 1
                    """).param(row.id()).query(String.class).optional().orElse(null);
        }
        try {
            return new Order(Long.toString(row.id()), row.orderNo(), Long.toString(row.vehicleId()), row.model(),
                    row.startDate(), row.endDate(), row.status(), row.rentAmount().add(row.relocationFee()).toPlainString(),
                    json.readValue(row.quoteSnapshot(), Quote.class),
                    row.overdueAmount() == null ? null : row.overdueAmount().toPlainString(),
                    paid == null ? null : paid.paidAmount(), paid, receipts, reason, row.pickupStoreId(),
                    row.returnStoreId(), row.relocationFee().toPlainString(),
                    detail ? (latestAppointment == null ? appointment(row.id()) : latestAppointment) : null);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("订单快照无效", e);
        }
    }
}
