package com.driveflow.modules.order;

import com.driveflow.modules.order.OrderData.*;
import com.driveflow.modules.order.OrderChanges.*;
import com.driveflow.modules.settlement.PaymentData.Pay;
import com.driveflow.modules.settlement.PaymentService;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.file.FileStorageService;
import com.driveflow.modules.user.license.DriverLicenseData.Eligibility;
import com.driveflow.modules.user.license.DriverLicenseService;
import com.driveflow.modules.workflow.ReservationWorkflow.Scope;
import org.flowable.engine.HistoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.driveflow.modules.order.OrderStatus.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doReturn;

/** T17/A3–A5：取车前改单、在租续租（含预约释放确认）、故障换车（提议→确认）与交车前置条件。 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {"DB_NAME=driveflow_test", "driveflow.demo-enabled=false",
        "driveflow.file-storage-dir=target/swap-test-files"})
class OrderChangeIntegrationTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Autowired JdbcTemplate db;
    @Autowired OrderService orders;
    @Autowired OrderChanges changes;
    @Autowired PaymentService payments;
    @Autowired FileStorageService files;
    @MockitoSpyBean DriverLicenseService licenses;
    @Autowired TaskService tasks;
    @Autowired RuntimeService runtime;
    @Autowired HistoryService history;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;

    final String tag = UUID.randomUUID().toString().substring(0, 12);
    UserView admin, driver, other;
    long car;
    String carId;
    LocalDate day;
    OffsetDateTime startAt, endAt;

    private UserView account(String role, String suffix) {
        String name = tag + suffix;
        db.update("INSERT INTO user_account(username,password_hash,nickname,role,status) VALUES (?,'!',?,?,'ACTIVE')",
                name, name, role);
        return new UserView(db.queryForObject("SELECT id FROM user_account WHERE username=?", String.class, name),
                name, name, role, "ACTIVE");
    }

    private long vehicle(String plate, String model, String price) {
        db.update("""
                INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status)
                VALUES (?,'demo',?,'SUV',5,?,'LISTED')
                """, plate, model, new java.math.BigDecimal(price));
        return db.queryForObject("SELECT id FROM vehicle WHERE plate_no=?", Long.class, plate);
    }

    @BeforeEach
    void setup() {
        assertEquals("driveflow_test", db.queryForObject("SELECT DATABASE()", String.class));
        admin = account("ADMIN", "admin");
        driver = account("USER", "driver");
        other = account("USER", "other");
        car = vehicle(tag, "S7", "300");
        carId = String.valueOf(car);
        db.update("""
                INSERT INTO pricing_version(version_no,weekend_rate,tiers,publisher_id,
                  hour_rate,overdue_hour_rate,grace_minutes,prep_minutes,prep_fee)
                SELECT COALESCE(MAX(version_no),0)+1,1.2,'[{"minDays":3,"rate":0.95}]',?,20,20,30,30,20
                  FROM pricing_version
                """, admin.id());
        day = ZonedDateTime.now(ZONE).toLocalDate().plusDays(2);
        startAt = at(day, 10, 0);
        endAt = at(day, 15, 0);
        org.mockito.Mockito.doReturn(new Eligibility("ELIGIBLE", true, false, "C1", day.plusYears(1)))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
    }

    private OffsetDateTime at(LocalDate date, int hour, int minute) {
        return date.atTime(hour, minute).atZone(ZONE).toOffsetDateTime();
    }

    private Long spareId;
    private long spare() { return spareId == null ? -1L : spareId; }

    @AfterEach
    void cleanup() throws java.io.IOException {
        if (admin == null) return;
        var ids = db.queryForList("SELECT process_id FROM rental_order WHERE vehicle_id IN (?,?)", String.class, car,
                spare());
        for (String id : ids) {
            if (id != null) {
                if (runtime.createProcessInstanceQuery().processInstanceId(id).count() > 0)
                    runtime.deleteProcessInstance(id, "test cleanup");
                history.deleteHistoricProcessInstance(id);
            }
        }
        db.update("DELETE hp FROM handover_photo hp JOIN handover h ON h.id=hp.handover_id JOIN rental_order o ON o.id=h.order_id WHERE o.vehicle_id IN (?,?)", car, spare());
        db.update("DELETE h FROM handover h JOIN rental_order o ON o.id=h.order_id WHERE o.vehicle_id IN (?,?)", car, spare());
        db.update("DELETE FROM order_change WHERE order_id IN (SELECT id FROM rental_order WHERE vehicle_id IN (?,?))", car, spare());
        for (String key : db.queryForList("SELECT storage_key FROM file_asset WHERE uploader_id=?", String.class, admin.id())) {
            Files.deleteIfExists(Path.of("target/swap-test-files", key));
        }
        db.update("DELETE FROM admin_audit WHERE actor_id=?", admin.id());
        db.update("DELETE FROM file_asset WHERE uploader_id=?", admin.id());
        db.update("DELETE FROM return_appointment WHERE order_id IN (SELECT id FROM rental_order WHERE vehicle_id IN (?,?))", car, spare());
        db.update("UPDATE payment_entry p JOIN rental_order o ON o.id=p.order_id SET p.source_entry_id=NULL WHERE o.vehicle_id IN (?,?)", car, spare());
        db.update("DELETE p FROM payment_entry p JOIN rental_order o ON o.id=p.order_id WHERE o.vehicle_id IN (?,?)", car, spare());
        db.update("DELETE n FROM notification n JOIN order_event e ON n.event_id=e.id JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id IN (?,?)", car, spare());
        db.update("DELETE e FROM order_event e JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id IN (?,?)", car, spare());
        db.update("DELETE FROM rental_order WHERE vehicle_id IN (?,?)", car, spare());
        db.update("DELETE FROM vehicle_status_history WHERE vehicle_id IN (?,?)", car, spare());
        db.update("DELETE FROM vehicle WHERE id IN (?,?)", car, spare());
        db.update("DELETE FROM pricing_version WHERE publisher_id=?", admin.id());
        db.update("DELETE k FROM idempotency_record k JOIN user_account u ON k.actor_id=u.id WHERE u.username LIKE ?", tag + "%");
        db.update("DELETE FROM user_account WHERE username LIKE ?", tag + "%");
    }

    private Order bookTimed(UserView who, OffsetDateTime from, OffsetDateTime to) {
        doReturn(new Eligibility("ELIGIBLE", true, false, "C1", to.toLocalDate()))
                .when(licenses).eligibility(Long.parseLong(who.id()), to.toLocalDate(), requiredClassForCar());
        var quote = orders.quote(new Dates(carId, from, to));
        return orders.book(who, UUID.randomUUID(), new Booking(carId, from, to, quote.quoteFingerprint(), 1L, 1L, null));
    }

    private void approve(long id) {
        orders.decide(id, admin, UUID.randomUUID(), new OrderData.Review(Decision.APPROVE, null));
    }

    private String reasonOf(ResponseStatusException e) { return e.getReason(); }

    private String requiredClassForCar() {
        String gearbox = db.queryForObject("SELECT gearbox FROM vehicle WHERE id=?", String.class, car);
        return DriverLicenseService.requiredClass(gearbox);
    }

    private void allowRenewal(LocalDate through) {
        doReturn(new Eligibility("ELIGIBLE", true, false, "C1", through))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.eq(through), org.mockito.ArgumentMatchers.eq(requiredClassForCar()));
    }

    @Test
    void modifyBeforePickupSwitchesItineraryAndKeepsOnePending() {
        long id = Long.parseLong(bookTimed(driver, startAt, endAt).id());
        approve(id);
        var newStart = at(day.plusDays(1), 10, 0);
        var newEnd = at(day.plusDays(1), 15, 0);
        var target = new Target(newStart, newEnd, 1L, null, null);
        var qv = changes.quote(driver, id, new QuoteInput(Kind.MODIFY, target));
        assertEquals("120.00", qv.originalPayable());
        assertEquals("120.00", qv.proposedPayable());
        assertEquals("0.00", qv.delta());
        var view = changes.submit(driver, id, UUID.randomUUID(),
                new SubmitInput(Kind.MODIFY, target, 1, qv.proposedQuote().quoteFingerprint(), false));
        assertEquals("PENDING", view.status());
        assertEquals("MODIFY", view.kind());

        // 每单只允许一笔待处理申请。
        var pending = assertThrows(ResponseStatusException.class, () -> changes.submit(driver, id, UUID.randomUUID(),
                new SubmitInput(Kind.MODIFY, target, 1, qv.proposedQuote().quoteFingerprint(), false)));
        assertEquals(409, pending.getStatusCode().value());
        assertEquals("CHANGE_PENDING", pending.getReason());

        var done = changes.decide(admin, id, view.id(), UUID.randomUUID(), new OrderChanges.Review(Decision.APPROVE, null));
        assertEquals("APPROVED", done.status());
        var detail = orders.detail(id, driver, false);
        assertEquals(newStart.toInstant(), detail.startAt().toInstant());
        assertEquals(newEnd.toInstant(), detail.endAt().toInstant());
        assertEquals(2, detail.orderVersion());
        assertEquals(APPROVED, detail.status());
        assertEquals("120.00", detail.total());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM order_event WHERE order_id=? AND action='CHANGE'", Integer.class, id));
    }

    @Test
    void quoteDeadlineAppliesToSubmissionApprovalAndPendingTasks() {
        long id = Long.parseLong(bookTimed(driver, startAt, endAt).id());
        approve(id);
        var target = new Target(startAt.plusDays(1), endAt.plusDays(1), 1L, null, null);
        var input = new QuoteInput(Kind.MODIFY, target);
        Instant before = Instant.now();
        var first = changes.quote(driver, id, input);
        String firstToken = first.proposedQuote().quoteFingerprint();
        assertTrue(first.validUntil().isAfter(before.plusSeconds(899)));
        assertFalse(first.validUntil().isAfter(Instant.now().plusSeconds(900)));
        db.update("UPDATE order_change_quote SET valid_until=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE token=?", firstToken);
        var expiredSubmit = assertThrows(ResponseStatusException.class, () ->
                changes.submit(driver, id, UUID.randomUUID(), new SubmitInput(Kind.MODIFY, target, 1, firstToken, false)));
        assertEquals("CHANGE_QUOTE_EXPIRED", expiredSubmit.getReason());
        assertTrue(changes.list(driver, id).isEmpty());

        var second = changes.quote(driver, id, input);
        var pending = changes.submit(driver, id, UUID.randomUUID(),
                new SubmitInput(Kind.MODIFY, target, 1, second.proposedQuote().quoteFingerprint(), false));
        assertEquals(second.validUntil(), pending.validUntil());
        var pickupAdmin = new UserView(admin.id(), admin.username(), admin.nickname(), null, "ADMIN", "ACTIVE", 1L);
        var otherStoreAdmin = new UserView(admin.id(), admin.username(), admin.nickname(), null, "ADMIN", "ACTIVE", 2L);
        assertTrue(changes.tasks(pickupAdmin, Kind.MODIFY, Scope.PENDING, 1, 100).items().stream()
                .anyMatch(task -> task.taskId().equals(Long.toString(pending.id()))));
        assertFalse(changes.tasks(otherStoreAdmin, Kind.MODIFY, Scope.PENDING, 1, 100).items().stream()
                .anyMatch(task -> task.orderId().equals(Long.toString(id))));
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> changes.tasks(driver, Kind.MODIFY, Scope.PENDING, 1, 10)).getStatusCode().value());

        db.update("UPDATE order_change SET quote_valid_until=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE id=?", pending.id());
        assertEquals("CHANGE_QUOTE_EXPIRED", assertThrows(ResponseStatusException.class, () ->
                changes.decide(admin, id, pending.id(), UUID.randomUUID(), new OrderChanges.Review(Decision.APPROVE, null))).getReason());
        assertEquals(startAt, orders.detail(id, driver, false).startAt());
        assertFalse(changes.tasks(admin, Kind.MODIFY, Scope.PENDING, 1, 100).items().stream()
                .anyMatch(task -> task.orderId().equals(Long.toString(id))));
        assertTrue(changes.tasks(admin, Kind.MODIFY, Scope.DONE, 1, 100).items().stream()
                .anyMatch(task -> task.taskId().equals(Long.toString(pending.id())) && task.status().equals("EXPIRED")));
        var third = changes.quote(driver, id, input);
        var resubmitted = changes.submit(driver, id, UUID.randomUUID(),
                new SubmitInput(Kind.MODIFY, target, 1, third.proposedQuote().quoteFingerprint(), false));
        assertEquals("APPROVED", changes.decide(admin, id, resubmitted.id(), UUID.randomUUID(),
                new OrderChanges.Review(Decision.APPROVE, null)).status());
        assertEquals(target.startAt(), orders.detail(id, driver, false).startAt());
    }

    @Test
    void changeConflictingWithLaterOrderIsRejectedAndOriginalStaysUsable() {
        long id = Long.parseLong(bookTimed(driver, startAt, endAt).id());
        approve(id);
        var target = new Target(at(day.plusDays(2), 10, 0), at(day.plusDays(2), 15, 0), 1L, null, null);
        var qv = changes.quote(driver, id, new QuoteInput(Kind.MODIFY, target));
        var pending = changes.submit(driver, id, UUID.randomUUID(),
                new SubmitInput(Kind.MODIFY, target, 1, qv.proposedQuote().quoteFingerprint(), false));
        // 提交不预占新增时段：另一用户抢下目标时段成功。
        var rival = bookTimed(other, target.startAt(), target.endAt());
        assertEquals(PENDING, rival.status());
        // 审批时复查库存失败：保留原单与原占用。
        var conflict = assertThrows(ResponseStatusException.class,
                () -> changes.decide(admin, id, pending.id(), UUID.randomUUID(), new OrderChanges.Review(Decision.APPROVE, null)));
        assertEquals(409, conflict.getStatusCode().value());
        assertEquals("VEHICLE_UNAVAILABLE", reasonOf(conflict));
        var untouched = orders.detail(id, driver, false);
        assertEquals(startAt.toInstant(), untouched.startAt().toInstant());
        assertEquals(1, untouched.orderVersion());
        // 拒绝后原单继续有效。
        var rejected = changes.decide(admin, id, pending.id(), UUID.randomUUID(),
                new OrderChanges.Review(Decision.REJECT, "目标时段已被预约"));
        assertEquals("REJECTED", rejected.status());
        assertEquals("目标时段已被预约", rejected.reason());
        assertEquals(startAt.toInstant(), orders.detail(id, driver, false).startAt().toInstant());
        assertEquals(APPROVED, orders.detail(id, driver, false).status());
    }

    @Test
    void extendChargesOnlyNewSegmentAndReleasesConfirmedAppointment() {
        long id = Long.parseLong(bookTimed(driver, startAt, endAt).id());
        approve(id);
        payments.pay(driver, id, new Pay("INITIAL", false));
        db.update("UPDATE rental_order SET status='RENTING' WHERE id=?", id);
        db.update("""
                INSERT INTO return_appointment(order_id,store_id,appointment_date,start_hour,abnormal,note,fee,status)
                VALUES (?,1,?,16,0,'',0,'APPROVED')
                """, id, day);
        doReturn(new Eligibility("LICENSE_EXPIRED", false, false, "C1", day.minusDays(1)))
                .when(licenses).eligibility(Long.parseLong(driver.id()), day, requiredClassForCar());
        var newEnd = at(day, 17, 30);
        var target = new Target(null, newEnd, null, null, null);
        doReturn(new Eligibility("LICENSE_REQUIRED", false, false, null, null))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.eq(day), org.mockito.ArgumentMatchers.eq(requiredClassForCar()));
        assertEquals("RENEWAL_LICENSE_REQUIRED", assertThrows(ResponseStatusException.class,
                () -> changes.quote(driver, id, new QuoteInput(Kind.EXTEND, target))).getReason());
        allowRenewal(day);
        var qv = changes.quote(driver, id, new QuoteInput(Kind.EXTEND, target));
        // 15:00 → 17:30 为 2.5 小时，向上计 3 小时 × 20 = 60，不重复收整备费。
        assertEquals("60.00", qv.delta());
        assertEquals("180.00", qv.proposedPayable());
        assertEquals(new java.math.BigDecimal("60.00"), qv.lines().stream()
                .map(line -> new java.math.BigDecimal(line.delta())).reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add));
        assertEquals(1, qv.affectedAppointments().size());
        assertTrue(qv.releaseRequired());

        var noConfirm = assertThrows(ResponseStatusException.class, () -> changes.submit(driver, id, UUID.randomUUID(),
                new SubmitInput(Kind.EXTEND, target, 1, qv.proposedQuote().quoteFingerprint(), false)));
        assertEquals("RELEASE_CONFIRM_REQUIRED", noConfirm.getReason());
        var view = changes.submit(driver, id, UUID.randomUUID(),
                new SubmitInput(Kind.EXTEND, target, 1, qv.proposedQuote().quoteFingerprint(), true));
        assertTrue(changes.tasks(admin, Kind.EXTEND, Scope.PENDING, 1, 100).items().stream()
                .anyMatch(task -> task.taskId().equals(Long.toString(view.id()))));
        assertFalse(changes.tasks(admin, Kind.MODIFY, Scope.PENDING, 1, 100).items().stream()
                .anyMatch(task -> task.orderId().equals(Long.toString(id))));
        doReturn(new Eligibility("LICENSE_EXPIRED", false, false, "C1", day.minusDays(1)))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.eq(day), org.mockito.ArgumentMatchers.eq(requiredClassForCar()));
        assertEquals("RENEWAL_LICENSE_REQUIRED", assertThrows(ResponseStatusException.class,
                () -> changes.decide(admin, id, view.id(), UUID.randomUUID(), new OrderChanges.Review(Decision.APPROVE, null))).getReason());
        allowRenewal(day);
        db.update("UPDATE return_appointment SET status='CANCELLED' WHERE order_id=?", id);
        assertEquals("CHANGE_APPOINTMENTS_CHANGED", assertThrows(ResponseStatusException.class,
                () -> changes.decide(admin, id, view.id(), UUID.randomUUID(), new OrderChanges.Review(Decision.APPROVE, null))).getReason());
        db.update("UPDATE return_appointment SET status='APPROVED' WHERE order_id=?", id);
        assertEquals(endAt, orders.detail(id, driver, false).endAt());
        var beforeApproval = payments.ledger(driver, id);
        assertEquals("120.00", beforeApproval.netPaid());
        assertEquals("120.00", beforeApproval.payable());
        assertEquals("0.00", beforeApproval.due());
        assertEquals("APPROVED", db.queryForObject("SELECT status FROM return_appointment WHERE order_id=?", String.class, id));
        assertEquals("PENDING", changes.list(driver, id).get(0).status());
        var done = changes.decide(admin, id, view.id(), UUID.randomUUID(), new OrderChanges.Review(Decision.APPROVE, null));
        assertEquals("APPROVED", done.status());
        var detail = orders.detail(id, driver, false);
        assertEquals(newEnd.toInstant(), detail.endAt().toInstant());
        assertEquals("180.00", detail.total());
        assertEquals(2, detail.orderVersion());
        assertEquals("CANCELLED", db.queryForObject("SELECT status FROM return_appointment WHERE order_id=?", String.class, id));
        assertTrue(detail.quote().items().stream().filter(i -> i.code().equals("PREP_FEE")).count() == 1);
        // 续租通过后只更新应付，不自动补扣；用户可在收银台主动补款。
        var afterApproval = payments.ledger(driver, id);
        assertEquals("120.00", afterApproval.netPaid());
        assertEquals("180.00", afterApproval.payable());
        assertEquals("60.00", afterApproval.due());
        assertTrue(afterApproval.entries().stream().noneMatch(entry -> entry.kind().equals("SUPPLEMENT")));
        var paid = payments.pay(driver, id, new Pay("BALANCE", false));
        assertEquals("180.00", paid.netPaid());
        assertEquals("0.00", paid.due());
    }

    @Test
    void renewalAndNewOrderCompeteForTheSameVehicle() throws Exception {
        long id = Long.parseLong(bookTimed(driver, startAt, endAt).id());
        approve(id);
        payments.pay(driver, id, new Pay("INITIAL", false));
        db.update("UPDATE rental_order SET status='RENTING' WHERE id=?", id);
        allowRenewal(day);
        var target = new Target(null, at(day, 17, 30), null, null, null);
        var quote = changes.quote(driver, id, new QuoteInput(Kind.EXTEND, target));
        var pending = changes.submit(driver, id, UUID.randomUUID(),
                new SubmitInput(Kind.EXTEND, target, 1, quote.proposedQuote().quoteFingerprint(), false));
        var gate = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var extend = pool.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                try {
                    changes.decide(admin, id, pending.id(), UUID.randomUUID(), new OrderChanges.Review(Decision.APPROVE, null));
                    return true;
                } catch (ResponseStatusException failure) {
                    assertEquals("VEHICLE_UNAVAILABLE", failure.getReason());
                    return false;
                }
            });
            var book = pool.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                try {
                    bookTimed(other, endAt.plusMinutes(30), endAt.plusHours(1));
                    return true;
                } catch (ResponseStatusException failure) {
                    assertEquals("VEHICLE_UNAVAILABLE", failure.getReason());
                    return false;
                }
            });
            boolean extended = extend.get(20, TimeUnit.SECONDS);
            assertNotEquals(extended, book.get(20, TimeUnit.SECONDS));
            assertEquals(extended ? target.endAt() : endAt, orders.detail(id, driver, false).endAt());
            var ledger = payments.ledger(driver, id);
            assertEquals("120.00", ledger.netPaid());
            assertEquals(extended ? "180.00" : "120.00", ledger.payable());
            assertEquals(extended ? "60.00" : "0.00", ledger.due());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void swapProposedByStoreIsConfirmedByUserAndOldVehicleEntersMaintenance() {
        long id = Long.parseLong(bookTimed(driver, startAt, endAt).id());
        approve(id);
        long spare = vehicle(tag + "B", "S8", "450");
        spareId = spare;
        assertTrue(changes.swapCandidates(admin, id).stream().anyMatch(candidate -> candidate.id().equals(String.valueOf(spare))));
        assertFalse(changes.swapCandidates(admin, id).stream().anyMatch(candidate -> candidate.id().equals(carId)));
        byte[] png = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAANUlEQVR4nGPkyP7FgAoed7IyMDAwYRVFl4CLokggiyIk0EShEpiiDAwMjK+//McUxeIqOAAA6EsNAFH60G4AAAAASUVORK5CYII=");
        String original = Long.toString(files.upload(admin, "HANDOVER",
                new MockMultipartFile("file", "old.png", "image/png", png)).id());
        String replacement = Long.toString(files.upload(admin, "HANDOVER",
                new MockMultipartFile("file", "new.png", "image/png", png)).id());
        var evidence = new SwapEvidence(new SwapInspection(7050, "仪表故障", List.of(original)),
                new SwapInspection(250, "替代车外观正常", List.of(replacement)));
        var swap = new SwapInput(spare, "原车故障", evidence);
        assertEquals("SWAP_EVIDENCE_REQUIRED", assertThrows(ResponseStatusException.class, () ->
                changes.proposeSwap(admin, id, UUID.randomUUID(), new SwapInput(spare, "原车故障", null))).getReason());
        var rejected = changes.proposeSwap(admin, id, UUID.randomUUID(), swap);
        assertEquals("REJECTED", changes.closeSwap(driver, id, rejected.id(), UUID.randomUUID(),
                new SwapClosure("不接受该替代车"), false).status());
        var withdrawn = changes.proposeSwap(admin, id, UUID.randomUUID(), swap);
        assertEquals("CANCELLED", changes.closeSwap(admin, id, withdrawn.id(), UUID.randomUUID(),
                new SwapClosure("需重新检查"), true).status());
        var view = changes.proposeSwap(admin, id, UUID.randomUUID(), swap);
        assertEquals("PENDING", view.status());
        assertEquals("SWAP", view.kind());
        assertEquals("0.00", view.delta());
        assertNotNull(files.download(driver, Long.parseLong(original)));
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> files.download(other, Long.parseLong(original))).getStatusCode().value());
        var wrong = assertThrows(ResponseStatusException.class,
                () -> changes.confirmSwap(other, id, view.id(), UUID.randomUUID()));
        assertEquals(404, wrong.getStatusCode().value());
        db.update("UPDATE vehicle SET gearbox='MANUAL' WHERE id=?", spare);
        doReturn(new Eligibility("LICENSE_CLASS_MISMATCH", false, false, "C2", day.plusYears(1)))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("C1"));
        assertEquals("LICENSE_REQUIRED", reasonOf(assertThrows(ResponseStatusException.class,
                () -> changes.confirmSwap(driver, id, view.id(), UUID.randomUUID()))));
        assertEquals(carId, orders.detail(id, driver, false).vehicleId());
        db.update("UPDATE vehicle SET gearbox='AUTO' WHERE id=?", spare);
        var done = changes.confirmSwap(driver, id, view.id(), UUID.randomUUID());
        assertEquals("APPROVED", done.status());
        var detail = orders.detail(id, driver, false);
        assertEquals(String.valueOf(spare), detail.vehicleId());
        assertEquals("S8", detail.model());
        assertEquals(2, detail.orderVersion());
        assertEquals(APPROVED, detail.status());
        var receipt = detail.receipts().stream().filter(item -> item.kind().equals("SWAP")).findFirst().orElseThrow();
        assertEquals(250, receipt.mileageKm());
        assertEquals(List.of(original, replacement), receipt.photoIds());
        assertEquals(view.id(), receipt.swapChangeId());
        assertEquals("MAINTENANCE", db.queryForObject("SELECT status FROM vehicle WHERE id=?", String.class, car));

        // 测试车修复并次日回场，用第二次确认验证换车凭证按变更保存。
        db.update("UPDATE vehicle SET status='LISTED' WHERE id=?", car);
        var again = changes.proposeSwap(admin, id, UUID.randomUUID(), new SwapInput(car, "更换另一辆车",
                new SwapEvidence(evidence.replacement(), evidence.original())));
        changes.confirmSwap(driver, id, again.id(), UUID.randomUUID());
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM handover WHERE order_id=? AND kind='SWAP'", Integer.class, id));
    }

    @Test
    void changeAndSwapRecheckLicenseForTargetPeriodAndReplacementGearbox() {
        long id = Long.parseLong(bookTimed(driver, startAt, endAt).id());
        approve(id);
        var later = at(day.plusDays(1), 10, 0);
        var laterEnd = at(day.plusDays(1), 15, 0);
        doReturn(new Eligibility("LICENSE_NOT_YET_VALID", false, false, "C2", day.plusYears(1)))
                .when(licenses).eligibility(Long.parseLong(driver.id()), later.toLocalDate(),
                        laterEnd.toLocalDate(), requiredClassForCar());
        var change = assertThrows(ResponseStatusException.class, () -> changes.quote(driver, id,
                new QuoteInput(Kind.MODIFY, new Target(later, laterEnd, 1L, null, null))));
        assertEquals("LICENSE_REQUIRED", change.getReason());

        long spare = vehicle(tag + "M", "S8", "300");
        spareId = spare;
        db.update("UPDATE vehicle SET gearbox='MANUAL' WHERE id=?", spare);
        doReturn(new Eligibility("LICENSE_CLASS_MISMATCH", false, false, "C2", day.plusYears(1)))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.eq(Long.parseLong(driver.id())),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("C1"));
        var swap = assertThrows(ResponseStatusException.class, () -> changes.proposeSwap(admin, id,
                UUID.randomUUID(), new SwapInput(spare, "原车故障", null)));
        assertEquals("LICENSE_REQUIRED", swap.getReason());
    }

    @Test
    void timedCheckoutRequiresValidDrivingLicense() {
        long id = Long.parseLong(bookTimed(driver, startAt, endAt).id());
        approve(id);
        var now = java.time.Instant.now();
        db.update("UPDATE rental_order SET start_at=?,end_at=?,start_date=?,end_date=? WHERE id=?",
                java.sql.Timestamp.from(now.minusSeconds(1800)), java.sql.Timestamp.from(now.plusSeconds(7200)),
                java.time.LocalDate.now(ZONE), java.time.LocalDate.now(ZONE), id);
        doReturn(new Eligibility("LICENSE_REQUIRED", false, false, null, null))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        var blocked = assertThrows(ResponseStatusException.class, () -> tx.executeWithoutResult(s -> orders.fulfill(id, admin, RENTING, null, Map.of())));
        assertEquals(409, blocked.getStatusCode().value());
        assertEquals("LICENSE_REQUIRED", reasonOf(blocked));
        assertEquals(APPROVED, orders.detail(id, admin, true).status());
    }
}
