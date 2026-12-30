package com.driveflow.modules.handover;

import com.driveflow.modules.order.Availability;
import com.driveflow.modules.order.OrderData.Dates;
import com.driveflow.modules.order.ReturnAppointments;
import com.driveflow.modules.order.ReturnAppointments.Request;
import com.driveflow.modules.store.StoreController;
import java.math.BigDecimal;
import java.math.RoundingMode;
import com.driveflow.modules.order.OrderData.Booking;
import com.driveflow.modules.order.OrderData.Decision;
import com.driveflow.modules.order.OrderData.Review;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.settlement.PaymentService;
import com.driveflow.modules.settlement.PaymentData.Pay;
import com.driveflow.modules.settlement.SettlementService;
import com.driveflow.modules.statistics.StatisticsService;
import com.driveflow.modules.statistics.StatisticsService.StoreStat;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.file.FileStorageService;
import com.driveflow.modules.user.service.SessionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flowable.engine.HistoryService;
import org.flowable.engine.RuntimeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.driveflow.modules.order.OrderStatus.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doReturn;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * D 模块集成验收：出车 / 还车 / 结算（T07）、事件越权（T08）、经营统计（T09）。
 * 仅在提供隔离 MySQL（RUN_MYSQL_TESTS=true）时执行，未连库时跳过。
 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {
        "DB_NAME=driveflow_test", "driveflow.demo-enabled=false",
        "driveflow.file-storage-dir=target/d-test-files"
})
@AutoConfigureMockMvc
class DModuleIntegrationTest {
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");

    @Autowired JdbcTemplate db;
    @Autowired OrderService orders;
    @Autowired StoreController stores;
    @Autowired ReturnAppointments returns;
    @Autowired HandoverService handovers;
    @Autowired SettlementService settlements;
    @Autowired PaymentService payments;
    @Autowired StatisticsService statistics;
    @Autowired FileStorageService files;
    @Autowired SessionService sessions;
    @Autowired PasswordEncoder passwords;
    @Autowired RuntimeService runtime;
    @Autowired HistoryService history;
    @MockitoSpyBean Availability calendar;
    @MockitoSpyBean com.driveflow.modules.user.license.DriverLicenseService licenses;
    @Autowired TransactionTemplate tx;
    @Autowired MockMvc http;
    @Autowired ObjectMapper json;

    final String tag = UUID.randomUUID().toString().substring(0, 12);
    static final byte[] TINY_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAANUlEQVR4nGPkyP7FgAoed7IyMDAwYRVFl4CLokggiyIk0EShEpiiDAwMjK+//McUxeIqOAAA6EsNAFH60G4AAAAASUVORK5CYII=");
    final Path storage = Path.of("target/d-test-files").toAbsolutePath().normalize();
    final List<Long> uploadedFiles = new ArrayList<>();
    UserView driver, other, admin;
    long car;
    Booking booking;

    private UserView account(String role, String suffix) {
        String name = tag + suffix;
        db.update("INSERT INTO user_account(username,password_hash,nickname,role,status) VALUES (?,'!',?,?,'ACTIVE')",
                name, name, role);
        return new UserView(db.queryForObject("SELECT id FROM user_account WHERE username=?", String.class, name),
                name, name, role, "ACTIVE");
    }

    @BeforeEach
    void setup() {
        db.update("""
                INSERT INTO store(id,city,name,address,phone) VALUES
                  (2,'天津','天津南站测试店','测试地址','022-00000002'),
                  (4,'北京','北京南站测试店','测试地址','010-00000004')
                ON DUPLICATE KEY UPDATE id=store.id
                """);
        db.update("""
                INSERT INTO store_time_slot(store_id,start_hour)
                SELECT s.id,h.start_hour FROM store s JOIN store_time_slot h ON h.store_id=1
                WHERE s.id IN (2,4)
                ON DUPLICATE KEY UPDATE capacity=store_time_slot.capacity
                """);
        admin = account("ADMIN", "admin");
        driver = account("USER", "driver");
        other = account("USER", "other");
        db.update("""
                INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status)
                VALUES (?,'demo','S7','SUV',5,300,'LISTED')
                """, tag);
        car = db.queryForObject("SELECT id FROM vehicle WHERE plate_no=?", Long.class, tag);
        db.update("""
                INSERT INTO pricing_version(version_no,weekend_rate,tiers,publisher_id)
                SELECT COALESCE(MAX(version_no),0)+1,1.2,'[{"minDays":7,"rate":0.90}]',? FROM pricing_version
                """, admin.id());
        var start = calendar.today();
        var dates = new com.driveflow.modules.order.OrderData.Dates(String.valueOf(car), start, start.plusDays(7));
        var quote = orders.quote(dates);
        doReturn(new com.driveflow.modules.user.license.DriverLicenseData.Eligibility(
                "ELIGIBLE", true, false, "C1", LocalDate.now().plusYears(1)))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        booking = new Booking(dates.vehicleId(), start, dates.endDate(), quote.quoteFingerprint());
        doReturn(new com.driveflow.modules.user.license.DriverLicenseData.Eligibility(
                "ELIGIBLE", true, false, "C1", booking.endDate().plusYears(1)))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.anyString());
    }

    @AfterEach
    void cleanup() {
        if (admin == null) return;
        // 先删除 Flowable 运行时与历史流程，避免遗留孤立任务污染工作流分页查询。
        var ids = db.queryForList("SELECT process_id FROM rental_order WHERE vehicle_id=?", String.class, car);
        for (String id : ids) {
            if (runtime.createProcessInstanceQuery().processInstanceId(id).count() > 0)
                runtime.deleteProcessInstance(id, "test cleanup");
            history.deleteHistoricProcessInstance(id);
        }
        db.update("DELETE n FROM notification n JOIN order_event e ON n.event_id=e.id JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE hp FROM handover_photo hp JOIN handover h ON hp.handover_id=h.id WHERE h.order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE h FROM handover h WHERE h.order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE s FROM settlement s WHERE s.order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE e FROM order_event e JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("UPDATE payment_entry p JOIN rental_order o ON p.order_id=o.id SET p.source_entry_id=NULL WHERE o.vehicle_id=?", car);
        db.update("DELETE p FROM payment_entry p JOIN rental_order o ON p.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE FROM return_appointment WHERE order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE FROM vehicle_transfer WHERE vehicle_id=?", car);
        db.update("DELETE FROM vehicle_status_history WHERE vehicle_id=?", car);
        db.update("DELETE FROM rental_order WHERE vehicle_id=?", car);
        db.update("DELETE FROM vehicle WHERE id=?", car);
        db.update("DELETE FROM pricing_version WHERE publisher_id=?", admin.id());
        db.update("DELETE k FROM idempotency_record k JOIN user_account u ON k.actor_id=u.id WHERE u.username LIKE ?", tag + "%");
        for (long fileId : uploadedFiles) {
            var keys = db.queryForList("SELECT storage_key FROM file_asset WHERE id=?", String.class, fileId);
            for (String key : keys) {
                try {
                    Files.deleteIfExists(storage.resolve(key).normalize());
                } catch (Exception ignored) {
                    // target 下的隔离夹具清理失败不覆盖断言结果。
                }
            }
            db.update("DELETE FROM handover_photo WHERE file_id=?", fileId);
            db.update("DELETE FROM admin_audit WHERE target_type='FILE' AND target_id=?", fileId);
            db.update("DELETE FROM file_asset WHERE id=?", fileId);
        }
        db.update("DELETE FROM admin_audit WHERE actor_id=?", Long.parseLong(admin.id()));
        db.update("DELETE FROM user_account WHERE username LIKE ?", tag + "%");
    }

    private long rent(long target) {
        return rent(1L, target);
    }

    // 只下单并审批通过，保留收银台阶段，便于覆盖 T18 的首付、退款与押金分支。
    private long bookOnly() {
        long id = Long.parseLong(orders.book(driver, UUID.randomUUID(), booking).id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));
        return id;
    }

    @Test
    void cashierChargesOnceAndFreezesDepositWithoutCountingRevenue() {
        long id = bookOnly();
        var first = payments.pay(driver, id, new Pay("INITIAL", false));
        assertEquals("FROZEN", first.depositStatus());
        assertEquals(first.payable(), first.netPaid());
        assertEquals("0.00", first.due());
        assertEquals(3, first.entries().size());

        // 同一业务动作重复提交复用流水，不产生第二笔收款。
        assertEquals(3, payments.pay(driver, id, new Pay("INITIAL", false)).entries().size());
        assertEquals(3, count("payment_entry WHERE order_id=? AND status='SUCCESS'", id));
        // 预收款与押金冻结都不结算，营收仍为零。
        assertEquals(0, count("settlement WHERE order_id=?", id));
        // 已归还之外的终态（如取消、过期）不得再付款。
        db.update("UPDATE rental_order SET status='CANCELLED' WHERE id=?", id);
        assertThrows(ResponseStatusException.class, () -> payments.pay(driver, id, new Pay("INITIAL", false)));
        // 未定义的付款类型不落账。
        assertThrows(ResponseStatusException.class, () -> payments.pay(driver, id, new Pay("UNKNOWN", false)));
    }

    @Test
    void failedPaymentLeavesNoReceiptAndClosedOrderRefundsWithRelease() {
        long id = bookOnly();
        var failed = payments.pay(driver, id, new Pay("INITIAL", true));
        assertEquals("0.00", failed.netPaid());
        assertEquals("NONE", failed.depositStatus());
        assertEquals(1, failed.entries().size());
        assertEquals("FAILED", failed.entries().get(0).status());

        // 取车截止前重试，复用原流水并改为成功，同时补齐押金冻结。
        var ok = payments.pay(driver, id, new Pay("INITIAL", false));
        assertEquals(failed.entries().get(0).id(), ok.entries().get(0).id());
        assertEquals("SUCCESS", ok.entries().get(0).status());
        assertEquals("FROZEN", ok.depositStatus());

        // 交车前取消：按净已付退款并解冻，营收为零。
        payments.refundOnClosed(id, Long.parseLong(admin.id()));
        var closed = payments.ledger(driver, id);
        assertEquals("0.00", closed.netPaid());
        assertEquals("RELEASED", closed.depositStatus());
        assertEquals(0, count("settlement WHERE order_id=?", id));

        // 退款失败留待处理流水，按原流水重试后净已付仍为零。
        db.update("UPDATE payment_entry SET status='FAILED',succeeded_at=NULL WHERE order_id=? AND kind='REFUND'", id);
        long refundId = db.queryForObject("SELECT id FROM payment_entry WHERE order_id=? AND kind='REFUND'", Long.class, id);
        var retried = payments.retry(admin, id, refundId);
        assertTrue(retried.entries().stream().anyMatch(e -> e.id() == refundId && "SUCCESS".equals(e.status())));
        assertEquals("0.00", retried.netPaid());
    }

    @Test
    void cashierEndpointsExposeTheLedgerOverHttp() throws Exception {
        long id = bookOnly();
        var renter = authentication(new UsernamePasswordAuthenticationToken(
                driver, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        http.perform(post("/api/v1/orders/" + id + "/payments").with(renter)
                        .contentType("application/json").content("{\"kind\":\"INITIAL\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ORDER_VERSION_REQUIRED"));
        http.perform(post("/api/v1/orders/" + id + "/payments").with(renter)
                        .contentType("application/json").content("{\"kind\":\"INITIAL\",\"orderVersion\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.depositStatus").value("FROZEN"))
                .andExpect(jsonPath("$.data.due").value("0.00"));
        http.perform(get("/api/v1/orders/" + id + "/ledger").with(renter))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.entries.length()").value(3));
        var headquarters = authentication(new UsernamePasswordAuthenticationToken(
                admin, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        http.perform(get("/api/v1/admin/orders/" + id + "/ledger").with(headquarters))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.netPaid").value(payments.ledger(admin, id).netPaid()));
        // 非退款、解冻流水不可重试。
        long payEntry = db.queryForObject("SELECT id FROM payment_entry WHERE order_id=? AND kind='PAY'", Long.class, id);
        http.perform(post("/api/v1/admin/orders/" + id + "/ledger/" + payEntry + "/retry").with(headquarters)
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void cashierSkipsTheVehicleDepositWhenTheLicenseGrantsDepositFree() {
        doReturn(new com.driveflow.modules.user.license.DriverLicenseData.Eligibility(
                "ELIGIBLE", true, true, "C1", booking.endDate().plusYears(1)))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        var dates = new Dates(booking.vehicleId(), booking.startDate(), booking.endDate());
        var quote = orders.quote(dates, Long.valueOf(driver.id()));
        assertEquals("500.00", quote.deposit());
        booking = new Booking(dates.vehicleId(), dates.startDate(), dates.endDate(), quote.quoteFingerprint());
        long id = bookOnly();
        var ledger = payments.pay(driver, id, new Pay("INITIAL", false));
        assertEquals("FROZEN", ledger.depositStatus());
        assertEquals("500.00", ledger.depositAmount());
        assertEquals(2, ledger.deposits().size());
        assertEquals("VEHICLE", ledger.deposits().get(0).type());
        assertEquals("WAIVED", ledger.deposits().get(0).status());
        assertEquals("TRAFFIC", ledger.deposits().get(1).type());
        assertEquals("FROZEN", ledger.deposits().get(1).status());
        assertEquals(1, count("payment_entry WHERE order_id=? AND kind='FREEZE'", id));
        assertEquals(1, count("payment_entry WHERE order_id=? AND kind='WAIVE'", id));

        // 免押只免车辆押金；违章押金 500 仍冻结，取消退款时需解冻。
        payments.refundOnClosed(id, Long.parseLong(admin.id()));
        assertEquals(1, count("payment_entry WHERE order_id=? AND kind='RELEASE'", id));
        assertEquals("0.00", payments.ledger(driver, id).netPaid());
    }

    @Test
    void settlementCountsRentOnlyAndKeepsTheDepositOutOfRevenue() {
        long id = bookOnly();
        var paid = payments.pay(driver, id, new Pay("INITIAL", false));
        handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(300, "正常", List.of()));
        var settled = settlements.settle(admin, id, UUID.randomUUID());
        assertEquals(SETTLED, settled.status());
        // 收入只认结算单一次，金额等于应付（含异地费与补收），不含押金。
        var ledger = payments.ledger(driver, id);
        assertEquals(paid.payable(), ledger.payable());
        assertEquals(ledger.payable(), settled.paidAmount());
        assertEquals("RELEASED", ledger.depositStatus());
        assertEquals("0.00", ledger.depositAmount());
        assertEquals(1, count("settlement WHERE order_id=?", id));
        assertThrows(ResponseStatusException.class, () -> settlements.settle(admin, id, UUID.randomUUID()));
        assertEquals(1, count("settlement WHERE order_id=?", id));
    }

    @Test
    void settlementWaitsForBalanceThenReleasesTheDeposit() {
        long id = bookOnly();
        payments.pay(driver, id, new Pay("INITIAL", false));
        handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        doReturn(booking.endDate().plusDays(1)).when(calendar).today();
        handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(300, "正常", List.of()));

        // 晚还一天按基础日租补收 300，未补款前不得确认结算单。
        assertEquals("300.00", payments.ledger(driver, id).due());
        var blocked = assertThrows(ResponseStatusException.class,
                () -> settlements.settle(admin, id, UUID.randomUUID()));
        assertEquals("BALANCE_UNPAID", blocked.getReason());

        var topped = payments.pay(driver, id, new Pay("BALANCE", false));
        assertEquals("0.00", topped.due());
        var settled = settlements.settle(admin, id, UUID.randomUUID());
        assertEquals(SETTLED, settled.status());
        assertEquals(topped.payable(), settled.paidAmount());
        assertEquals("RELEASED", payments.ledger(driver, id).depositStatus());
    }

    // 车辆可租性按「当前所在门店」判定，连续下单时取车门店需跟随上一单的还车门店。
    private long rent(long pickup, long target) {
        var q = orders.quote(new Dates(booking.vehicleId(), booking.startDate(), booking.endDate(), pickup, target));
        var input = new Booking(booking.vehicleId(), booking.startDate(), booking.endDate(), q.quoteFingerprint(), pickup, target);
        var id = Long.parseLong(orders.book(driver, UUID.randomUUID(), input).id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));
        payments.pay(driver, id, new Pay("INITIAL", false));
        handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        return id;
    }

    @Test
    void removingStoreAssignmentRevokesTheSessionAndCannotCreateHeadquarters() throws Exception {
        String password = UUID.randomUUID().toString();
        db.update("UPDATE user_account SET password_hash=? WHERE id=?", passwords.encode(password), driver.id());
        var headquarters = authentication(new UsernamePasswordAuthenticationToken(
                admin, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        String assignmentPath = "/api/v1/admin/store-managers";
        String user = "{\"userId\":" + driver.id();
        http.perform(post(assignmentPath).with(headquarters).contentType("application/json").content(user + "}"))
                .andExpect(status().isBadRequest());
        http.perform(post(assignmentPath).with(headquarters).contentType("application/json").content(user + ",\"storeId\":2}"))
                .andExpect(status().isOk());
        var branch = sessions.login(driver.username(), password);
        assertEquals(2L, branch.user().storeId());
        http.perform(get("/api/v1/admin/network").header("Authorization", "Bearer " + branch.accessToken()))
                .andExpect(status().isOk());
        http.perform(post(assignmentPath).with(headquarters).contentType("application/json").content(user + ",\"storeId\":null}"))
                .andExpect(status().isOk());
        http.perform(get("/api/v1/admin/network").header("Authorization", "Bearer " + branch.accessToken()))
                .andExpect(status().isUnauthorized());
        var ordinary = sessions.login(driver.username(), password);
        assertEquals("USER", ordinary.user().role());
        assertNull(ordinary.user().storeId());
        http.perform(get("/api/v1/admin/network").header("Authorization", "Bearer " + ordinary.accessToken()))
                .andExpect(status().isForbidden());
        http.perform(post(assignmentPath).with(headquarters).contentType("application/json")
                .content("{\"userId\":" + admin.id() + ",\"storeId\":2}"))
                .andExpect(status().isConflict());
    }

    @Test
    void availabilityCalendarMatchesBookingForTheSelectedStores() throws Exception {
        var later = booking.startDate().plusDays(1);
        var existing = orders.quote(new Dates(booking.vehicleId(), later, later.plusDays(1), 1L, 1L));
        orders.book(other, UUID.randomUUID(),
                new Booking(booking.vehicleId(), later, later.plusDays(1), existing.quoteFingerprint(), 1L, 1L));
        var renter = authentication(new UsernamePasswordAuthenticationToken(
                driver, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        String path = "/api/v1/vehicles/" + car + "/calendar";
        for (long destination : List.of(1L, 4L)) {
            http.perform(get(path).with(renter).param("startDate", booking.startDate().toString())
                    .param("endDate", later.toString()).param("pickupStoreId", "1")
                    .param("returnStoreId", Long.toString(destination)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].available").value(destination == 1L));
        }
        var cross = orders.quote(new Dates(booking.vehicleId(), booking.startDate(), later, 1L, 4L));
        var crossBooking = new Booking(booking.vehicleId(), booking.startDate(), later, cross.quoteFingerprint(), 1L, 4L);
        var conflict = assertThrows(ResponseStatusException.class, () -> orders.book(driver, UUID.randomUUID(), crossBooking));
        assertEquals("VEHICLE_UNAVAILABLE", conflict.getReason());
        var local = orders.quote(new Dates(booking.vehicleId(), booking.startDate(), later, 1L, 1L));
        var localBooking = new Booking(booking.vehicleId(), booking.startDate(), later, local.quoteFingerprint(), 1L, 1L);
        assertEquals(PENDING, orders.book(driver, UUID.randomUUID(), localBooking).status());
    }

    @Test
    void returnAppointmentExpiresOnceAndKeepsTheConfirmedRoute() {
        long id = rent(4);
        var day = booking.endDate();
        var item = returns.submit(driver, id, UUID.randomUUID(),
                new Request(2, day, 10, false, "", new BigDecimal("50"), null)).data().appointment();
        var approval = new Review(Decision.APPROVE, null);
        returns.decide(admin, id, item.id(), UUID.randomUUID(), approval);
        doReturn(day.atTime(11, 0)).when(calendar).localTime();
        assertEquals(List.of(), returns.pending(admin).data());
        var expired = assertThrows(ResponseStatusException.class, () -> returns.cancel(driver, id, item.id(), UUID.randomUUID()));
        assertEquals("SLOT_EXPIRED", expired.getReason());
        returns.expire(id);
        returns.expire(id);
        var order = orders.detail(id, driver, false);
        assertEquals("EXPIRED", order.appointment().status());
        assertEquals(RENTING, order.status());
        assertEquals(2L, order.returnStoreId());
        assertEquals("50.00", order.relocationFee());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM return_appointment WHERE active_order=?", Integer.class, id));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM order_event WHERE order_id=? AND action='RETURN_EXPIRE'", Integer.class, id));
        assertEquals(1, db.queryForObject("""
                SELECT COUNT(*) FROM notification n JOIN order_event e ON n.event_id=e.id
                WHERE e.order_id=? AND e.action='RETURN_EXPIRE'
                """, Integer.class, id));
        var next = returns.submit(driver, id, UUID.randomUUID(),
                new Request(2, day, 15, false, "", new BigDecimal("50"), item.id()));
        assertEquals("PENDING", next.data().appointment().status());
    }

    @Test
    void acrossCitiesRescheduleAndMoveOnce() {
        long id = rent(4);
        var branch = new UserView(admin.id(), "branch", "branch", null, "ADMIN", "ACTIVE", 2L);
        assertEquals("2198.00", orders.detail(id, driver, false).total());
        assertThrows(ResponseStatusException.class, () -> orders.detail(id, branch, true));
        assertTrue(calendar.occupied(List.of(car), booking.endDate(), booking.endDate().plusDays(1)).contains(car));
        var day = booking.endDate().minusDays(1);
        var request = new Request(2, day, 10, false, "提前", new BigDecimal("50"), null);
        var key = UUID.randomUUID();
        var item = returns.submit(driver, id, key, request).data().appointment();
        assertEquals(item, returns.submit(driver, id, key, request).data().appointment());
        assertThrows(ResponseStatusException.class, () -> returns.submit(other, id, UUID.randomUUID(), request));
        var approval = new Review(Decision.APPROVE, null);
        var wrong = new UserView(admin.id(), "other", "other", null, "ADMIN", "ACTIVE", 4L);
        assertThrows(ResponseStatusException.class, () -> returns.decide(wrong, id, item.id(), UUID.randomUUID(), approval));
        returns.decide(branch, id, item.id(), UUID.randomUUID(), approval);
        assertEquals(RENTING, orders.detail(id, branch, true).status());
        assertThrows(ResponseStatusException.class, () -> handovers.returnCar(wrong, id, UUID.randomUUID(),
                new HandoverInput(150, "正常", List.of())));
        assertEquals(1, db.queryForObject("SELECT current_store_id FROM vehicle WHERE id=?", Integer.class, car));
        var returned = handovers.returnCar(branch, id, UUID.randomUUID(), new HandoverInput(150, "正常", List.of()));
        assertEquals("COMPLETED", returned.appointment().status());
        assertEquals("150.00", payments.ledger(driver, id).refundable());
        assertEquals("2048.00", settlements.settle(branch, id, UUID.randomUUID()).paidAmount());
        assertEquals(2, db.queryForObject("SELECT current_store_id FROM vehicle WHERE id=?", Integer.class, car));
        assertEquals(1, count("vehicle_transfer WHERE vehicle_id=?", car));
        var branchStats = json.valueToTree(stores.network(branch).data()).path("branches");
        assertEquals(1, branchStats.size());
        var localStats = branchStats.get(0);
        assertEquals(2L, localStats.path("id").asLong());
        var bookedRevenue = db.queryForObject("""
                SELECT SUM(p.paid_amount) FROM settlement p JOIN rental_order o ON o.id=p.order_id
                WHERE o.return_store_id=2
                """, BigDecimal.class);
        assertEquals(0, bookedRevenue.compareTo(localStats.path("revenue").decimalValue()));
        assertEquals(count("vehicle_transfer WHERE order_id IS NOT NULL AND to_store_id=?", 2),
                localStats.path("crossReturns").asInt());
        var networkStats = json.valueToTree(stores.network(admin).data()).path("branches");
        assertTrue(networkStats.valueStream().anyMatch(row -> row.equals(localStats)));
        assertNotNull(stores.stores().data());
    }

    @Test
    void rejectionRollbackAndWalkIn() {
        long id = rent(1);
        var day = booking.endDate();
        var first = returns.submit(driver, id, UUID.randomUUID(),
                new Request(1, day, 10, true, "异响", BigDecimal.ZERO, null)).data().appointment();
        assertThrows(ResponseStatusException.class, () -> returns.submit(driver, id, UUID.randomUUID(),
                new Request(1, day, 22, false, "", BigDecimal.ZERO, first.id())));
        assertEquals(first.id(), storeAppointment(id));
        returns.decide(admin, id, first.id(), UUID.randomUUID(), new Review(Decision.REJECT, "请改约"));
        var second = returns.submit(driver, id, UUID.randomUUID(),
                new Request(1, day, 12, true, "异响", BigDecimal.ZERO, first.id())).data().appointment();
        returns.cancel(driver, id, second.id(), UUID.randomUUID());
        handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(150, "检修", List.of(), true));
        assertEquals("MAINTENANCE", db.queryForObject("SELECT status FROM vehicle WHERE id=?", String.class, car));
    }

    @Test
    void onlyOneDriverWinsLastSlot() throws Exception {
        long first = rent(1);
        db.update("""
                INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status)
                VALUES (?,'demo','S8','SUV',5,300,'LISTED')
                """, tag + "z");
        long original = car;
        car = db.queryForObject("SELECT id FROM vehicle WHERE plate_no=?", Long.class, tag + "z");
        booking = new Booking(String.valueOf(car), booking.startDate(), booking.endDate(), "recalculate");
        long second = rent(1);
        db.update("UPDATE store_time_slot SET capacity=1 WHERE store_id=1 AND start_hour=11");
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var barrier = new java.util.concurrent.CyclicBarrier(2);
            var request = new Request(1, booking.endDate(), 11, false, "", BigDecimal.ZERO, null);
            var tasks = List.of(first, second).stream().map(id -> pool.submit(() -> {
                barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                try {
                    returns.submit(driver, id, UUID.randomUUID(), request);
                    return "OK";
                } catch (ResponseStatusException ex) {
                    return ex.getReason();
                }
            })).toList();
            assertEquals(java.util.Set.of("OK", "SLOT_FULL"), java.util.Set.of(tasks.get(0).get(), tasks.get(1).get()));
        } finally {
            pool.shutdownNow();
            db.update("UPDATE store_time_slot SET capacity=3 WHERE store_id=1 AND start_hour=11");
            db.update("UPDATE rental_order SET vehicle_id=? WHERE vehicle_id=?", original, car);
            db.update("DELETE FROM vehicle WHERE id=?", car);
            car = original;
        }
    }

    private long storeAppointment(long id) {
        return db.queryForObject("SELECT id FROM return_appointment WHERE active_order=?", Long.class, id);
    }

    private long uploadPhoto(String scope) {
        var uploaded = files.upload(admin, scope,
                new MockMultipartFile("file", "fixture.png", "image/png", TINY_PNG));
        uploadedFiles.add(uploaded.id());
        return uploaded.id();
    }

    private int count(String sql, long id) {
        return db.queryForObject("SELECT COUNT(*) FROM " + sql, Integer.class, id);
    }

    private List<String> compete(Runnable first, Runnable second) throws Exception {
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var results = List.of(first, second).stream().map(action -> pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                try {
                    action.run();
                    return "OK";
                } catch (ResponseStatusException failure) {
                    assertEquals(409, failure.getStatusCode().value());
                    return failure.getReason();
                }
            })).toList();
            return List.of(results.get(0).get(30, TimeUnit.SECONDS), results.get(1).get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private long currentStore() {
        return db.queryForObject("SELECT current_store_id FROM vehicle WHERE id=?", Long.class, car);
    }

    @RepeatedTest(3)
    void transferConfirmationAndBookingAgreeOnTheCurrentStore() throws Exception {
        stores.submit(admin, new StoreController.Move(car, 2));
        long transfer = db.queryForObject("SELECT id FROM vehicle_transfer WHERE vehicle_id=?", Long.class, car);
        var local = new Booking(booking.vehicleId(), booking.startDate(), booking.endDate(), booking.quoteFingerprint(), 1L, 1L);
        var results = compete(() -> stores.review(admin, transfer, new StoreController.Decision(true)),
                () -> orders.book(driver, UUID.randomUUID(), local));
        assertTrue(List.of(List.of("OK", "VEHICLE_UNAVAILABLE"), List.of("TRANSFER_CONFLICT", "OK")).contains(results));
        assertEquals(results.get(0).equals("OK") ? 2L : 1L, currentStore());
        assertEquals(results.get(0).equals("OK") ? 0 : 1, count("rental_order WHERE vehicle_id=?", car));
        assertEquals(results.get(0).equals("OK") ? 1 : 0, count("vehicle_transfer WHERE status='COMPLETED' AND vehicle_id=?", car));
    }

    @RepeatedTest(3)
    void returnAndDestinationBookingAgreeOnTheActualArrival() throws Exception {
        var start = booking.endDate();
        var destination = new Dates(booking.vehicleId(), start, start.plusDays(1), 2L, 2L);
        db.update("UPDATE vehicle SET current_store_id=2 WHERE id=?", car);
        var destinationKey = orders.quote(destination).quoteFingerprint();
        db.update("UPDATE vehicle SET current_store_id=1 WHERE id=?", car);
        long id = rent(2);
        var target = new Booking(destination.vehicleId(), start, destination.endDate(), destinationKey, 2L, 2L);
        var input = new HandoverInput(150, "正常", List.of());
        var results = compete(() -> handovers.returnCar(admin, id, UUID.randomUUID(), input),
                () -> orders.book(other, UUID.randomUUID(), target));
        assertEquals("OK", results.get(0));
        assertTrue(List.of("OK", "VEHICLE_UNAVAILABLE").contains(results.get(1)));
        assertEquals(2L, currentStore());
        assertEquals(results.get(1).equals("OK") ? 1 : 0,
                count("rental_order WHERE pickup_store_id=2 AND vehicle_id=?", car));
        assertEquals(1, count("handover WHERE kind='IN' AND order_id=?", id));
        assertEquals(1, count("vehicle_transfer WHERE order_id=?", id));
    }

    @RepeatedTest(3)
    void distinctReturnCommandsMoveTheVehicleOnlyOnce() throws Exception {
        long id = rent(2);
        var input = new HandoverInput(150, "正常", List.of());
        var results = compete(() -> handovers.returnCar(admin, id, UUID.randomUUID(), input),
                () -> handovers.returnCar(admin, id, UUID.randomUUID(), input));
        assertEquals(List.of("INVALID_STATE", "OK"), results.stream().sorted().toList());
        assertEquals(2L, currentStore());
        assertEquals(1, count("handover WHERE kind='IN' AND order_id=?", id));
        assertEquals(1, count("vehicle_transfer WHERE order_id=?", id));
    }

    @Test
    void sameReturnKeyReplaysAndIndependentSettlementRequestsChargeOnce() throws Exception {
        long id = rent(2);
        var key = UUID.randomUUID();
        var input = new HandoverInput(150, "正常", List.of());
        assertEquals(List.of("OK", "OK"), compete(() -> handovers.returnCar(admin, id, key, input),
                () -> handovers.returnCar(admin, id, key, input)));
        assertEquals(RETURNED, handovers.returnCar(admin, id, key, input).status());
        assertEquals("KEY_REUSED", assertThrows(ResponseStatusException.class, () -> handovers.returnCar(admin, id,
                key, new HandoverInput(151, "正常", List.of()))).getReason());
        assertEquals(List.of("INVALID_STATE", "OK"), compete(() -> settlements.settle(admin, id, UUID.randomUUID()),
                () -> settlements.settle(admin, id, UUID.randomUUID())).stream().sorted().toList());
        assertEquals(1, count("handover WHERE kind='IN' AND order_id=?", id));
        assertEquals(1, count("vehicle_transfer WHERE order_id=?", id));
        assertEquals(1, count("settlement WHERE order_id=?", id));
        assertEquals(1, count("order_event WHERE action='SETTLE' AND order_id=?", id));
    }

    @Test
    void crossStoreReturnRollsBackAfterWritingReceiptAndEvent() {
        long id = rent(2);
        var item = returns.submit(driver, id, UUID.randomUUID(), new Request(2, booking.endDate(), 10,
                false, "", new BigDecimal("50"), null)).data().appointment();
        returns.decide(admin, id, item.id(), UUID.randomUUID(), new Review(Decision.APPROVE, null));
        var input = new HandoverInput(150, "正常", List.of(String.valueOf(uploadPhoto("HANDOVER"))));
        var key = UUID.randomUUID();
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            assertEquals(RETURNED, handovers.returnCar(admin, id, key, input).status());
            assertEquals(1, count("handover WHERE kind='IN' AND order_id=?", id));
            assertEquals(1, count("order_event WHERE action='RETURN' AND order_id=?", id));
            assertEquals(2L, currentStore());
            throw new IllegalStateException("test return failure before commit");
        }));
        assertEquals(1L, currentStore());
        var order = orders.detail(id, driver, false);
        assertEquals(RENTING, order.status());
        assertEquals("50.00", order.relocationFee());
        assertEquals(item.id(), storeAppointment(id));
        assertEquals(0, count("handover WHERE kind='IN' AND order_id=?", id));
        assertEquals(0, count("vehicle_transfer WHERE order_id=?", id));
        assertEquals(0, count("order_event WHERE action='RETURN' AND order_id=?", id));
        assertEquals(0, count("notification n JOIN order_event e ON e.id=n.event_id WHERE e.action='RETURN' AND e.order_id=?", id));
        assertEquals(RETURNED, handovers.returnCar(admin, id, key, input).status());
        assertEquals(2L, currentStore());
        assertEquals(1, count("handover WHERE kind='IN' AND order_id=?", id));
        assertEquals(1, count("vehicle_transfer WHERE order_id=?", id));
    }

    @Test
    void checkoutReturnSettleKeepsOneReceiptAndFrozenFees() {
        var order = orders.book(driver, UUID.randomUUID(), booking);
        long id = Long.parseLong(order.id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));

        long photoId = uploadPhoto("HANDOVER");
        payments.pay(driver, id, new Pay("INITIAL", false));
        var out = handovers.checkout(admin, id, UUID.randomUUID(),
                new HandoverInput(12580, "出车车况良好", List.of(String.valueOf(photoId), String.valueOf(photoId))));
        assertEquals(RENTING, out.status());
        assertEquals(1, count("handover WHERE order_id=? AND kind='OUT'", id));
        int photos = db.queryForObject("""
                SELECT COUNT(*) FROM handover_photo hp JOIN handover h ON hp.handover_id=h.id
                WHERE h.order_id=?
                """, Integer.class, id);
        assertEquals(1, photos);
        assertEquals(List.of(String.valueOf(photoId)), out.receipts().get(0).photoIds());

        // 晚还两天：按快照基础日租 300 元补收 600 元，不享折扣。
        doReturn(booking.endDate().plusDays(2)).when(calendar).today();
        var back = handovers.returnCar(admin, id, UUID.randomUUID(),
                new HandoverInput(12880, "还车车况正常", List.of()));
        assertEquals(RETURNED, back.status());
        assertEquals("600.00", back.overdueAmount());

        payments.pay(driver, id, new Pay("BALANCE", false));
        var paid = settlements.settle(admin, id, UUID.randomUUID());
        assertEquals(SETTLED, paid.status());
        assertNotNull(paid.settlement());
        assertEquals(paid.settlement().paidAmount(), paid.paidAmount());
        assertEquals(1, count("settlement WHERE order_id=?", id));

        // 已结算为终态，再次确认不产生第二笔收款。
        assertThrows(ResponseStatusException.class, () -> settlements.settle(admin, id, UUID.randomUUID()));
        assertEquals(1, count("settlement WHERE order_id=?", id));
    }

    @Test
    void invalidHandoverPhotosAreRejectedWithoutPartialState() {
        var order = orders.book(driver, UUID.randomUUID(), booking);
        long id = Long.parseLong(order.id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));
        long vehiclePhoto = uploadPhoto("VEHICLE");

        // 元数据存在但磁盘文件缺失的 HANDOVER 记录也必须被拒绝。
        String missingKey = "missing-" + UUID.randomUUID() + ".png";
        db.update("""
                INSERT INTO file_asset(uploader_id,storage_key,mime_type,byte_size,scope)
                VALUES (?,?,?,?,?)
                """, Long.parseLong(admin.id()), missingKey, "image/png", TINY_PNG.length, "HANDOVER");
        long missingFile = db.queryForObject("SELECT id FROM file_asset WHERE storage_key=?", Long.class, missingKey);
        uploadedFiles.add(missingFile);

        for (String bad : List.of(String.valueOf(vehiclePhoto), String.valueOf(missingFile),
                "", "   ", "not-a-number", "999999999")) {
            var error = assertThrows(ResponseStatusException.class, () -> handovers.checkout(admin, id,
                    UUID.randomUUID(), new HandoverInput(12580, "出车", List.of(bad))));
            assertEquals(400, error.getStatusCode().value());
            assertEquals("INVALID_PHOTO", error.getReason());
            assertEquals(APPROVED, orders.detail(id, admin, true).status());
            assertEquals(0, count("handover WHERE order_id=?", id));
        }
        var nullList = assertThrows(ResponseStatusException.class, () -> handovers.checkout(admin, id,
                UUID.randomUUID(), new HandoverInput(12580, "出车", null)));
        assertEquals("INVALID_PHOTO", nullList.getReason());
        assertEquals(APPROVED, orders.detail(id, admin, true).status());
        assertEquals(0, count("handover_photo hp JOIN handover h ON h.id=hp.handover_id WHERE h.order_id=?", id));
    }

    @Test
    void uploadedHandoverPhotoIsLinkedByCheckoutAndReadableByOwner() throws Exception {
        var order = orders.book(driver, UUID.randomUUID(), booking);
        long id = Long.parseLong(order.id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));

        var uploaded = http.perform(multipart("/api/v1/files")
                        .file(new MockMultipartFile("file", "real-handover.png", "image/png", TINY_PNG))
                        .param("scope", "HANDOVER").with(as(admin)))
                .andExpect(status().isCreated())
                .andReturn();
        String photoId = json.readTree(uploaded.getResponse().getContentAsByteArray()).at("/data/id").asText();
        uploadedFiles.add(Long.parseLong(photoId));

        payments.pay(driver, id, new Pay("INITIAL", false));
        var out = handovers.checkout(admin, id, UUID.randomUUID(),
                new HandoverInput(12580, "出车车况良好", List.of(photoId)));
        assertEquals(RENTING, out.status());
        assertEquals(List.of(photoId), out.receipts().get(0).photoIds());

        var ownerRead = http.perform(get("/api/v1/files/" + photoId).with(as(driver)))
                .andExpect(status().isOk()).andReturn();
        assertEquals("image/png", ownerRead.getResponse().getContentType());
        assertArrayEquals(TINY_PNG, ownerRead.getResponse().getContentAsByteArray());
        http.perform(get("/api/v1/files/" + photoId).with(as(other))).andExpect(status().isNotFound());
        http.perform(get("/api/v1/files/" + photoId)).andExpect(status().isUnauthorized());
    }

    @Test
    void timelineIsVisibleToOwnerButNotOthers() throws Exception {
        var order = orders.book(driver, UUID.randomUUID(), booking);
        String events = "/api/v1/orders/" + order.id() + "/events";
        http.perform(get(events).with(as(other))).andExpect(status().isNotFound());
        http.perform(get(events).with(as(driver)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").isNumber());
    }

    @Test
    void statisticsAggregateSettledRevenueAndRentingCount() {
        var order = orders.book(driver, UUID.randomUUID(), booking);
        long id = Long.parseLong(order.id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));
        payments.pay(driver, id, new Pay("INITIAL", false));
        handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(12580, "出车", List.of()));
        handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(12880, "还车", List.of()));
        settlements.settle(admin, id, UUID.randomUUID());

        var today = LocalDate.now(BEIJING);
        var stats = statistics.stats(today.minusDays(7), today);
        assertNotNull(stats);
        assertTrue(stats.rentingCount() >= 0);
        assertTrue(stats.revenueByDay().stream().anyMatch(d -> Double.parseDouble(d.amount()) > 0));
    }

    private org.springframework.test.web.servlet.request.RequestPostProcessor as(UserView actor) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }

    // 正常还车：车辆落到接收门店并可立即在该店出租，跨店还车留一条已完成的调拨记录。
    @Test
    void normalReturnParksCarInReceivingStoreAndItStaysRentable() {
        long id = rent(4);
        var back = handovers.returnCar(admin, id, UUID.randomUUID(),
                new HandoverInput(13000, "还车车况正常", List.of()));
        assertEquals(RETURNED, back.status());
        assertEquals(4L, db.queryForObject("SELECT current_store_id FROM vehicle WHERE id=?", Long.class, car));
        assertEquals("LISTED", db.queryForObject("SELECT status FROM vehicle WHERE id=?", String.class, car));
        assertEquals(1, count("vehicle_transfer WHERE vehicle_id=? AND status='COMPLETED'", car));
        assertEquals(1, count("handover WHERE order_id=? AND kind='IN' AND store_id=4", id));

        var day = booking.endDate().plusDays(3);
        var local = orders.quote(new Dates(String.valueOf(car), day, day.plusDays(1), 4L, 4L));
        assertNotNull(local.quoteFingerprint());
        var stale = assertThrows(ResponseStatusException.class,
                () -> orders.quote(new Dates(String.valueOf(car), day, day.plusDays(1), 1L, 1L)));
        assertEquals("VEHICLE_UNAVAILABLE", stale.getReason());
    }

    // 异常还车：车辆直接进维保并不再出现在可租列表，状态历史同步收尾。
    @Test
    void abnormalReturnParksCarInMaintenance() {
        long id = rent(1);
        var back = handovers.returnCar(admin, id, UUID.randomUUID(),
                new HandoverInput(13100, "右前叶子板凹陷", List.of(), true));
        assertEquals(RETURNED, back.status());
        assertEquals("MAINTENANCE", db.queryForObject("SELECT status FROM vehicle WHERE id=?", String.class, car));
        assertEquals("MAINTENANCE", db.queryForObject("""
                SELECT status FROM vehicle_status_history WHERE vehicle_id=? ORDER BY valid_from DESC,id DESC LIMIT 1
                """, String.class, car));
        var day = booking.endDate().plusDays(3);
        var blocked = assertThrows(ResponseStatusException.class,
                () -> orders.quote(new Dates(String.valueOf(car), day, day.plusDays(1), 1L, 1L)));
        assertEquals("VEHICLE_UNAVAILABLE", blocked.getReason());
    }

    // 结算与统计回归：一单只留一张收款凭证，分店台账合计与总部收入对得上，门店管理员只看到本店。
    @Test
    void storeBoardAddsUpToHeadquartersAndBranchSeesItsOwnLedger() {
        long local = rent(2);
        handovers.returnCar(admin, local, UUID.randomUUID(), new HandoverInput(12600, "还车", List.of()));
        var settledLocal = settlements.settle(admin, local, UUID.randomUUID());
        assertEquals(1, count("settlement WHERE order_id=?", local));
        assertThrows(ResponseStatusException.class, () -> settlements.settle(admin, local, UUID.randomUUID()));
        assertEquals(1, count("settlement WHERE order_id=?", local));

        long cross = rent(2, 4);
        handovers.returnCar(admin, cross, UUID.randomUUID(), new HandoverInput(12700, "还车", List.of()));
        settlements.settle(admin, cross, UUID.randomUUID());

        var end = LocalDate.now(BEIJING);
        var start = end.minusDays(7);
        var headquarters = statistics.storeBoard(start, end, null);
        var expectedRevenue = statistics.stats(start, end).revenueByDay().stream()
                .map(day -> new BigDecimal(day.amount())).reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP).toPlainString();
        assertEquals(expectedRevenue, headquarters.revenueTotal());
        assertEquals(headquarters.branches().stream().mapToInt(StoreStat::settledCount).sum(),
                headquarters.settledTotal());
        assertEquals(headquarters.branches().stream().mapToInt(StoreStat::rentingCount).sum(),
                headquarters.rentingTotal());
        var branchRevenue = headquarters.branches().stream()
                .map(stat -> new BigDecimal(stat.revenue())).reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP).toPlainString();
        assertEquals(headquarters.revenueTotal(), branchRevenue);
        assertTrue(headquarters.branches().stream()
                .anyMatch(stat -> stat.storeId() == 4L && stat.settledCount() >= 1 && stat.relocationCount() >= 1));

        var branch = statistics.storeBoard(start, end, 4L);
        assertEquals(1, branch.branches().size());
        assertEquals(4L, branch.branches().get(0).storeId());
        var fromHeadquarters = headquarters.branches().stream()
                .filter(stat -> stat.storeId() == 4L).findFirst().orElseThrow();
        assertEquals(fromHeadquarters.revenue(), branch.revenueTotal());
        assertEquals(fromHeadquarters.settledCount(), branch.settledTotal());
        assertEquals(settledLocal.paidAmount(), db.queryForObject("""
                SELECT paid_amount FROM settlement WHERE order_id=?
                """, BigDecimal.class, local).setScale(2, RoundingMode.HALF_UP).toPlainString());

        // 起止两端都按自然日计入区间：当天结算的订单必须落在「当天到当天」的台账里。
        var today = LocalDate.now(BEIJING);
        var todayOnly = statistics.storeBoard(today, today, null);
        assertTrue(todayOnly.settledTotal() >= 2);
        assertTrue(new BigDecimal(todayOnly.revenueTotal()).compareTo(BigDecimal.ZERO) > 0);

        // 应用以 UTC 时刻写入 DATETIME，统计的 LocalDate 是北京营业日。
        // 2024-06-30 15:30 UTC = 北京 23:30，仍属于 6 月 30 日；16:30 UTC = 北京 7 月 1 日 00:30。
        db.update("UPDATE settlement SET paid_at='2024-06-30 15:30:00' WHERE order_id=?", local);
        db.update("UPDATE handover SET occurred_at='2024-06-30 15:30:00' WHERE order_id=? AND kind='OUT'", local);
        var june30 = LocalDate.of(2024, 6, 30);
        var beforeMidnight = statistics.stats(june30, june30);
        assertEquals("2024-06-30", beforeMidnight.revenueByDay().get(0).date().toString());
        assertEquals(settledLocal.paidAmount(), beforeMidnight.revenueByDay().get(0).amount());
        assertTrue(beforeMidnight.popularModels().stream().anyMatch(rank -> rank.model().equals("S7") && rank.count() >= 1));
        assertEquals(settledLocal.paidAmount(), statistics.storeBoard(june30, june30, 2L).revenueTotal());

        db.update("UPDATE settlement SET paid_at='2024-06-30 16:30:00' WHERE order_id=?", local);
        db.update("UPDATE handover SET occurred_at='2024-06-30 16:30:00' WHERE order_id=? AND kind='OUT'", local);
        var afterMidnight = statistics.stats(june30, june30);
        assertTrue(afterMidnight.revenueByDay().isEmpty(), "北京 7 月 1 日入账不得计入 6 月 30 日");
        assertTrue(afterMidnight.popularModels().isEmpty(), "北京 7 月 1 日出车不得计入 6 月 30 日排行");
        assertEquals("0.00", statistics.storeBoard(june30, june30, 2L).revenueTotal());
        var july1 = LocalDate.of(2024, 7, 1);
        var nextDay = statistics.stats(july1, july1);
        assertEquals("2024-07-01", nextDay.revenueByDay().get(0).date().toString());
        assertEquals(settledLocal.paidAmount(), nextDay.revenueByDay().get(0).amount());
        assertTrue(nextDay.popularModels().stream().anyMatch(rank -> rank.model().equals("S7") && rank.count() >= 1));
        assertEquals(settledLocal.paidAmount(), statistics.storeBoard(july1, july1, 2L).revenueTotal());
    }

    @Test
    void replacementKeepsApprovedSlotUntilAccepted() {
        long id = rent(1);
        var day = booking.endDate();
        var first = returns.submit(driver, id, UUID.randomUUID(),
                new Request(1, day, 10, false, "", BigDecimal.ZERO, null)).data().appointment();
        var approve = new Review(Decision.APPROVE, null);
        returns.decide(admin, id, first.id(), UUID.randomUUID(), approve);
        var request = new Request(1, day, 12, false, "", BigDecimal.ZERO, first.id());
        var second = returns.submit(driver, id, UUID.randomUUID(), request).data().appointment();
        assertEquals(2, count("return_appointment WHERE active_order=?", id));
        returns.decide(admin, id, second.id(), UUID.randomUUID(), new Review(Decision.REJECT, "人手不足"));
        assertEquals(first.id(), orders.detail(id, driver, false).appointment().id());
        var third = returns.submit(driver, id, UUID.randomUUID(), request).data().appointment();
        returns.decide(admin, id, third.id(), UUID.randomUUID(), approve);
        assertEquals(1, count("return_appointment WHERE active_order=?", id));
        assertEquals(third.id(), orders.detail(id, driver, false).appointment().id());
    }
}
