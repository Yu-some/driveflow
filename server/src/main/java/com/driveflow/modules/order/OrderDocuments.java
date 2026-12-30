package com.driveflow.modules.order;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.OrderData.Row;
import com.driveflow.modules.user.entity.Account.UserView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static org.springframework.http.HttpStatus.*;

/**
 * D4/D5 订单文档与租后账务：可打印的模拟租赁单（含历次变更快照）、发票申请、车损/违章等租后事项。
 */
@RestController
@RequestMapping("/api/v1")
public class OrderDocuments {
    private static final ZoneId ZONE = Availability.ZONE;

    public record InvoiceInput(String title, String taxNo) {}
    public record Decision(String decision, String reason) {}
    public record AfterRentalInput(String type, BigDecimal amount, String reason, Long evidenceFileId, Long handoverId, Long serviceRequestId) {}

    private final OrderService orders;
    private final JdbcClient db;
    private final ObjectMapper json;
    private final Clock clock;

    public OrderDocuments(OrderService orders, JdbcClient db, ObjectMapper json, Clock clock) {
        this.orders = orders;
        this.db = db;
        this.json = json;
        this.clock = clock;
    }

    // ---------- D4 合同 ----------

    @GetMapping(value = "/orders/{id}/contract", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> contract(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                           @RequestParam(required = false) Integer version) {
        Row row = orders.requireVisible(id, actor, "ADMIN".equals(actor.role()));
        String current = row.quoteSnapshot();
        List<java.util.Map<String, Object>> changes = db.sql("""
                SELECT id,kind,delta,old_start_at,old_end_at,old_return_store_id,old_vehicle_id,new_start_at,new_end_at,new_return_store_id,new_vehicle_id,old_quote_snapshot,new_quote_snapshot,reason,decided_at
                  FROM order_change WHERE order_id=? AND status='APPROVED' ORDER BY id
                """).param(id).query((rs, n) -> {
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("kind", rs.getString("kind"));
            m.put("delta", rs.getBigDecimal("delta"));
            m.put("newEndAt", rs.getTimestamp("new_end_at"));
            m.put("oldStartAt", rs.getTimestamp("old_start_at"));
            m.put("oldEndAt", rs.getTimestamp("old_end_at"));
            m.put("oldReturnStoreId", (Long) rs.getObject("old_return_store_id"));
            m.put("oldVehicleId", (Long) rs.getObject("old_vehicle_id"));
            m.put("newStartAt", rs.getTimestamp("new_start_at"));
            m.put("newReturnStoreId", (Long) rs.getObject("new_return_store_id"));
            m.put("newVehicleId", (Long) rs.getObject("new_vehicle_id"));
            m.put("oldQuote", rs.getString("old_quote_snapshot"));
            m.put("newQuote", rs.getString("new_quote_snapshot"));
            m.put("reason", rs.getString("reason"));
            m.put("decidedAt", rs.getTimestamp("decided_at"));
            return m;
        }).list();
        String snapshot = current;
        String versionLabel = "当前生效 V" + row.orderVersion();
        if (version != null) {
            if (version <= 1) {
                snapshot = changes.isEmpty() ? current : String.valueOf(changes.get(0).get("oldQuote"));
                versionLabel = "初始版 V1";
            } else {
                int idx = Math.min(version - 1, changes.size());
                snapshot = idx <= 0 ? current : String.valueOf(changes.get(idx - 1).get("newQuote"));
                versionLabel = "V" + version;
            }
        }
        JsonNode quote;
        try {
            quote = json.readTree(snapshot);
        } catch (Exception e) {
            throw new IllegalStateException("报价快照无效", e);
        }
        String user = db.sql("SELECT nickname FROM user_account WHERE id=?").param(row.userId())
                .query(String.class).optional().orElse("承租人");
        String vModel = row.model();
        long vVehicle = row.vehicleId(), vReturn = row.returnStoreId();
        String vItinerary = itinerary(row);
        if (version != null) {
            if (version <= 1 && !changes.isEmpty()) {
                var c = changes.get(0);
                if (c.get("oldReturnStoreId") != null) vReturn = (Long) c.get("oldReturnStoreId");
                if (c.get("oldVehicleId") != null) vVehicle = (Long) c.get("oldVehicleId");
                Timestamp os = (Timestamp) c.get("oldStartAt"), oe = (Timestamp) c.get("oldEndAt");
                if (os != null && oe != null) vItinerary = rangeText(os.toInstant(), oe.toInstant());
            } else if (version != null && version > 1 && version - 2 < changes.size()) {
                var c = changes.get(version - 2);
                if (c.get("newReturnStoreId") != null) vReturn = (Long) c.get("newReturnStoreId");
                if (c.get("newVehicleId") != null) vVehicle = (Long) c.get("newVehicleId");
                Timestamp ns = (Timestamp) c.get("newStartAt"), ne = (Timestamp) c.get("newEndAt");
                Timestamp os = (Timestamp) c.get("oldStartAt");
                if (ns != null && ne != null) vItinerary = rangeText(ns.toInstant(), ne.toInstant());
                else if (os != null && ne != null) vItinerary = rangeText(os.toInstant(), ne.toInstant());
            }
        }
        StringBuilder items = new StringBuilder();
        for (JsonNode item : quote.path("items")) {
            items.append("<tr><td>").append(esc(item.path("label").asText(item.path("code").asText())))
                    .append("</td><td>").append(esc(item.path("quantity").asText("1")))
                    .append("</td><td>").append(esc(item.path("unitPrice").asText("")))
                    .append("</td><td>").append(esc(item.path("amount").asText(""))).append("</td></tr>");
        }
        if (items.length() == 0) {
            items.append("<tr><td>日租合计</td><td>1</td><td>").append(esc(quote.path("subtotal").asText("")))
                    .append("</td><td>").append(esc(quote.path("subtotal").asText(""))).append("</td></tr>");
        }
        StringBuilder history = new StringBuilder();
        for (var c : changes) {
            history.append("<tr><td>#").append(c.get("id")).append("</td><td>").append(esc(String.valueOf(c.get("kind"))))
                    .append("</td><td>").append(c.get("delta")).append("</td><td>")
                    .append(esc(String.valueOf(c.get("reason") == null ? "" : c.get("reason")))).append("</td></tr>");
        }
        String html = """
                <!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><title>模拟租赁单</title>
                <style>body{font-family:"Microsoft YaHei",sans-serif;max-width:760px;margin:24px auto;color:#1f2937}
                h1{font-size:22px}table{width:100%%;border-collapse:collapse;margin:10px 0}
                td,th{border:1px solid #d1d5db;padding:6px 8px;text-align:left;font-size:13px}
                .muted{color:#6b7280;font-size:12px}@media print{button{display:none}}</style></head><body>
                <h1>驭途 DriveFlow 模拟租赁单</h1>
                <p class="muted">本文件为课程演示用模拟合同，不构成真实租赁凭证。打印时间：%s</p>
                <p><b>订单号：</b>%s　<b>合同版本：</b>%s　<b>承租人：</b>%s</p>
                <p><b>车辆：</b>%s（编号 %s）　<b>取车门店：</b>%s　<b>还车门店：</b>%s</p>
                <p><b>约定取车：</b>%s　<b>约定归还：</b>%s</p>
                <h3>费用明细</h3><table><tr><th>项目</th><th>数量</th><th>单价</th><th>金额</th></tr>%s</table>
                <p><b>预计合计：</b>¥%s　<b>异地费：</b>%s</p>
                <p><b>保障方案：</b>%s　<b>押金口径：</b>车辆押金 2,000 元（模拟免押可免）＋违章押金 500 元，押金单列、不计营收</p>
                <h3>历次生效变更</h3><table><tr><th>编号</th><th>类型</th><th>差额</th><th>说明</th></tr>%s</table>
                <p class="muted">历史版本合同按生效快照出具，新价格规则或后续改单不会改写已生效版本。</p>
                <button onclick="window.print()">打印 / 另存为 PDF</button></body></html>
                """.formatted(esc(Instant.now().atZone(ZONE).toLocalDateTime().toString()),
                esc(row.orderNo()), esc(versionLabel), esc(user), esc(vModel), vVehicle,
                row.pickupStoreId(), vReturn, esc(vItinerary), quote.path("payable").asText(quote.path("total").asText()),
                items.toString(), esc(quote.path("total").asText("")), esc(quote.path("relocationFee").asText("0.00")),
                esc(quote.path("protectionPlan").isNull() || quote.path("protectionPlan").isMissingNode() ? "未选" : quote.path("protectionPlan").asText()),
                history.length() == 0 ? "<tr><td colspan=\"4\">无</td></tr>" : history.toString());
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "text/html; charset=utf-8")
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=contract-" + row.orderNo() + ".html")
                .body(html);
    }

    private String rangeText(Instant start, Instant end) {
        var from = OffsetDateTime.ofInstant(start, ZONE);
        var to = OffsetDateTime.ofInstant(end, ZONE);
        return from.toLocalDate() + " " + from.toLocalTime() + " 至 " + to.toLocalDate() + " " + to.toLocalTime();
    }

    private String itinerary(Row row) {
        if (row.startAt() == null) return row.startDate() + " 至 " + row.endDate();
        return OffsetDateTime.ofInstant(row.startAt(), ZONE).toLocalDate() + " " + OffsetDateTime.ofInstant(row.startAt(), ZONE).toLocalTime()
                + " 至 " + OffsetDateTime.ofInstant(row.endAt(), ZONE).toLocalDate() + " " + OffsetDateTime.ofInstant(row.endAt(), ZONE).toLocalTime();
    }

    private static String esc(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    @GetMapping(value = "/orders/{id}/contract.pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    public ResponseEntity<byte[]> contractPdf(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                              @RequestParam(required = false) Integer version) {
        ResponseEntity<String> html = contract(actor, id, version);
        Row row = orders.requireVisible(id, actor, "ADMIN".equals(actor.role()));
        String text = html.getBody() == null ? "" : html.getBody()
                .replaceAll("<[^>]+>", "\n").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&nbsp;", " ");
        java.util.List<String> lines = new java.util.ArrayList<>();
        lines.add("驭途 DriveFlow 模拟租赁单（课程演示用模拟合同）");
        for (String part : text.split("\n")) {
            String trimmed = part.strip();
            if (!trimmed.isEmpty()) lines.add(trimmed);
        }
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=contract-" + row.orderNo() + ".pdf")
                .contentType(MediaType.APPLICATION_PDF).body(PdfText.build(lines));
    }

    @GetMapping(value = "/orders/{id}/bill.pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    public ResponseEntity<byte[]> billPdf(@AuthenticationPrincipal UserView actor, @PathVariable long id) {
        Row row = orders.requireVisible(id, actor, "ADMIN".equals(actor.role()));
        BigDecimal overdue = row.overdueAmount() == null ? BigDecimal.ZERO : row.overdueAmount();
        BigDecimal receivable = row.rentAmount().add(row.relocationFee()).add(overdue);
        BigDecimal net = db.sql("""
                SELECT COALESCE(SUM(CASE WHEN kind IN ('PAY','SUPPLEMENT') THEN amount ELSE 0 END),0)
                     - COALESCE(SUM(CASE WHEN kind='REFUND' THEN amount ELSE 0 END),0)
                  FROM payment_entry WHERE order_id=? AND status='SUCCESS'
                """).param(id).query(BigDecimal.class).single();
        java.util.List<String> lines = new java.util.ArrayList<>();
        lines.add("驭途 DriveFlow 模拟账单（课程演示）");
        lines.add("订单号：" + row.orderNo() + "　状态：" + row.status());
        lines.add("车型：" + row.model() + "　车辆编号：" + row.vehicleId());
        lines.add("租期：" + itinerary(row));
        var adjustment = db.sql("""
                SELECT final_bill_snapshot->>'$.originalRentAmount',
                       final_bill_snapshot->>'$.earlyReturnRefund'
                  FROM rental_order WHERE id=?
                """).param(id).query((rs, n) -> new String[]{rs.getString(1), rs.getString(2)}).optional();
        if (adjustment.isPresent() && adjustment.get()[1] != null
                && new BigDecimal(adjustment.get()[1]).signum() > 0) {
            lines.add("原成交租金：" + adjustment.get()[0] + "　提前还车退款：" + adjustment.get()[1]
                    + "　重算后租金：" + row.rentAmount() + "　异地费：" + row.relocationFee());
        } else {
            lines.add("成交租金：" + row.rentAmount() + "　异地费：" + row.relocationFee() + "　冻结补收：" + overdue);
        }
        lines.add("当前应收：" + receivable.setScale(2, java.math.RoundingMode.HALF_UP) + "　净已付：" + net.setScale(2, java.math.RoundingMode.HALF_UP));
        var settle = db.sql("SELECT receipt_no,paid_amount,paid_at,receivable_amount,net_paid_amount,balance_amount FROM settlement WHERE order_id=?")
                .param(id).query((rs, n) -> new Object[]{rs.getString("receipt_no"), rs.getBigDecimal("paid_amount"),
                        rs.getTimestamp("paid_at"), rs.getBigDecimal("receivable_amount"), rs.getBigDecimal("net_paid_amount"),
                        rs.getBigDecimal("balance_amount")}).optional();
        if (settle.isPresent()) {
            var s = settle.get();
            lines.add("结算凭证：" + s[0] + "　入账时间：" + s[2] + "　实收：" + s[1]);
            lines.add("结算应收：" + s[3] + "　结算净已付：" + s[4] + "　差额：" + s[5]);
        } else {
            lines.add("尚未结算：差额为正应补、为负应退，结清并处理完租后事项后方可确认结算单。");
        }
        lines.add("押金：车辆押金 2000 元（模拟免押可免）+ 违章押金 500 元；押金与租后扣款单列，不计入租金营收。");
        var entries = db.sql("SELECT kind,amount,status,deposit_type FROM payment_entry WHERE order_id=? ORDER BY id")
                .param(id).query((rs, n) -> rs.getString("kind") + " " + rs.getBigDecimal("amount") + " " + rs.getString("status")
                        + (rs.getString("deposit_type") == null ? "" : " " + rs.getString("deposit_type"))).list();
        for (String entry : entries) lines.add("流水：" + entry);
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=bill-" + row.orderNo() + ".pdf")
                .contentType(MediaType.APPLICATION_PDF).body(PdfText.build(lines));
    }

    // ---------- D4 发票 ----------

    public record InvoiceView(long id, long orderId, String title, String taxNo, String amount, String status,
                              String reason, String createdAt, String decidedAt) {}

    @PostMapping("/orders/{id}/invoices")
    @ResponseStatus(CREATED)
    @Transactional
    public ApiResponse<InvoiceView> applyInvoice(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                 @RequestBody InvoiceInput input) {
        if (!"USER".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        Row row = orders.lockForSelfService(id, actor);
        if (row.status() != OrderStatus.SETTLED) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        if (input == null || input.title() == null || input.title().trim().isEmpty() || input.title().trim().length() > 80)
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_REASON");
        if (db.sql("SELECT 1 FROM invoice_request WHERE order_id=? AND status IN ('PENDING','ISSUED') LIMIT 1")
                .param(id).query(Long.class).optional().isPresent())
            throw new ResponseStatusException(CONFLICT, "INVOICE_ALREADY_REQUESTED");
        BigDecimal amount = db.sql("SELECT paid_amount FROM settlement WHERE order_id=?").param(id)
                .query(BigDecimal.class).optional().orElseThrow(() -> new ResponseStatusException(CONFLICT, "INVALID_STATE"));
        db.sql("""
                INSERT INTO invoice_request(order_id,user_id,title,tax_no,amount,status) VALUES (?,?,?,?,?,'PENDING')
                """).params(id, Long.parseLong(actor.id()), input.title().trim(),
                input.taxNo() == null || input.taxNo().isBlank() ? null : input.taxNo().trim(), amount).update();
        long invoiceId = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        return ApiResponse.ok(invoice(invoiceId));
    }

    @GetMapping({"/orders/{id}/invoices", "/admin/orders/{id}/invoices"})
    public ApiResponse<List<InvoiceView>> invoices(@AuthenticationPrincipal UserView actor, @PathVariable long id) {
        orders.requireVisible(id, actor, "ADMIN".equals(actor.role()));
        return ApiResponse.ok(db.sql("SELECT * FROM invoice_request WHERE order_id=? ORDER BY id DESC").param(id)
                .query((rs, n) -> invoiceMap(rs)).list());
    }

    @PostMapping("/admin/orders/{id}/invoices/{invoiceId}/decision")
    @Transactional
    public ApiResponse<InvoiceView> decideInvoice(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                  @PathVariable long invoiceId, @RequestBody Decision input) {
        Row row = orders.lockForHandover(id, actor);
        actor.requireStore(row.returnStoreId());
        String decision = input == null || input.decision() == null ? "" : input.decision().trim().toUpperCase();
        if (!decision.equals("ISSUE") && !decision.equals("REJECT"))
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_KIND");
        String reason = input.reason() == null ? null : input.reason().strip();
        if (decision.equals("REJECT") && (reason == null || reason.isBlank()))
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_REASON");
        int updated = db.sql("""
                UPDATE invoice_request SET status=?,reason=?,operator_id=?,decided_at=NOW(3)
                 WHERE id=? AND order_id=? AND status='PENDING'
                """).params(decision.equals("ISSUE") ? "ISSUED" : "REJECTED", reason, Long.parseLong(actor.id()),
                invoiceId, id).update();
        if (updated != 1) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        return ApiResponse.ok(invoice(invoiceId));
    }

    private InvoiceView invoice(long id) {
        return db.sql("SELECT * FROM invoice_request WHERE id=?").param(id).query((rs, n) -> invoiceMap(rs)).single();
    }

    private InvoiceView invoiceMap(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp created = rs.getTimestamp("created_at"), decided = rs.getTimestamp("decided_at");
        return new InvoiceView(rs.getLong("id"), rs.getLong("order_id"), rs.getString("title"), rs.getString("tax_no"),
                rs.getBigDecimal("amount").toPlainString(), rs.getString("status"), rs.getString("reason"),
                created == null ? null : created.toInstant().toString(), decided == null ? null : decided.toInstant().toString());
    }

    // ---------- D5 租后事项 ----------

    public record AfterRentalView(long id, long orderId, String type, String status, String amount, String reason,
                                  Long evidenceFileId, Long handoverId, Long serviceRequestId, Long operatorId,
                                  Long reviewerId, String createdAt, String decidedAt, String outstanding,
                                  String responseNote, String decisionNote, Timestamp respondedAt, Timestamp paidAt) {}

    public record HandoverOption(long id, String kind, Instant occurredAt, int mileageKm, String condition, List<Long> photoIds) {}
    public record ServiceRequestOption(long id, String type, String status, String description, Instant createdAt) {}
    public record AfterRentalTargets(List<HandoverOption> handovers, List<ServiceRequestOption> serviceRequests) {}

    @GetMapping("/admin/orders/{id}/after-rental-targets")
    public ApiResponse<AfterRentalTargets> afterRentalTargets(@AuthenticationPrincipal UserView actor,
                                                              @PathVariable long id) {
        requireAdmin(actor);
        Row row = orders.requireVisible(id, actor, true);
        actor.requireStore(row.returnStoreId());
        List<HandoverOption> handovers = db.sql("""
                SELECT id,kind,occurred_at,mileage_km,condition_note FROM handover WHERE order_id=? ORDER BY id
                """).param(id).query((rs, n) -> new HandoverOption(rs.getLong("id"), rs.getString("kind"),
                rs.getTimestamp("occurred_at").toInstant(), rs.getInt("mileage_km"),
                rs.getString("condition_note"), db.sql("SELECT file_id FROM handover_photo WHERE handover_id=?")
                        .param(rs.getLong("id")).query(Long.class).list())).list();
        // 工单按提交时的受理店逐条授权；改店后的当前还车店只能看到自己受理的工单，总部可看全部。
        List<ServiceRequestOption> serviceRequests = db.sql("""
                SELECT id,type,status,description,created_at FROM service_request
                 WHERE order_id=:orderId AND (:store IS NULL OR store_id=:store) ORDER BY id
                """).param("orderId", id).param("store", actor.storeId())
                .query((rs, n) -> new ServiceRequestOption(rs.getLong("id"), rs.getString("type"),
                        rs.getString("status"), rs.getString("description"),
                        rs.getTimestamp("created_at").toInstant())).list();
        return ApiResponse.ok(new AfterRentalTargets(handovers, serviceRequests));
    }

    @PostMapping("/admin/orders/{id}/after-rental-cases")
    @ResponseStatus(CREATED)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResponse<AfterRentalView> openCase(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                 @RequestBody AfterRentalInput input) {
        requireAdmin(actor);
        Row row = orders.lockForHandover(id, actor);
        actor.requireStore(row.returnStoreId());
        if (row.status() != OrderStatus.RETURNED && row.status() != OrderStatus.SETTLED)
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        if (input == null || input.type() == null || !List.of("DAMAGE", "VIOLATION", "OTHER").contains(input.type())
                || input.reason() == null || input.reason().isBlank() || input.reason().length() > 300)
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_TARGET");
        BigDecimal amount = input.amount() == null ? BigDecimal.ZERO : input.amount();
        if (amount.signum() < 0 || amount.scale() > 2 || amount.compareTo(new BigDecimal("9999999999.99")) > 0)
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_AMOUNT");
        if ("DAMAGE".equals(input.type()) && input.evidenceFileId() == null)
            throw new ResponseStatusException(BAD_REQUEST, "DAMAGE_EVIDENCE_REQUIRED");
        if (input.evidenceFileId() != null && !db.sql("""
                SELECT hp.file_id FROM handover_photo hp JOIN handover h ON h.id=hp.handover_id
                WHERE hp.file_id=? AND h.order_id=? LIMIT 1
                """).params(input.evidenceFileId(), id).query(Long.class).optional().isPresent())
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_PHOTO");
        if (input.handoverId() != null && !db.sql("SELECT 1 FROM handover WHERE id=? AND order_id=?")
                .params(input.handoverId(), id).query(Long.class).optional().isPresent())
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_TARGET");
        if (input.serviceRequestId() != null && !db.sql("SELECT 1 FROM service_request WHERE id=? AND order_id=?")
                .params(input.serviceRequestId(), id).query(Long.class).optional().isPresent())
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_TARGET");
        db.sql("""
                INSERT INTO after_rental_case(order_id,type,status,amount,reason,evidence_file_id,handover_id,
                  service_request_id,operator_id) VALUES (?,?,'OPEN',?,?,?,?,?,?)
                """).params(id, input.type(), amount, input.reason().strip(), input.evidenceFileId(), input.handoverId(),
                input.serviceRequestId(), Long.parseLong(actor.id())).update();
        long caseId = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        orders.notifyOrder(row, actor, "CASE_OPEN", "新增租后事项，请核对凭证并确认或申诉", java.util.Map.of("caseId", caseId));
        return ApiResponse.ok(afterRental(caseId));
    }

    @GetMapping({"/orders/{id}/after-rental-cases", "/admin/orders/{id}/after-rental-cases"})
    public ApiResponse<List<AfterRentalView>> afterRentals(@AuthenticationPrincipal UserView actor, @PathVariable long id) {
        boolean admin = "ADMIN".equals(actor.role());
        Row row = orders.requireVisible(id, actor, admin);
        // 租后定损、违章和申诉归当前还车店处理；取车店不因曾经经办取车而获得这些内容。
        if (admin) actor.requireStore(row.returnStoreId());
        return ApiResponse.ok(db.sql("SELECT * FROM after_rental_case WHERE order_id=? ORDER BY id DESC").param(id)
                .query((rs, n) -> afterRentalMap(rs)).list());
    }

    @PostMapping("/orders/{id}/after-rental-cases/{caseId}/response")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResponse<AfterRentalView> respond(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                @PathVariable long caseId, @RequestBody Decision input) {
        Row row = orders.lockForSelfService(id, actor);
        var current = afterRental(caseId);
        if (current.orderId() != id) throw new ResponseStatusException(NOT_FOUND, "ORDER_NOT_FOUND");
        String note = input.reason() == null ? "" : input.reason().strip();
        String action = input.decision();
        if ("PAY".equals(action)) {
            if ("PAID".equals(current.status())) return ApiResponse.ok(current);
            if (!"DUE".equals(current.status())) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
            db.sql("""
                    INSERT INTO payment_entry(order_id,business_key,kind,amount,status,operator_id,succeeded_at)
                    VALUES (?,?,'CASE_PAY',?,'SUCCESS',?,NOW(3))
                    """).params(id, id + ":CASE_PAY:" + caseId, new BigDecimal(current.outstanding()), row.userId()).update();
            db.sql("UPDATE after_rental_case SET status='PAID',paid_at=NOW(3),outstanding=0 WHERE id=?")
                    .param(caseId).update();
        } else {
            if (!"OPEN".equals(current.status())) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
            boolean dispute = "DISPUTE".equals(action);
            if ((!dispute && !"CONFIRM".equals(action)) || note.length() > 300 || (dispute && note.isEmpty()))
                throw new ResponseStatusException(BAD_REQUEST, "INVALID_REASON");
            db.sql("UPDATE after_rental_case SET status=?,response_note=?,responded_at=NOW(3) WHERE id=?")
                    .params(dispute ? "DISPUTED" : "CONFIRMED", note, caseId).update();
        }
        orders.notifyOrder(row, actor, "CASE_" + action, switch (action) {
            case "PAY" -> "租后补款已支付 ¥" + current.outstanding();
            case "DISPUTE" -> "租后事项已申诉，等待总部复核";
            default -> "租后事项已确认，等待门店处理";
        }, java.util.Map.of("caseId", caseId));
        return ApiResponse.ok(afterRental(caseId));
    }

    @PostMapping("/admin/orders/{id}/after-rental-cases/{caseId}/decision")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResponse<AfterRentalView> decideCase(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                   @PathVariable long caseId, @RequestBody Decision input) {
        Row row = orders.lockForHandover(id, actor);
        AfterRentalView current = afterRental(caseId);
        boolean deduct = "DEDUCT".equals(input.decision());
        boolean dispute = "DISPUTED".equals(current.status());
        String note = input.reason() == null ? "" : input.reason().strip();
        if (!deduct && !"WAIVE".equals(input.decision())) throw new ResponseStatusException(BAD_REQUEST, "INVALID_KIND");
        if (current.orderId() != id || !List.of("OPEN","CONFIRMED","DISPUTED").contains(current.status()))
            throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        if (dispute && actor.storeId() != null) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        if (note.length() > 300 || (dispute && note.isEmpty())) throw new ResponseStatusException(BAD_REQUEST, "INVALID_REASON");
        String state = "WAIVED";
        BigDecimal due = BigDecimal.ZERO;
        long admin = Long.parseLong(actor.id());
        if (deduct) {
            if ("OPEN".equals(current.status())) throw new ResponseStatusException(CONFLICT, "CASE_UNCONFIRMED");
            if ("DAMAGE".equals(current.type()) && current.evidenceFileId() == null)
                throw new ResponseStatusException(BAD_REQUEST, "DAMAGE_EVIDENCE_REQUIRED");
            BigDecimal amount = new BigDecimal(current.amount());
            if (amount.signum() <= 0) throw new ResponseStatusException(BAD_REQUEST, "INVALID_AMOUNT");
            String type = "VIOLATION".equals(current.type()) ? "TRAFFIC" : "VEHICLE";
            // 订单锁串行化同单定损、解押及补款。已结算订单不再占用待解冻资金。
            BigDecimal used = BigDecimal.ZERO;
            if (row.status() == OrderStatus.RETURNED) {
                var source = db.sql("""
                        SELECT id FROM payment_entry WHERE order_id=? AND deposit_type=? AND kind='FREEZE'
                        AND status='SUCCESS' LIMIT 1 FOR UPDATE
                        """).params(id, type).query(Long.class).optional();
                if (source.isPresent()) {
                    BigDecimal balance = db.sql("""
                            SELECT COALESCE(SUM(IF(kind='FREEZE',amount,-amount)),0) FROM payment_entry
                             WHERE order_id=? AND deposit_type=? AND status='SUCCESS' AND kind IN ('FREEZE','RELEASE','DEDUCT')
                            """).params(id, type).query(BigDecimal.class).single();
                    used = amount.min(balance.max(BigDecimal.ZERO));
                    if (used.signum() > 0) db.sql("""
                            INSERT INTO payment_entry(order_id,business_key,kind,amount,status,deposit_type,source_entry_id,operator_id,succeeded_at)
                            VALUES (?,?,'DEDUCT',?,'SUCCESS',?,?,?,NOW(3))
                            """).params(id, id + ":CASE:" + caseId, used, type, source.get(), admin).update();
                }
            }
            due = amount.subtract(used);
            state = due.signum() > 0 ? "DUE" : "DEDUCTED";
        }
        db.sql("""
                UPDATE after_rental_case SET status=?,outstanding=?,decision_note=?,reviewer_id=?,decided_at=NOW(3)
                 WHERE id=? AND order_id=?
                """).params(state, due, note, admin, caseId, id).update();
        orders.notifyOrder(row, actor, "CASE_" + state, !deduct ? "租后事项已豁免" :
                "租后事项已核定，押金扣除 ¥" + new BigDecimal(current.amount()).subtract(due) + "，待补 ¥" + due,
                java.util.Map.of("caseId", caseId));
        return ApiResponse.ok(afterRental(caseId));
    }

    @GetMapping("/admin/after-rental-cases")
    public ApiResponse<List<AfterRentalView>> adminCases(@AuthenticationPrincipal UserView actor,
                                                         @RequestParam(required = false) String status) {
        requireAdmin(actor);
        long store = actor.storeId() == null ? -1L : actor.storeId();
        return ApiResponse.ok(db.sql("""
                SELECT c.* FROM after_rental_case c JOIN rental_order o ON o.id=c.order_id
                 WHERE (:status = '' OR c.status=:status) AND (:store < 0 OR o.return_store_id=:store)
                 ORDER BY c.id DESC
                """).param("status", status == null ? "" : status).param("store", store)
                .query((rs, n) -> afterRentalMap(rs)).list());
    }

    private AfterRentalView afterRental(long id) {
        return db.sql("SELECT * FROM after_rental_case WHERE id=?").param(id).query((rs, n) -> afterRentalMap(rs)).single();
    }

    private AfterRentalView afterRentalMap(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp created = rs.getTimestamp("created_at"), decided = rs.getTimestamp("decided_at");
        return new AfterRentalView(rs.getLong("id"), rs.getLong("order_id"), rs.getString("type"), rs.getString("status"),
                rs.getBigDecimal("amount").toPlainString(), rs.getString("reason"), (Long) rs.getObject("evidence_file_id"),
                (Long) rs.getObject("handover_id"), (Long) rs.getObject("service_request_id"), rs.getLong("operator_id"),
                (Long) rs.getObject("reviewer_id"), created == null ? null : created.toInstant().toString(),
                decided == null ? null : decided.toInstant().toString(), rs.getBigDecimal("outstanding").toPlainString(),
                rs.getString("response_note"), rs.getString("decision_note"), rs.getTimestamp("responded_at"), rs.getTimestamp("paid_at"));
    }

    private static void requireAdmin(UserView actor) {
        if (!"ADMIN".equals(actor.role())) throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
    }
}
