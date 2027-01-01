package com.driveflow.modules.handover;

import com.driveflow.modules.order.Availability;
import com.driveflow.modules.order.OrderChanges;
import com.driveflow.modules.order.OrderData;
import com.driveflow.modules.order.OrderDocuments;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.settlement.PaymentData.Pay;
import com.driveflow.modules.settlement.PaymentService;
import com.driveflow.modules.settlement.SettlementService;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.license.DriverLicenseData;
import com.driveflow.modules.user.license.DriverLicenseService;
import org.flowable.engine.HistoryService;
import org.flowable.engine.RuntimeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.driveflow.modules.order.OrderStatus.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;

/** D 剩余项：D2 油电读数、D3 自助交接与复核、D4 合同/发票、D5 车损违章租后账务。 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {"DB_NAME=driveflow_test", "driveflow.demo-enabled=false"})
class D3D4D5IntegrationTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Autowired JdbcTemplate db;
    @Autowired OrderService orders;
    @Autowired OrderChanges changes;
    @Autowired SelfHandoverService self;
    @Autowired HandoverService handovers;
    @Autowired PaymentService payments;
    @Autowired SettlementService settlements;
    @Autowired OrderDocuments documents;
    @Autowired Availability availability;
    @MockitoSpyBean DriverLicenseService licenses;
    @Autowired RuntimeService runtime;
    @Autowired HistoryService history;

    final String tag = UUID.randomUUID().toString().substring(0, 12);
    UserView admin, driver;
    long car, fileId;
    String carId, storageKey;
    Path storedFile;
    LocalDate day;
    OffsetDateTime startAt, endAt;

    private UserView account(String role, String suffix) {
        String name = tag + suffix;
        db.update("INSERT INTO user_account(username,password_hash,nickname,role,status) VALUES (?,'!',?,?,'ACTIVE')",
                name, name, role);
        return new UserView(db.queryForObject("SELECT id FROM user_account WHERE username=?", String.class, name),
                name, name, role, "ACTIVE");
    }

    @BeforeEach
    void setup() throws Exception {
        assertEquals("driveflow_test", db.queryForObject("SELECT DATABASE()", String.class));
        admin = account("ADMIN", "admin");
        driver = account("USER", "driver");
        db.update("""
                INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status)
                VALUES (?,'demo','S7','SUV',5,300,'LISTED')
                """, tag);
        car = db.queryForObject("SELECT id FROM vehicle WHERE plate_no=?", Long.class, tag);
        carId = String.valueOf(car);
        db.update("""
                INSERT INTO pricing_version(version_no,weekend_rate,tiers,publisher_id,
                  hour_rate,overdue_hour_rate,grace_minutes,prep_minutes,prep_fee)
                SELECT COALESCE(MAX(version_no),0)+1,1.2,'[{"minDays":3,"rate":0.95}]',?,20,20,30,30,20
                  FROM pricing_version
                """, admin.id());
        db.update("UPDATE store SET self_pickup=TRUE, self_return=TRUE WHERE id=1");
        day = ZonedDateTime.now(ZONE).toLocalDate().plusDays(2);
        startAt = day.atTime(10, 0).atZone(ZONE).toOffsetDateTime();
        endAt = day.atTime(15, 0).atZone(ZONE).toOffsetDateTime();
        doReturn(new DriverLicenseData.Eligibility("ELIGIBLE", true, false, "C1", day.plusYears(1)))
                .when(licenses).eligibility(anyLong(), any(), any(), anyString());
        storageKey = "selftest-" + tag + ".png";
        Path dir = Path.of("data", "files");
        Files.createDirectories(dir);
        storedFile = dir.resolve(storageKey);
        Files.write(storedFile, new byte[]{(byte) 0x89, 'P', 'N', 'G', 1, 2, 3, 4});
        db.update("INSERT INTO file_asset(uploader_id,storage_key,mime_type,byte_size,scope) VALUES (?,?,?,?,?)",
                Long.parseLong(driver.id()), storageKey, "image/png", 8, "HANDOVER");
        fileId = db.queryForObject("SELECT id FROM file_asset WHERE storage_key=?", Long.class, storageKey);
    }

    @AfterEach
    void cleanup() throws Exception {
        if (admin == null) return;
        db.update("UPDATE store SET self_pickup=FALSE, self_return=FALSE WHERE id=1");
        var ids = db.queryForList("SELECT process_id FROM rental_order WHERE vehicle_id=?", String.class, car);
        for (String id : ids) {
            if (id != null) {
                if (runtime.createProcessInstanceQuery().processInstanceId(id).count() > 0)
                    runtime.deleteProcessInstance(id, "test cleanup");
                history.deleteHistoricProcessInstance(id);
            }
        }
        // 二维码会话引用租后事项与流水，清理时必须先删会话。
        db.update("DELETE ps FROM payment_session ps JOIN rental_order o ON o.id=ps.order_id WHERE o.vehicle_id=?", car);
        db.update("DELETE FROM after_rental_case WHERE order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE FROM service_request WHERE order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE FROM invoice_request WHERE order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE sh FROM self_handover sh JOIN rental_order o ON o.id=sh.order_id WHERE o.vehicle_id=?", car);
        db.update("UPDATE payment_entry p JOIN rental_order o ON p.order_id=o.id SET p.source_entry_id=NULL WHERE o.vehicle_id=?", car);
        db.update("DELETE p FROM payment_entry p JOIN rental_order o ON p.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE hp FROM handover_photo hp JOIN handover h ON h.id=hp.handover_id JOIN rental_order o ON o.id=h.order_id WHERE o.vehicle_id=?", car);
        db.update("DELETE h FROM handover h JOIN rental_order o ON o.id=h.order_id WHERE o.vehicle_id=?", car);
        db.update("DELETE s FROM settlement s JOIN rental_order o ON o.id=s.order_id WHERE o.vehicle_id=?", car);
        db.update("DELETE n FROM notification n JOIN order_event e ON n.event_id=e.id JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE e FROM order_event e JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE FROM order_change WHERE order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE FROM return_appointment WHERE order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE FROM vehicle_transfer WHERE vehicle_id=?", car);
        db.update("DELETE FROM rental_order WHERE vehicle_id=?", car);
        db.update("DELETE FROM vehicle_status_history WHERE vehicle_id=?", car);
        db.update("DELETE FROM vehicle WHERE id=?", car);
        db.update("DELETE FROM pricing_version WHERE publisher_id=?", admin.id());
        db.update("DELETE FROM file_asset WHERE storage_key=?", storageKey);
        db.update("DELETE k FROM idempotency_record k JOIN user_account u ON k.actor_id=u.id WHERE u.username LIKE ?", tag + "%");
        db.update("DELETE FROM user_account WHERE username LIKE ?", tag + "%");
        if (storedFile != null) Files.deleteIfExists(storedFile);
    }

    private void makePickupWindowNow(long id) {
        Instant now = Instant.now();
        db.update("UPDATE rental_order SET start_at=?,end_at=?,start_date=?,end_date=? WHERE id=?",
                Timestamp.from(now.minusSeconds(1800)), Timestamp.from(now.plusSeconds(7200)),
                LocalDate.now(ZONE), LocalDate.now(ZONE), id);
    }

    private long approvedPaidOrder() {
        var quote = orders.quote(new OrderData.Dates(carId, startAt, endAt));
        long id = Long.parseLong(orders.book(driver, UUID.randomUUID(),
                new OrderData.Booking(carId, startAt, endAt, quote.quoteFingerprint(), 1L, 1L, null)).id());
        orders.decide(id, admin, UUID.randomUUID(), new OrderData.Review(OrderData.Decision.APPROVE, null));
        payments.pay(driver, id, new Pay("INITIAL", false));
        makePickupWindowNow(id);
        return id;
    }

    private SelfHandoverService.Input selfInput() {
        return new SelfHandoverService.Input(300, "40%", "右前轻微划痕，其余正常", "B2-07", List.of(String.valueOf(fileId)));
    }

    /** 走完自助取车→自助还车提交→门店复核→结算 的订单，返回订单 id。 */
    private long settledTimedOrder() {
        long id = approvedPaidOrder();
        var out = self.selfCheckout(driver, id, UUID.randomUUID(),
                new SelfHandoverService.Input(100, "65%", "车况正常", "A1-02", List.of(String.valueOf(fileId))));
        assertEquals("APPROVED", out.status());
        assertEquals(RENTING, orders.detail(id, driver, false).status());
        var sub = self.selfReturn(driver, id, UUID.randomUUID(), selfInput());
        assertEquals("PENDING_REVIEW", sub.status());
        var reviewed = self.decide(admin, id, sub.id(), UUID.randomUUID(),
                new SelfHandoverService.Review("APPROVE", null, false));
        assertEquals("APPROVED", reviewed.status());
        assertEquals(RETURNED, orders.detail(id, driver, false).status());
        assertTrue(settlements.settle(admin, id, UUID.randomUUID()).status() == SETTLED);
        return id;
    }

    @Test
    void selfHandoverKeepsVehicleUntilReviewThenBillsFromSubmissionTime() {
        long id = approvedPaidOrder();
        var out = self.selfCheckout(driver, id, UUID.randomUUID(),
                new SelfHandoverService.Input(100, "65%", "车况正常", "A1-02", List.of(String.valueOf(fileId))));
        assertEquals("CHECKOUT", out.kind());
        assertEquals(RENTING, orders.detail(id, driver, false).status());
        assertEquals("65%", db.queryForObject("SELECT energy_level FROM handover WHERE order_id=? AND kind='OUT'", String.class, id));

        Instant before = Instant.now();
        var sub = self.selfReturn(driver, id, UUID.randomUUID(), selfInput());
        assertEquals("PENDING_REVIEW", sub.status());
        // 仅提交照片不释放车辆、不迁移库存、不生成正式归还凭证。
        assertEquals(RENTING, orders.detail(id, driver, false).status());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM handover WHERE order_id=? AND kind='IN'", Integer.class, id));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM vehicle_transfer WHERE vehicle_id=?", Integer.class, car));
        // 复核期间暂停续租与重复还车。
        var pending = assertThrows(ResponseStatusException.class, () -> self.selfReturn(driver, id, UUID.randomUUID(), selfInput()));
        assertEquals("SELF_RETURN_PENDING", pending.getReason());
        var ext = assertThrows(ResponseStatusException.class, () -> changes.quote(driver, id,
                new OrderChanges.QuoteInput(OrderChanges.Kind.EXTEND,
                        new OrderChanges.Target(null, endAt.plusHours(1), null, null, null))));
        assertEquals("SELF_RETURN_PENDING", ext.getReason());
        // 退回补件：订单保持 RENTING，可重新提交。
        var rejected = self.decide(admin, id, sub.id(), UUID.randomUUID(),
                new SelfHandoverService.Review("REJECT", "照片不清晰", false));
        assertEquals("REJECTED", rejected.status());
        assertEquals(RENTING, orders.detail(id, driver, false).status());
        var resub = self.selfReturn(driver, id, UUID.randomUUID(), selfInput());
        assertEquals("PENDING_REVIEW", resub.status());

        // 复核通过：以提交时刻生成唯一归还凭证，按提交时刻计费。
        var approved = self.decide(admin, id, resub.id(), UUID.randomUUID(),
                new SelfHandoverService.Review("APPROVE", null, false));
        assertEquals("APPROVED", approved.status());
        assertNotNull(approved.handoverId());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM handover WHERE order_id=? AND kind='IN'", Integer.class, id));
        assertEquals("40%", db.queryForObject("SELECT energy_level FROM handover WHERE order_id=? AND kind='IN'", String.class, id));
        Timestamp occurred = db.queryForObject("SELECT occurred_at FROM handover WHERE order_id=? AND kind='IN'", Timestamp.class, id);
        assertEquals(approved.submittedAt(), occurred.toInstant());
        assertFalse(occurred.toInstant().isBefore(before));
        assertEquals(RETURNED, orders.detail(id, driver, false).status());
        // 重复复核不再生成凭证。
        var again = assertThrows(ResponseStatusException.class, () -> self.decide(admin, id, resub.id(), UUID.randomUUID(),
                new SelfHandoverService.Review("APPROVE", null, false)));
        assertEquals(409, again.getStatusCode().value());
        // 提前归还（提交时刻早于约定归还）不产生超时补收；已付租金 120 结清后解押。
        assertEquals("0.00", orders.detail(id, driver, false).overdueAmount());
        assertEquals(SETTLED, settlements.settle(admin, id, UUID.randomUUID()).status());
        assertEquals("RELEASED", payments.ledger(driver, id).depositStatus());
    }

    @Test
    void twoAdminsReviewingTheSameSelfReturnOnlyCreateOneHandover() throws Exception {
        long id = approvedPaidOrder();
        self.selfCheckout(driver, id, UUID.randomUUID(),
                new SelfHandoverService.Input(100, "65%", "车况正常", "A1-02", List.of(String.valueOf(fileId))));
        var sub = self.selfReturn(driver, id, UUID.randomUUID(), selfInput());
        assertEquals("PENDING_REVIEW", sub.status());
        var secondAdmin = account("ADMIN", "reviewer");

        // 两个不同的管理员用不同的幂等键同时复核同一份申请，不能用幂等回放掩盖竞争。
        var gate = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var tasks = List.of(admin, secondAdmin).stream().map(reviewer -> pool.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                try {
                    var approved = self.decide(reviewer, id, sub.id(), UUID.randomUUID(),
                            new SelfHandoverService.Review("APPROVE", null, false));
                    return "OK:" + approved.status();
                } catch (ResponseStatusException failure) {
                    return failure.getStatusCode().value() + ":" + failure.getReason();
                }
            })).toList();
            var outcomes = new java.util.ArrayList<String>();
            for (var task : tasks) outcomes.add(task.get(30, TimeUnit.SECONDS));
            assertEquals(Set.of("OK:APPROVED", "409:INVALID_STATE"), Set.copyOf(outcomes));
        } finally {
            pool.shutdownNow();
        }

        // 竞争只产生一套正式凭证；审批事件、用户通知和最终账单也只写一次。
        assertEquals(RETURNED, orders.detail(id, driver, false).status());
        assertEquals("APPROVED", db.queryForObject(
                "SELECT status FROM self_handover WHERE id=?", String.class, sub.id()));
        assertEquals(1, db.queryForObject(
                "SELECT COUNT(*) FROM handover WHERE order_id=? AND kind='IN'", Integer.class, id));
        assertEquals(1, db.queryForObject(
                "SELECT COUNT(*) FROM handover WHERE order_id=? AND kind='OUT'", Integer.class, id));
        assertEquals(1, db.queryForObject(
                "SELECT COUNT(*) FROM order_event WHERE order_id=? AND action='SELF_RETURN_APPROVE'", Integer.class, id));
        assertEquals(1, db.queryForObject("""
                SELECT COUNT(*) FROM notification n JOIN order_event e ON e.id=n.event_id
                WHERE e.order_id=? AND e.action='SELF_RETURN_APPROVE' AND n.recipient_id=?
                """, Integer.class, id, driver.id()));
        assertEquals(1, db.queryForObject("""
                SELECT COUNT(*) FROM rental_order
                WHERE id=? AND status='RETURNED' AND bill_no IS NOT NULL AND bill_frozen_at IS NOT NULL
                """, Integer.class, id));
        assertEquals(0, db.queryForObject(
                "SELECT COUNT(*) FROM vehicle_transfer WHERE vehicle_id=?", Integer.class, car));
        assertEquals(1L, db.queryForObject(
                "SELECT current_store_id FROM vehicle WHERE id=?", Long.class, car));
        assertEquals(0, db.queryForObject(
                "SELECT COUNT(*) FROM settlement WHERE order_id=?", Integer.class, id));
    }

    @Test
    void gapsClosedPrepDeductionLegacySelfPdfAndSimulatedFailure() {
        // 模拟解锁失败：不出车、不落任何记录。
        long failId = approvedPaidOrder();
        var unlockFailed = assertThrows(ResponseStatusException.class, () -> self.selfCheckout(driver, failId, UUID.randomUUID(),
                new SelfHandoverService.Input(100, "65%", "正常", "A1", List.of(String.valueOf(fileId)), true)));
        assertEquals("UNLOCK_FAILED", unlockFailed.getReason());
        assertEquals(APPROVED, orders.detail(failId, driver, false).status());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM handover WHERE order_id=?", Integer.class, failId));
        orders.cancel(failId, driver, false, UUID.randomUUID(), new OrderData.Cancellation("释放测试车辆"));

        // 自助取还→复核通过→归还后整备未完成不可租，租后事项未处理不得结算，扣款从押金扣减。
        long id = approvedPaidOrder();
        self.selfCheckout(driver, id, UUID.randomUUID(), new SelfHandoverService.Input(100, "65%", "正常", "A1", List.of(String.valueOf(fileId))));
        var sub = self.selfReturn(driver, id, UUID.randomUUID(), selfInput());
        self.decide(admin, id, sub.id(), UUID.randomUUID(), new SelfHandoverService.Review("APPROVE", null, false));
        assertEquals(RETURNED, orders.detail(id, driver, false).status());
        Instant now = Instant.now();
        assertTrue(availability.blockedAt(List.of(car), now, now.plusSeconds(3600), 1L).contains(car), "整备未完成应阻止新预订");
        db.update("UPDATE handover SET accepted_at=? WHERE order_id=? AND kind='IN'", Timestamp.from(now.minusSeconds(3600)), id);
        assertFalse(availability.blockedAt(List.of(car), now, now.plusSeconds(3600), 1L).contains(car), "整备完成后恢复可租");

        Long inHandover = db.queryForObject("SELECT id FROM handover WHERE order_id=? AND kind='IN'", Long.class, id);
        var opened = documents.openCase(admin, id, new OrderDocuments.AfterRentalInput("DAMAGE",
                new java.math.BigDecimal("200.00"), "右前门划痕", fileId, inHandover, null));
        var pendingCase = assertThrows(ResponseStatusException.class, () -> settlements.settle(admin, id, UUID.randomUUID()));
        assertEquals("AFTER_RENTAL_PENDING", pendingCase.getReason());
        assertThrows(ResponseStatusException.class, () -> documents.decideCase(admin, id, opened.data().id(),
                new OrderDocuments.Decision("DEDUCT", "用户未确认")));
        documents.respond(driver, id, opened.data().id(), new OrderDocuments.Decision("CONFIRM", null));
        documents.decideCase(admin, id, opened.data().id(), new OrderDocuments.Decision("DEDUCT", "定损扣款 200"));
        assertEquals("200.00", db.queryForObject("SELECT amount FROM payment_entry WHERE order_id=? AND kind='DEDUCT'", java.math.BigDecimal.class, id).toPlainString());
        assertEquals("VEHICLE", db.queryForObject("SELECT deposit_type FROM payment_entry WHERE order_id=? AND kind='DEDUCT'", String.class, id));
        assertEquals("2300.00", payments.ledger(driver, id).depositAmount());
        assertEquals(SETTLED, settlements.settle(admin, id, UUID.randomUUID()).status());
        var released = payments.ledger(driver, id);
        assertEquals("RELEASED", released.depositStatus());
        assertEquals("0.00", released.depositAmount());
        assertEquals("1800.00", db.queryForObject("SELECT amount FROM payment_entry WHERE order_id=? AND kind='RELEASE' AND deposit_type='VEHICLE'", java.math.BigDecimal.class, id).toPlainString());
        assertEquals("500.00", db.queryForObject("SELECT amount FROM payment_entry WHERE order_id=? AND kind='RELEASE' AND deposit_type='TRAFFIC'", java.math.BigDecimal.class, id).toPlainString());

        // D4 PDF 文件与账单下载端口。
        ResponseEntity<byte[]> contractPdf = documents.contractPdf(driver, id, null);
        assertEquals("%PDF", new String(contractPdf.getBody(), 0, 4, java.nio.charset.StandardCharsets.US_ASCII));
        ResponseEntity<byte[]> billPdf = documents.billPdf(driver, id);
        assertEquals("%PDF", new String(billPdf.getBody(), 0, 4, java.nio.charset.StandardCharsets.US_ASCII));

        // 旧自然日订单同样可以自助取还。
        LocalDate today = LocalDate.now(ZONE);
        var dq = orders.quote(new OrderData.Dates(carId, today, today.plusDays(1)));
        long legacy = Long.parseLong(orders.book(driver, UUID.randomUUID(),
                new OrderData.Booking(carId, today, today.plusDays(1), dq.quoteFingerprint())).id());
        orders.decide(legacy, admin, UUID.randomUUID(), new OrderData.Review(OrderData.Decision.APPROVE, null));
        assertEquals("PAYMENT_REQUIRED", assertThrows(ResponseStatusException.class, () ->
                self.selfCheckout(driver, legacy, UUID.randomUUID(), selfInput())).getReason());
        db.update("UPDATE rental_order SET legacy_cashier=TRUE WHERE id=?", legacy);
        self.selfCheckout(driver, legacy, UUID.randomUUID(), new SelfHandoverService.Input(120, "70%", "正常", "A2", List.of(String.valueOf(fileId))));
        assertEquals(RENTING, orders.detail(legacy, driver, false).status());
        var lsub = self.selfReturn(driver, legacy, UUID.randomUUID(), new SelfHandoverService.Input(200, "60%", "正常", "A2", List.of(String.valueOf(fileId))));
        assertEquals("PENDING_REVIEW", lsub.status());
        self.decide(admin, legacy, lsub.id(), UUID.randomUUID(), new SelfHandoverService.Review("APPROVE", null, false));
        assertEquals(RETURNED, orders.detail(legacy, driver, false).status());
    }
    @Test
    void contractVersionsInvoiceAndAfterRentalCasesWorkForSettledOrder() {
        long id = settledTimedOrder();
        // D4 合同：当前与初始版本都可生成，包含费用分项与历史变更表。
        ResponseEntity<String> contract = documents.contract(driver, id, null);
        assertTrue(contract.getBody() != null && contract.getBody().contains("模拟租赁单"));
        assertTrue(contract.getBody().contains(orders.detail(id, driver, false).orderNo()));
        ResponseEntity<String> first = documents.contract(driver, id, 1);
        assertEquals(200, first.getStatusCode().value());

        // D4 发票：结算后可申请，门店/总部可开具。
        var invoice = documents.applyInvoice(driver, id, new OrderDocuments.InvoiceInput("演示科技有限公司", "TAX-DEMO-001"));
        assertEquals("PENDING", invoice.data().status());
        assertEquals("120.00", invoice.data().amount());
        var issued = documents.decideInvoice(admin, id, invoice.data().id(),
                new OrderDocuments.Decision("ISSUE", null));
        assertEquals("ISSUED", issued.data().status());
        assertEquals(1, documents.invoices(driver, id).data().size());
        var duplicateInvoice = assertThrows(ResponseStatusException.class,
                () -> documents.applyInvoice(driver, id,
                        new OrderDocuments.InvoiceInput("重复申请", "TAX-DEMO-002")));
        assertEquals("INVOICE_ALREADY_REQUESTED", duplicateInvoice.getReason());

        // D5 租后事项：登记车损（带交接凭证与照片证据），用户可见，门店确认模拟扣款。
        Long inHandover = db.queryForObject("SELECT id FROM handover WHERE order_id=? AND kind='IN'", Long.class, id);
        var opened = documents.openCase(admin, id, new OrderDocuments.AfterRentalInput("DAMAGE",
                new java.math.BigDecimal("200.00"), "右前门划痕，依交接照片核定", fileId, inHandover, null));
        assertEquals("OPEN", opened.data().status());
        assertEquals("200.00", opened.data().amount());
        assertEquals(fileId, opened.data().evidenceFileId());
        assertEquals(inHandover, opened.data().handoverId());
        assertEquals(1, documents.afterRentals(driver, id).data().size());
        documents.respond(driver, id, opened.data().id(), new OrderDocuments.Decision("DISPUTE", "申请总部核实"));
        var deducted = documents.decideCase(admin, id, opened.data().id(),
                new OrderDocuments.Decision("DEDUCT", "按模拟定损扣款 200 元"));
        assertEquals("DUE", deducted.data().status());
        assertEquals("200.00", deducted.data().outstanding());
        // 租后赔偿补款必须走模拟收银台二维码会话，旧的一键支付入口被拒绝。
        var oneClick = assertThrows(ResponseStatusException.class, () ->
                documents.respond(driver, id, opened.data().id(), new OrderDocuments.Decision("PAY", null)));
        assertEquals("PAY_VIA_CASHIER", oneClick.getReason());
        var session = payments.createSession(driver, id,
                new com.driveflow.modules.settlement.PaymentData.SessionInput("CASE", "WECHAT", null, null,
                        opened.data().id()));
        assertEquals("CASE", session.kind());
        assertEquals("200.00", session.amount());
        var missingSession = assertThrows(ResponseStatusException.class, () -> payments.pay(driver, id,
                new Pay("CASE", false, null, null, "WECHAT", null, opened.data().id())));
        assertEquals("PAYMENT_SESSION_INVALID", missingSession.getReason());
        for (int i=0; i<2; i++)
            payments.pay(driver, id, new Pay("CASE", false, null, null, "WECHAT", session.id(), opened.data().id()));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM payment_entry WHERE order_id=? AND kind='CASE_PAY'", Integer.class, id));
        assertEquals("WECHAT", db.queryForObject(
                "SELECT channel FROM payment_entry WHERE order_id=? AND kind='CASE_PAY'", String.class, id));
        assertEquals("PAID", db.queryForObject("SELECT status FROM payment_session WHERE id=?", String.class, session.id()));
        assertEquals("PAID", db.queryForObject("SELECT status FROM after_rental_case WHERE id=?", String.class, opened.data().id()));
        assertNotNull(deducted.data().reviewerId());
        assertTrue(documents.adminCases(admin, "PAID").data().stream()
                .anyMatch(item -> item.id() == opened.data().id()));

        // 无异常违章可豁免，保留记录与经办人。
        var violation = documents.openCase(admin, id, new OrderDocuments.AfterRentalInput("VIOLATION",
                new java.math.BigDecimal("0.00"), "模拟查询无违章", null, null, null));
        var waived = documents.decideCase(admin, id, violation.data().id(),
                new OrderDocuments.Decision("WAIVE", "无违章，押金按约解冻"));
        assertEquals("WAIVED", waived.data().status());
    }

    @Test
    void damageCannotExceedRemainingDeposit() {
        long id = approvedPaidOrder();
        self.selfCheckout(driver, id, UUID.randomUUID(), selfInput());
        var sub = self.selfReturn(driver, id, UUID.randomUUID(), selfInput());
        self.decide(admin, id, sub.id(), UUID.randomUUID(), new SelfHandoverService.Review("APPROVE", null, false));
        for (int i=0; i<2; i++) {
            var item = documents.openCase(admin, id, new OrderDocuments.AfterRentalInput("DAMAGE",
                    new java.math.BigDecimal("1500.00"), "车损" + i, fileId, null, null)).data();
            documents.respond(driver, id, item.id(), new OrderDocuments.Decision("CONFIRM", null));
            var result = documents.decideCase(admin, id, item.id(), new OrderDocuments.Decision("DEDUCT", null)).data();
            assertEquals(i == 0 ? "0.00" : "1000.00", result.outstanding());
            if (i == 1) {
                assertThrows(ResponseStatusException.class, () -> settlements.settle(admin, id, UUID.randomUUID()));
                var session = payments.createSession(driver, id,
                        new com.driveflow.modules.settlement.PaymentData.SessionInput("CASE", "ALIPAY", null, null,
                                item.id()));
                payments.pay(driver, id, new Pay("CASE", false, null, null, "ALIPAY", session.id(), item.id()));
            }
        }
        assertEquals("DEDUCTED", payments.ledger(driver, id).deposits().get(0).status());
        assertEquals("500.00", payments.ledger(driver, id).depositAmount());
        assertEquals(SETTLED, settlements.settle(admin, id, UUID.randomUUID()).status());
    }

    @Test
    void manualReviewUsesSubmissionTimeAndUnresolvedAccidentBlocksSettlement() {
        long id = approvedPaidOrder();
        self.selfCheckout(driver, id, UUID.randomUUID(), selfInput());
        db.update("INSERT INTO service_request(order_id,store_id,requester_id,type,location_note,description,status) VALUES (?,1,?,'ACCIDENT','现场','待定责','ACCEPTED')", id, driver.id());
        self.selfReturn(driver, id, UUID.randomUUID(), selfInput());
        assertTrue(orders.detail(id, driver, false).selfReturnPending());
        assertEquals("SELF_RETURN_PENDING", assertThrows(ResponseStatusException.class,
                () -> changes.swapCandidates(admin, id)).getReason());
        db.update("UPDATE self_handover SET submitted_at=NOW(3)-INTERVAL 3 HOUR WHERE order_id=? AND kind='RETURN'", id);
        db.update("UPDATE rental_order SET start_at=NOW(3)-INTERVAL 6 HOUR,end_at=NOW(3)-INTERVAL 2 HOUR WHERE id=?", id);
        var returned = handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(300, "人工核验", List.of()));
        assertEquals("0.00", returned.overdueAmount());
        assertEquals("INCIDENT_PENDING", assertThrows(ResponseStatusException.class,
                () -> settlements.settle(admin, id, UUID.randomUUID())).getReason());
        db.update("UPDATE service_request SET status='CLOSED' WHERE order_id=?", id);
        assertEquals(SETTLED, settlements.settle(admin, id, UUID.randomUUID()).status());
    }

    @Test
    void repairNotifiesNextDriverAndStopsFurtherPayment() {
        long id = approvedPaidOrder();
        var from = startAt.plusDays(5);
        var to = endAt.plusDays(5);
        var quote = orders.quote(new OrderData.Dates(carId, from, to));
        long next = Long.parseLong(orders.book(driver, UUID.randomUUID(),
                new OrderData.Booking(carId, from, to, quote.quoteFingerprint(), 1L, 1L, null)).id());
        orders.decide(next, admin, UUID.randomUUID(), new OrderData.Review(OrderData.Decision.APPROVE, null));
        self.selfCheckout(driver, id, UUID.randomUUID(), selfInput());
        handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(300, "送修", List.of(), true));
        assertTrue(orders.detail(next, driver, false).vehicleInRepair());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM notification n JOIN order_event e ON e.id=n.event_id WHERE e.order_id=? AND e.action='VEHICLE_REPAIR' AND n.recipient_id=?", Integer.class, next, driver.id()));
        assertEquals("VEHICLE_UNAVAILABLE", assertThrows(ResponseStatusException.class,
                () -> payments.pay(driver, next, new Pay("INITIAL", false))).getReason());
    }
}
