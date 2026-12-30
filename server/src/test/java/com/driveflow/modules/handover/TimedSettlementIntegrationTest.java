package com.driveflow.modules.handover;

import com.driveflow.modules.order.OrderChanges;
import com.driveflow.modules.order.ReturnAppointments;
import com.driveflow.modules.order.OrderChanges.Kind;
import com.driveflow.modules.order.OrderChanges.SubmitInput;
import com.driveflow.modules.order.OrderChanges.Target;
import com.driveflow.modules.order.OrderData.*;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.settlement.PaymentData.Pay;
import com.driveflow.modules.settlement.PaymentService;
import com.driveflow.modules.settlement.SettlementService;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.license.DriverLicenseData;
import com.driveflow.modules.user.license.DriverLicenseService;
import com.driveflow.modules.user.service.CouponWalletService;
import com.driveflow.modules.user.service.MemberService;
import com.driveflow.modules.user.service.PointWalletService;
import org.flowable.engine.HistoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.driveflow.modules.order.OrderStatus.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;

/** D1+D2 真实收银台表联调：时分单首付/押金、交车条件、超时补收、补款与结算解押、取消退款。 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {"DB_NAME=driveflow_test", "driveflow.demo-enabled=false"})
@AutoConfigureMockMvc
class TimedSettlementIntegrationTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Autowired JdbcTemplate db;
    @Autowired OrderService orders;
    @Autowired OrderChanges changes;
    @Autowired PaymentService payments;
    @Autowired ReturnAppointments returns;
    @Autowired CouponWalletService coupons;
    @Autowired MemberService members;
    @Autowired PointWalletService wallet;
    @Autowired HandoverService handovers;
    @Autowired SettlementService settlements;
    @MockitoSpyBean DriverLicenseService licenses;
    @Autowired MockMvc http;
    @Autowired TaskService tasks;
    @Autowired RuntimeService runtime;
    @Autowired HistoryService history;

    final String tag = UUID.randomUUID().toString().substring(0, 12);
    UserView admin, driver;
    long car;
    String carId;
    LocalDate day;
    OffsetDateTime startAt, endAt;
    Long alternateStore;

    private UserView account(String role, String suffix) {
        String name = tag + suffix;
        db.update("INSERT INTO user_account(username,password_hash,nickname,role,status) VALUES (?,'!',?,?,'ACTIVE')",
                name, name, role);
        return new UserView(db.queryForObject("SELECT id FROM user_account WHERE username=?", String.class, name),
                name, name, role, "ACTIVE");
    }

    @BeforeEach
    void setup() {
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
        day = ZonedDateTime.now(ZONE).toLocalDate().plusDays(2);
        startAt = day.atTime(10, 0).atZone(ZONE).toOffsetDateTime();
        endAt = day.atTime(15, 0).atZone(ZONE).toOffsetDateTime();
        // 驾驶资格：模拟已通过 C1 认证、不享受免押（车辆押金 2000 + 违章押金 500 均冻结）。
        doReturn(new DriverLicenseData.Eligibility("ELIGIBLE", true, false, "C1", day.plusYears(1)))
                .when(licenses).eligibility(anyLong(), any(), any(), anyString());
    }

    @AfterEach
    void cleanup() {
        if (admin == null) return;
        var ids = db.queryForList("SELECT process_id FROM rental_order WHERE vehicle_id=?", String.class, car);
        for (String id : ids) {
            if (id != null) {
                if (runtime.createProcessInstanceQuery().processInstanceId(id).count() > 0)
                    runtime.deleteProcessInstance(id, "test cleanup");
                history.deleteHistoricProcessInstance(id);
            }
        }
        db.update("DELETE ps FROM payment_session ps JOIN rental_order o ON ps.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("UPDATE payment_entry p JOIN rental_order o ON p.order_id=o.id SET p.source_entry_id=NULL WHERE o.vehicle_id=?", car);
        db.update("DELETE p FROM payment_entry p JOIN rental_order o ON p.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE h FROM handover h WHERE h.order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE s FROM settlement s WHERE s.order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE n FROM notification n JOIN order_event e ON n.event_id=e.id JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE e FROM order_event e JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE FROM order_change WHERE order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE FROM return_appointment WHERE order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE FROM vehicle_transfer WHERE vehicle_id=?", car);
        db.update("DELETE FROM order_point_redemption WHERE user_id=?", driver.id());
        db.update("DELETE FROM loyalty_point_entry WHERE user_id=?", driver.id());
        db.update("DELETE FROM user_coupon WHERE user_id=?", driver.id());
        db.update("DELETE FROM coupon_rule WHERE code=?", tag);
        db.update("DELETE FROM rental_order WHERE vehicle_id=?", car);
        db.update("DELETE FROM rental_package WHERE code=?", tag);
        db.update("DELETE FROM protection_plan_version WHERE publisher_id=?", admin.id());
        db.update("DELETE FROM vehicle_status_history WHERE vehicle_id=?", car);
        db.update("DELETE FROM vehicle WHERE id=?", car);
        if (alternateStore != null) {
            db.update("DELETE FROM store_time_slot WHERE store_id=?", alternateStore);
            db.update("DELETE FROM store WHERE id=?", alternateStore);
        }
        db.update("DELETE FROM pricing_version WHERE publisher_id=?", admin.id());
        db.update("DELETE k FROM idempotency_record k JOIN user_account u ON k.actor_id=u.id WHERE u.username LIKE ?", tag + "%");
        db.update("DELETE FROM user_account WHERE username LIKE ?", tag + "%");
    }

    private long approvedTimedOrder(OffsetDateTime from, OffsetDateTime to) {
        var quote = orders.quote(new Dates(carId, from, to), Long.valueOf(driver.id()));
        var order = orders.book(driver, UUID.randomUUID(), new Booking(carId, from, to, quote.quoteFingerprint(), 1L, 1L, null));
        long id = Long.parseLong(order.id());
        orders.decide(id, admin, UUID.randomUUID(), new com.driveflow.modules.order.OrderData.Review(Decision.APPROVE, null));
        return id;
    }

    private void makePickupWindowNow(long id) {
        Instant now = Instant.now();
        db.update("UPDATE rental_order SET start_at=?,end_at=?,start_date=?,end_date=? WHERE id=?",
                Timestamp.from(now.minusSeconds(1800)), Timestamp.from(now.plusSeconds(9000)),
                LocalDate.now(ZONE), LocalDate.now(ZONE), id);
    }

    private void givePoints(long orderId, int points) {
        db.update("""
                INSERT INTO loyalty_point_entry(user_id,order_id,points,reason)
                VALUES (?,?,?,'测试积分')
                """, Long.parseLong(driver.id()), orderId, points);
    }

    @Test
    void pointsDiscountUsesWholeBlocksAndReturnsOnCancellation() {
        long seed = approvedTimedOrder(startAt, endAt);
        long userId = Long.parseLong(driver.id());
        givePoints(seed, 25_000);
        OffsetDateTime from = startAt.plusDays(2), to = from.plusHours(5);
        var base = orders.quote(new Dates(carId, null, null, from, to, 1L, 1L, null, null, null, false), userId);
        var quote = orders.quote(new Dates(carId, null, null, from, to, 1L, 1L, null, null, null, true), userId);
        assertEquals(20_000, quote.usedPoints());
        assertEquals("20.00", quote.pointsDiscount());
        assertEquals(new BigDecimal(base.total()).subtract(new BigDecimal("20.00")), new BigDecimal(quote.total()));
        assertTrue(quote.items().stream().anyMatch(item -> "POINTS_DISCOUNT".equals(item.code())));

        var order = orders.book(driver, UUID.randomUUID(),
                new Booking(carId, null, null, from, to, quote.quoteFingerprint(), 1L, 1L, null, null, null, true));
        long id = Long.parseLong(order.id());
        assertEquals(5_000, wallet.available(userId));
        assertEquals("HELD", db.queryForObject(
                "SELECT status FROM order_point_redemption WHERE order_id=?", String.class, id));
        assertEquals(5_000, members.points(driver).total());
        assertTrue(members.points(driver).entries().stream()
                .anyMatch(entry -> entry.points() == -20_000 && "积分抵扣订单".equals(entry.reason())));

        orders.cancel(id, driver, false, UUID.randomUUID(), new Cancellation("积分退回测试"));
        assertEquals(25_000, wallet.available(userId));
        assertEquals("RELEASED", db.queryForObject(
                "SELECT status FROM order_point_redemption WHERE order_id=?", String.class, id));
        assertEquals(25_000, members.points(driver).total());
    }

    @Test
    void quoteAndBookingEndpointsPassThroughPointsChoice() throws Exception {
        long seed = approvedTimedOrder(startAt, endAt);
        long userId = Long.parseLong(driver.id());
        givePoints(seed, 10_000);
        OffsetDateTime from = startAt.plusDays(2), to = from.plusHours(5);
        var auth = authentication(UsernamePasswordAuthenticationToken.authenticated(driver, null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        String quoteBody = """
                {"vehicleId":"%s","pickupStoreId":1,"returnStoreId":1,"protectionPlanId":null,
                 "usePoints":true,"startAt":"%s","endAt":"%s"}
                """.formatted(carId, from, to);
        String response = http.perform(post("/api/v1/quotes").with(auth)
                        .contentType("application/json").content(quoteBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.usedPoints").value(10_000))
                .andExpect(jsonPath("$.data.pointsDiscount").value("10.00"))
                .andReturn().getResponse().getContentAsString();
        String fingerprint = com.jayway.jsonpath.JsonPath.read(response, "$.data.quoteFingerprint");
        String bookingBody = """
                {"vehicleId":"%s","pickupStoreId":1,"returnStoreId":1,"protectionPlanId":null,
                 "usePoints":true,"startAt":"%s","endAt":"%s","quoteFingerprint":"%s"}
                """.formatted(carId, from, to, fingerprint);
        String bookingResponse = http.perform(post("/api/v1/orders").with(auth)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType("application/json").content(bookingBody))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long id = Long.parseLong(com.jayway.jsonpath.JsonPath.read(bookingResponse, "$.data.id").toString());
        assertEquals("HELD", db.queryForObject(
                "SELECT status FROM order_point_redemption WHERE order_id=?", String.class, id));
        assertEquals(0, wallet.available(userId));
    }

    @Test
    void pointsDiscountRequiresAFullBlock() {
        long seed = approvedTimedOrder(startAt, endAt);
        givePoints(seed, 9_999);
        OffsetDateTime from = startAt.plusDays(2), to = from.plusHours(5);
        var denied = assertThrows(ResponseStatusException.class,
                () -> orders.quote(new Dates(carId, null, null, from, to, 1L, 1L, null, null, null, true),
                        Long.valueOf(driver.id())));
        assertEquals("POINTS_NOT_ENOUGH", denied.getReason());
    }

    @Test
    void pointsDiscountIsConsumedAtSettlement() {
        long seed = approvedTimedOrder(startAt, endAt);
        long userId = Long.parseLong(driver.id());
        givePoints(seed, 10_000);
        OffsetDateTime from = startAt.plusDays(2), to = from.plusHours(5);
        var quote = orders.quote(new Dates(carId, null, null, from, to, 1L, 1L, null, null, null, true), userId);
        var order = orders.book(driver, UUID.randomUUID(),
                new Booking(carId, null, null, from, to, quote.quoteFingerprint(), 1L, 1L, null, null, null, true));
        long id = Long.parseLong(order.id());
        orders.decide(id, admin, UUID.randomUUID(), new com.driveflow.modules.order.OrderData.Review(Decision.APPROVE, null));
        payments.pay(driver, id, new Pay("INITIAL", false));
        makePickupWindowNow(id);
        handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        var requested = orders.earlyReturnRefund(driver, id, UUID.randomUUID());
        assertEquals("110.00", requested.originalRentAmount());
        assertEquals("30.00", requested.rentAmount());
        assertEquals("80.00", requested.refundAmount());
        handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(200, "正常", List.of()));
        settlements.settle(admin, id, UUID.randomUUID());
        assertEquals("USED", db.queryForObject(
                "SELECT status FROM order_point_redemption WHERE order_id=?", String.class, id));
        assertEquals(0, wallet.available(userId));
        assertEquals(0, members.points(driver).total());
    }

    @Test
    void licenseRequirementFollowsVehicleGearboxForQuotePaymentAndCheckout() {
        long driverId = Long.parseLong(driver.id());
        clearInvocations(licenses);
        var autoQuote = orders.quote(new Dates(carId, startAt, endAt), driverId);
        verify(licenses, atLeastOnce()).eligibility(anyLong(), any(), any(), eq("C2"));

        db.update("UPDATE vehicle SET gearbox='MANUAL' WHERE id=?", car);
        clearInvocations(licenses);
        orders.quote(new Dates(carId, startAt, endAt), driverId);
        verify(licenses, atLeastOnce()).eligibility(anyLong(), any(), any(), eq("C1"));
        db.update("UPDATE vehicle SET gearbox='AUTO' WHERE id=?", car);

        long id = Long.parseLong(orders.book(driver, UUID.randomUUID(),
                new Booking(carId, startAt, endAt, autoQuote.quoteFingerprint(), 1L, 1L, null)).id());
        orders.decide(id, admin, UUID.randomUUID(),
                new com.driveflow.modules.order.OrderData.Review(Decision.APPROVE, null));
        makePickupWindowNow(id);
        clearInvocations(licenses);
        payments.pay(driver, id, new Pay("INITIAL", false));
        verify(licenses, atLeastOnce()).eligibility(anyLong(), any(), any(), eq("C2"));
        clearInvocations(licenses);
        handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        verify(licenses, atLeastOnce()).eligibility(anyLong(), any(), any(), eq("C2"));
    }

    @Test
    void operatorCanPickUpTwoHoursEarlyButNotBeforeTheWindow() {
        long id = approvedTimedOrder(startAt, endAt);
        payments.pay(driver, id, new Pay("INITIAL", false));
        LocalDate today = ZonedDateTime.now(ZONE).toLocalDate();
        Instant now = Instant.now();
        Instant tooEarlyStart = now.plusSeconds(7200 + 120);
        db.update("UPDATE rental_order SET start_at=?,end_at=?,start_date=?,end_date=? WHERE id=?",
                Timestamp.from(tooEarlyStart), Timestamp.from(tooEarlyStart.plusSeconds(18000)), today, today, id);
        var denied = assertThrows(ResponseStatusException.class,
                () -> handovers.checkout(admin, id, UUID.randomUUID(),
                        new HandoverInput(100, "正常", List.of())));
        assertEquals("INVALID_STATE", denied.getReason());
        assertEquals(APPROVED, orders.detail(id, driver, false).status());

        Instant earlyStart = now.plusSeconds(3600);
        db.update("UPDATE rental_order SET start_at=?,end_at=? WHERE id=?",
                Timestamp.from(earlyStart), Timestamp.from(earlyStart.plusSeconds(18000)), id);
        var out = handovers.checkout(admin, id, UUID.randomUUID(),
                new HandoverInput(100, "正常", List.of()));
        assertEquals(RENTING, out.status());
    }

    @Test
    void earlyPickupCannotTakeVehicleFromEarlierUnfinishedReservation() {
        OffsetDateTime earlierEnd = startAt.plusHours(2);
        OffsetDateTime laterStart = earlierEnd.plusMinutes(30);
        long earlier = approvedTimedOrder(startAt, earlierEnd);
        long later = approvedTimedOrder(laterStart, laterStart.plusHours(5));
        payments.pay(driver, later, new Pay("INITIAL", false));
        Instant now = Instant.now();
        LocalDate today = ZonedDateTime.now(ZONE).toLocalDate();
        db.update("UPDATE rental_order SET start_at=?,end_at=? WHERE id=?",
                Timestamp.from(now.minusSeconds(3600)), Timestamp.from(now.plusSeconds(1800)), earlier);
        db.update("UPDATE rental_order SET start_at=?,end_at=?,start_date=?,end_date=? WHERE id=?",
                Timestamp.from(now.plusSeconds(3600)), Timestamp.from(now.plusSeconds(21600)), today, today, later);
        var denied = assertThrows(ResponseStatusException.class,
                () -> handovers.checkout(admin, later, UUID.randomUUID(),
                        new HandoverInput(100, "正常", List.of())));
        assertEquals("INVALID_STATE", denied.getReason());
        assertEquals(APPROVED, orders.detail(later, driver, false).status());
    }

    @Test
    void newNaturalDayAndTimedOrdersBothEnforceLicenseAtCheckout() {
        long driverId = Long.parseLong(driver.id());
        // 提交预约时也校验驾驶资格：预约阶段沿用 setup 的合格桩构造新单，交车前再切回真实服务。

        LocalDate today = ZonedDateTime.now(ZONE).toLocalDate();
        var naturalQuote = orders.quote(new Dates(carId, today, today.plusDays(1)), driverId);
        long naturalId = Long.parseLong(orders.book(driver, UUID.randomUUID(),
                new Booking(carId, today, today.plusDays(1), naturalQuote.quoteFingerprint())).id());
        orders.decide(naturalId, admin, UUID.randomUUID(),
                new com.driveflow.modules.order.OrderData.Review(Decision.APPROVE, null));
        assertEquals(Boolean.FALSE, db.queryForObject(
                "SELECT license_check_exempt FROM rental_order WHERE id=?", Boolean.class, naturalId));

        OffsetDateTime timedStart = day.plusDays(5).atTime(10, 0).atZone(ZONE).toOffsetDateTime();
        OffsetDateTime timedEnd = day.plusDays(5).atTime(15, 0).atZone(ZONE).toOffsetDateTime();
        // 分时预约先通过资格校验，再模拟取车前资格失效。
        doReturn(new DriverLicenseData.Eligibility("ELIGIBLE", true, false, "C1", today.plusYears(1)))
                .when(licenses).eligibility(anyLong(), any(), any(), anyString());
        long timedId = approvedTimedOrder(timedStart, timedEnd);
        org.mockito.Mockito.doCallRealMethod().when(licenses).eligibility(anyLong(), any(), any(), anyString());
        makePickupWindowNow(timedId);
        // 走真实 DriverLicenseService：该测试账号没有审核通过的驾驶证。
        org.mockito.Mockito.doCallRealMethod().when(licenses).eligibility(anyLong(), any(), any(), anyString());
        var deniedNatural = assertThrows(ResponseStatusException.class,
                () -> handovers.checkout(admin, naturalId, UUID.randomUUID(),
                        new HandoverInput(100, "正常", List.of())));
        assertEquals("LICENSE_REQUIRED", deniedNatural.getReason());
        assertEquals(APPROVED, orders.detail(naturalId, driver, false).status());
        var deniedTimed = assertThrows(ResponseStatusException.class,
                () -> handovers.checkout(admin, timedId, UUID.randomUUID(),
                        new HandoverInput(100, "正常", List.of())));
        assertEquals("LICENSE_REQUIRED", deniedTimed.getReason());
        assertEquals(APPROVED, orders.detail(timedId, driver, false).status());

        doReturn(new DriverLicenseData.Eligibility("ELIGIBLE", true, false, "C1", today.plusYears(1)))
                .when(licenses).eligibility(anyLong(), any(), any(), anyString());
        assertEquals("PAYMENT_REQUIRED", assertThrows(ResponseStatusException.class,
                () -> handovers.checkout(admin, naturalId, UUID.randomUUID(),
                        new HandoverInput(100, "正常", List.of()))).getReason());
        payments.pay(driver, naturalId, new Pay("INITIAL", false));
        var naturalOut = handovers.checkout(admin, naturalId, UUID.randomUUID(),
                new HandoverInput(100, "正常", List.of()));
        assertEquals(RENTING, naturalOut.status());
        assertEquals(APPROVED, orders.detail(timedId, driver, false).status(),
                "自然日单成功后不应改变另一笔未通过资格校验的时分单");
    }

    @Test
    void migratedNaturalDayOrderRemainsQueryableAndCheckoutAllowedWithoutLicense() {
        LocalDate today = ZonedDateTime.now(ZONE).toLocalDate();
        // 新单提交预约时已校验驾驶资格：预约阶段沿用 setup 的合格桩构造夹具。
        var quote = orders.quote(new Dates(carId, today, today.plusDays(1)), Long.valueOf(driver.id()));
        long id = Long.parseLong(orders.book(driver, UUID.randomUUID(),
                new Booking(carId, today, today.plusDays(1), quote.quoteFingerprint())).id());
        orders.decide(id, admin, UUID.randomUUID(),
                new com.driveflow.modules.order.OrderData.Review(Decision.APPROVE, null));
        // 模拟 V27 迁移已给迁移前的历史自然日单打上兼容标记。
        db.update("UPDATE rental_order SET license_check_exempt=TRUE,legacy_cashier=TRUE WHERE id=?", id);
        // 交车前切回真实资格：该测试账号没有审核通过的驾驶证，但历史豁免单仍可交车。
        org.mockito.Mockito.doCallRealMethod().when(licenses).eligibility(anyLong(), any(), any(), anyString());
        assertEquals(APPROVED, orders.detail(id, driver, false).status());
        assertTrue(orders.list(driver, false, null, null, 1, 100).items().stream()
                .anyMatch(order -> order.id().equals(String.valueOf(id))));
        var out = handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        assertEquals(RENTING, out.status());
        var returned = handovers.returnCar(admin, id, UUID.randomUUID(),
                new HandoverInput(300, "正常", List.of()));
        assertEquals(RETURNED, returned.status());
    }

    @Test
    void paymentQrSessionsExpireRefreshAndBindChannel() {
        long id = approvedTimedOrder(startAt, endAt);
        var detail = orders.detail(id, driver, false);
        int version = detail.orderVersion();
        var first = payments.createSession(driver, id,
                new com.driveflow.modules.settlement.PaymentData.SessionInput("INITIAL", "WECHAT", version, null));
        assertEquals("PENDING", first.status());
        assertEquals("WECHAT", first.channel());
        assertEquals(detail.total(), first.amount());
        assertTrue(first.qrPayload().startsWith("weixin://"));
        assertTrue(first.remainingSeconds() > 0 && first.remainingSeconds() <= 600);

        var second = payments.createSession(driver, id,
                new com.driveflow.modules.settlement.PaymentData.SessionInput("INITIAL", "ALIPAY", version, null));
        assertNotEquals(first.id(), second.id());
        assertEquals("CANCELLED", db.queryForObject(
                "SELECT status FROM payment_session WHERE id=?", String.class, first.id()));
        var stale = assertThrows(ResponseStatusException.class, () -> payments.pay(driver, id,
                new Pay("INITIAL", false, null, version, "WECHAT", first.id())));
        assertEquals("PAYMENT_SESSION_INVALID", stale.getReason());

        db.update("UPDATE payment_session SET expires_at=? WHERE id=?",
                Timestamp.from(Instant.now().minusSeconds(1)), second.id());
        var expired = assertThrows(ResponseStatusException.class, () -> payments.pay(driver, id,
                new Pay("INITIAL", false, null, version, "ALIPAY", second.id())));
        assertEquals("PAYMENT_QR_EXPIRED", expired.getReason());

        var third = payments.createSession(driver, id,
                new com.driveflow.modules.settlement.PaymentData.SessionInput("INITIAL", "UNIONPAY", version, null));
        assertEquals("CANCELLED", db.queryForObject(
                "SELECT status FROM payment_session WHERE id=?", String.class, second.id()));
        var paid = payments.pay(driver, id,
                new Pay("INITIAL", false, null, version, "UNIONPAY", third.id()));
        assertEquals("0.00", paid.due());
        assertTrue(paid.entries().stream().anyMatch(e -> "PAY".equals(e.kind()) && "UNIONPAY".equals(e.channel())));
        assertEquals("PAID", db.queryForObject(
                "SELECT status FROM payment_session WHERE id=?", String.class, third.id()));
        assertNotNull(db.queryForObject(
                "SELECT payment_entry_id FROM payment_session WHERE id=?", Long.class, third.id()));
    }

    @Test
    void earlyReturnRefundRecalculatesActualRentAndSettlesRefund() {
        long id = approvedTimedOrder(startAt, endAt);
        payments.pay(driver, id, new Pay("INITIAL", false));
        makePickupWindowNow(id);
        handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        var requested = orders.earlyReturnRefund(driver, id, UUID.randomUUID());
        assertEquals(true, requested.requested());
        assertEquals(false, requested.applied());
        assertEquals("120.00", requested.originalRentAmount());
        assertEquals("40.00", requested.rentAmount());
        assertEquals("80.00", requested.refundAmount());

        var returned = handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(200, "正常", List.of()));
        assertEquals("40.00", returned.total());
        var ledger = payments.ledger(driver, id);
        assertEquals("40.00", ledger.payable());
        assertEquals("80.00", ledger.refundable());
        var settled = settlements.settle(admin, id, UUID.randomUUID());
        assertEquals(SETTLED, settled.status());
        assertEquals("40.00", settled.settlement().paidAmount());
        var refunded = payments.ledger(driver, id);
        assertEquals("0.00", refunded.refundable());
        assertEquals("40.00", refunded.netPaid());
        assertEquals(1, refunded.entries().stream().filter(e -> "REFUND".equals(e.kind()) && "80.00".equals(e.amount()))
                .count());
    }

    @Test
    void returnedOrderCanApplyEarlyReturnRefundBeforeSettlement() {
        long id = approvedTimedOrder(startAt, endAt);
        payments.pay(driver, id, new Pay("INITIAL", false));
        makePickupWindowNow(id);
        handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        var returned = handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(200, "正常", List.of()));
        assertEquals("120.00", returned.total());
        var applied = orders.earlyReturnRefund(driver, id, UUID.randomUUID());
        assertEquals(true, applied.applied());
        assertEquals("40.00", applied.rentAmount());
        assertEquals("80.00", applied.refundAmount());
        assertEquals("40.00", payments.ledger(driver, id).payable());
        var again = orders.earlyReturnRefund(driver, id, UUID.randomUUID());
        assertEquals("80.00", again.refundAmount());
        assertEquals("40.00", again.rentAmount());
        assertEquals("40.00", payments.ledger(driver, id).payable());
    }

    @Test
    void fullyDiscountedZeroOrderSettlesAndReleasesDeposits() {
        db.update("INSERT INTO coupon_rule(code,name,kind,value,min_spend) VALUES (?,?,'AMOUNT',9999,0)", tag, tag);
        coupons.claim(driver, tag);
        LocalDate today = LocalDate.now(ZONE);
        var quoted = new Dates(carId, today, today.plusDays(1), null, null, 1L, 1L, null, tag, null);
        var quote = orders.quote(quoted, Long.valueOf(driver.id()));
        assertEquals("0.00", quote.total());
        var order = orders.book(driver, UUID.randomUUID(), new Booking(carId, today, today.plusDays(1),
                null, null, quote.quoteFingerprint(), 1L, 1L, null, tag, null));
        long id = Long.parseLong(order.id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));

        // 零元首付不产生 PAY 流水，但两类押金照常冻结；这仍是新收银台订单，不能落到旧线下收款口径。
        var paid = payments.pay(driver, id, new Pay("INITIAL", false));
        assertEquals("0.00", paid.netPaid());
        assertEquals("2500.00", paid.depositAmount());
        handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(200, "正常", List.of()));

        var settled = settlements.settle(admin, id, UUID.randomUUID());
        assertEquals(SETTLED, settled.status());
        assertEquals("0.00", settled.settlement().paidAmount());
        assertEquals("RELEASED", payments.ledger(driver, id).depositStatus());
    }

    @Test
    void timedOrderPaysDepositThenOverdueBalanceThenSettlesAndReleasesDeposits() {
        long id = approvedTimedOrder(startAt, endAt);
        // 未付款、未冻结押金：交车被拒（A2 交车前条件），此时真实 payment_entry 表已存在。
        makePickupWindowNow(id);
        var unpaid = assertThrows(ResponseStatusException.class,
                () -> handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of())));
        assertEquals("PAYMENT_REQUIRED", unpaid.getReason());

        // 首次付款：租金 120（尾段 5h×20=100 + 整备 20）；冻结车辆押金 2000 + 违章押金 500。
        var paid = payments.pay(driver, id, new Pay("INITIAL", false));
        assertEquals("120.00", paid.netPaid());
        assertEquals("0.00", paid.due());
        assertEquals("FROZEN", paid.depositStatus());
        assertEquals("2500.00", paid.depositAmount());
        assertEquals(2, paid.deposits().size());
        assertEquals(3, paid.entries().size());

        // 出车成功。
        var out = handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        assertEquals(RENTING, out.status());

        // 模拟实际归还晚于约定时刻 2 小时：扣宽限 30 分钟后 1.5 小时 → 2 个开始小时 × 20 = 40。
        Instant now = Instant.now();
        db.update("UPDATE rental_order SET start_at=?,end_at=?,start_date=?,end_date=? WHERE id=?",
                Timestamp.from(now.minusSeconds(6 * 3600)), Timestamp.from(now.minusSeconds(2 * 3600)),
                LocalDate.now(ZONE), LocalDate.now(ZONE), id);
        var returned = handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(300, "正常", List.of()));
        assertEquals(RETURNED, returned.status());
        assertEquals("40.00", returned.overdueAmount());

        var ledger = payments.ledger(driver, id);
        assertEquals("160.00", ledger.payable());
        assertEquals("120.00", ledger.netPaid());
        assertEquals("40.00", ledger.due());
        // 差额未结清不得确认结算单。
        var blocked = assertThrows(ResponseStatusException.class, () -> settlements.settle(admin, id, UUID.randomUUID()));
        assertEquals("BALANCE_UNPAID", blocked.getReason());
        var topped = payments.pay(driver, id, new Pay("BALANCE", false));
        assertEquals("160.00", topped.netPaid());
        assertEquals("0.00", topped.due());
        var settled = settlements.settle(admin, id, UUID.randomUUID());
        assertEquals(SETTLED, settled.status());
        assertEquals("160.00", settled.settlement().paidAmount());
        var released = payments.ledger(driver, id);
        assertEquals("RELEASED", released.depositStatus());
        assertEquals("0.00", released.depositAmount());
    }

    @Test
    void changeOfReturnStoreAndFrozenOverdueBillCanEachBePaidOnce() {
        long id = approvedTimedOrder(startAt, endAt);
        var initial = payments.ledger(driver, id);
        var target = new Target(startAt.plusDays(1), endAt.plusDays(1), 1L, null, null);
        var preview = changes.quote(driver, id, new OrderChanges.QuoteInput(Kind.MODIFY, target));
        var submitted = changes.submit(driver, id, UUID.randomUUID(),
                new SubmitInput(Kind.MODIFY, target, initial.orderVersion(), preview.proposedQuote().quoteFingerprint(), false));
        changes.decide(admin, id, submitted.id(), UUID.randomUUID(), new OrderChanges.Review(Decision.APPROVE, null));
        assertEquals("ORDER_VERSION_CHANGED", assertThrows(ResponseStatusException.class,
                () -> payments.pay(driver, id, new Pay("INITIAL", false, null, initial.orderVersion()))).getReason());
        assertTrue(payments.ledger(driver, id).entries().isEmpty());
        payments.pay(driver, id, new Pay("INITIAL", false, null, initial.orderVersion() + 1));
        makePickupWindowNow(id);
        handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));

        db.update("INSERT INTO store(city,name,address,phone) VALUES ('北京',?,'测试路','010-00000001')", tag);
        alternateStore = db.queryForObject("SELECT id FROM store WHERE name=?", Long.class, tag);
        db.update("INSERT INTO store_time_slot(store_id,start_hour) VALUES (?,10)", alternateStore);
        assertEquals("EXTEND_FIRST", assertThrows(ResponseStatusException.class, () ->
                returns.submit(driver, id, UUID.randomUUID(), new ReturnAppointments.Request(alternateStore, day, 10, false, "", BigDecimal.ZERO, null))).getReason());
        db.update("UPDATE rental_order SET end_at=?,end_date=? WHERE id=?", Timestamp.from(endAt.toInstant()), day, id);
        var fee = new BigDecimal(returns.slots(driver, id, alternateStore, day).data().fee());
        returns.submit(driver, id, UUID.randomUUID(), new ReturnAppointments.Request(alternateStore, day, 10, false, "", fee, null));
        long appointment = db.queryForObject("SELECT id FROM return_appointment WHERE order_id=?", Long.class, id);
        returns.decide(admin, id, appointment, UUID.randomUUID(), new Review(Decision.APPROVE, null));
        assertEquals(fee.toPlainString(), payments.ledger(driver, id).due());
        var rentalPayment = payments.pay(driver, id, new Pay("BALANCE", false));
        assertEquals("0.00", rentalPayment.due());
        assertEquals(rentalPayment.entries(), payments.pay(driver, id, new Pay("BALANCE", false)).entries());

        Instant now = Instant.now();
        db.update("UPDATE rental_order SET start_at=?,end_at=?,start_date=?,end_date=? WHERE id=?",
                Timestamp.from(now.minusSeconds(6 * 3600)), Timestamp.from(now.minusSeconds(2 * 3600)),
                LocalDate.now(ZONE), LocalDate.now(ZONE), id);
        handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(300, "正常", List.of()));
        var finalBill = payments.ledger(driver, id);
        assertEquals("40.00", finalBill.due());
        var finalPayment = payments.pay(driver, id, new Pay("BALANCE", false, finalBill.billNo()));
        assertEquals("0.00", finalPayment.due());
        assertEquals(2, finalPayment.entries().stream().filter(entry -> entry.kind().equals("SUPPLEMENT")).count());
        assertEquals(finalPayment.entries(), payments.pay(driver, id, new Pay("BALANCE", false, finalBill.billNo())).entries());
        assertEquals(SETTLED, settlements.settle(admin, id, UUID.randomUUID()).status());
    }

    @Test
    void cancelPaidTimedOrderRefundsAndReleasesBothDeposits() {
        long id = approvedTimedOrder(startAt, endAt);
        payments.pay(driver, id, new Pay("INITIAL", false));
        var cancelled = orders.cancel(id, driver, false, UUID.randomUUID(), new Cancellation("行程有变"));
        assertEquals(CANCELLED, cancelled.status());
        var ledger = payments.ledger(driver, id);
        assertEquals("0.00", ledger.netPaid());
        assertEquals("RELEASED", ledger.depositStatus());
        assertEquals("0.00", ledger.depositAmount());
        assertEquals(1, ledger.entries().stream().filter(e -> e.kind().equals("REFUND") && e.status().equals("SUCCESS")).count());
        assertEquals(2, ledger.entries().stream().filter(e -> e.kind().equals("RELEASE") && e.status().equals("SUCCESS")).count());
    }

    @Test
    void depositWaiverMatchesTheOrderChangeAndCashier() {
        doReturn(new DriverLicenseData.Eligibility("ELIGIBLE", true, true, "C1", day.plusYears(1)))
                .when(licenses).eligibility(anyLong(), any(), any(), anyString());
        long id = approvedTimedOrder(startAt, endAt);
        assertEquals("500.00", orders.detail(id, driver, false).quote().deposit());
        var target = new Target(startAt, endAt.plusMinutes(30), 1L, null, null);
        var changed = changes.quote(driver, id, new OrderChanges.QuoteInput(Kind.MODIFY, target));
        assertEquals("500.00", changed.proposedQuote().deposit());
        assertEquals("500.00", payments.pay(driver, id, new Pay("INITIAL", false)).depositAmount());
    }

    @Test
    void concurrentCancellationNeverLeavesAChargeOrHeldDeposit() throws Exception {
        long id = approvedTimedOrder(startAt, endAt);
        var gate = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var payment = pool.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                try {
                    payments.pay(driver, id, new Pay("INITIAL", false));
                    return true;
                } catch (ResponseStatusException failure) {
                    assertEquals("INVALID_STATE", failure.getReason());
                    return false;
                }
            });
            var cancel = pool.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return orders.cancel(id, driver, false, UUID.randomUUID(), new Cancellation("计划有变"));
            });
            boolean wasPaid = payment.get(20, TimeUnit.SECONDS);
            assertEquals(CANCELLED, cancel.get(20, TimeUnit.SECONDS).status());
            var ledger = payments.ledger(driver, id);
            assertEquals("0.00", ledger.netPaid());
            assertEquals("0.00", ledger.depositAmount());
            assertEquals(wasPaid ? 1L : 0L, ledger.entries().stream().filter(e -> e.kind().equals("REFUND")).count());
            assertEquals(wasPaid ? 2L : 0L, ledger.entries().stream().filter(e -> e.kind().equals("RELEASE")).count());
        } finally {
            pool.shutdownNow();
        }
    }

    private Booking couponBooking(OffsetDateTime from, OffsetDateTime to) {
        var quote = orders.quote(new Dates(carId, null, null, from, to, 1L, 1L, null, tag), Long.valueOf(driver.id()));
        assertEquals("90.00", quote.total());
        return new Booking(carId, null, null, from, to, quote.quoteFingerprint(), 1L, 1L, null, tag);
    }

    @Test
    void orderSnapshotsProtectionPackageAndCouponFromTheSameQuote() {
        db.update("INSERT INTO rental_package(code,name,min_days,discount_rate) VALUES (?,?,7,0.9800)", tag, tag);
        db.update("INSERT INTO coupon_rule(code,name,kind,value,min_spend) VALUES (?,?,'AMOUNT',30,80)", tag, tag);
        Long planId = db.queryForObject("SELECT MAX(id) FROM protection_plan_version WHERE code='PREMIUM' AND retired_at IS NULL",
                Long.class);
        if (planId == null) {
            db.update("""
                    INSERT INTO protection_plan_version(code,name,version_no,daily_fee,deductible,terms,publisher_id)
                    SELECT 'PREMIUM','优享保障',COALESCE(MAX(version_no),0)+1,50,500,'优享测试条款',?
                      FROM protection_plan_version WHERE code='PREMIUM'
                    """, admin.id());
            planId = db.queryForObject("SELECT id FROM protection_plan_version WHERE publisher_id=?", Long.class, admin.id());
        }
        coupons.claim(driver, tag);
        var to = startAt.plusDays(7);
        var request = new Dates(carId, null, null, startAt, to, 1L, 1L, planId, tag, tag);
        var preview = orders.quote(request, Long.valueOf(driver.id()));
        assertEquals(planId, preview.protectionPlanId());
        assertEquals(tag, preview.packageTerms().code());
        assertTrue(preview.items().stream().anyMatch(item -> item.code().equals("PACKAGE_DISCOUNT")));
        assertTrue(preview.items().stream().anyMatch(item -> item.code().equals("COUPON_DISCOUNT")));
        var booking = new Booking(carId, null, null, startAt, to, preview.quoteFingerprint(), 1L, 1L, planId, tag, tag);

        db.update("UPDATE rental_package SET discount_rate=0.9600 WHERE code=?", tag);
        var changed = assertThrows(OrderService.PriceChanged.class, () -> orders.book(driver, UUID.randomUUID(), booking));
        assertEquals("AVAILABLE", coupons.myCoupons(driver).get(0).status());
        var current = orders.quote(request, Long.valueOf(driver.id()));
        assertEquals(current, changed.quote);
        var order = orders.book(driver, UUID.randomUUID(),
                new Booking(carId, null, null, startAt, to, current.quoteFingerprint(), 1L, 1L, planId, tag, tag));
        long id = Long.parseLong(order.id());
        var detail = orders.detail(id, driver, false);
        assertEquals(current, detail.quote());
        assertEquals("HELD", coupons.myCoupons(driver).get(0).status());

        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));
        db.update("UPDATE rental_package SET active=FALSE WHERE code=?", tag);
        var target = new Target(startAt.plusDays(1), to.plusDays(1), 1L, null, planId);
        var modified = changes.quote(driver, id, new OrderChanges.QuoteInput(Kind.MODIFY, target));
        assertEquals(current.packageTerms(), modified.proposedQuote().packageTerms());
        var shortened = new Target(startAt, to.minusDays(1), 1L, null, planId);
        assertEquals("CHANGE_PACKAGE_NOT_ELIGIBLE", assertThrows(ResponseStatusException.class, () ->
                changes.quote(driver, id, new OrderChanges.QuoteInput(Kind.MODIFY, shortened))).getReason());
    }

    @Test
    void oneCouponCannotBeBookedTwiceAndIsReturnedThenRedeemedAtSettlement() throws Exception {
        db.update("INSERT INTO coupon_rule(code,name,kind,value,min_spend) VALUES (?,?,'AMOUNT',30,80)", tag, tag);
        coupons.claim(driver, tag);
        var other = account("USER", "other");
        var days = new Dates(carId, null, null, startAt, endAt, 1L, 1L, null, tag);
        assertEquals("COUPON_NOT_ELIGIBLE", assertThrows(ResponseStatusException.class,
                () -> orders.quote(days, Long.valueOf(other.id()))).getReason());

        var first = couponBooking(startAt, endAt);
        var second = couponBooking(startAt.plusDays(1), endAt.plusDays(1));
        var gate = new CyclicBarrier(2);
        List<Order> booked = new java.util.ArrayList<>();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var futures = List.of(first, second).stream().map(input -> pool.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                try {
                    return orders.book(driver, UUID.randomUUID(), input);
                } catch (ResponseStatusException failure) {
                    assertTrue(List.of("COUPON_NOT_AVAILABLE", "COUPON_NOT_ELIGIBLE").contains(failure.getReason()));
                    return null;
                }
            })).toList();
            for (var future : futures) {
                Order order = future.get(20, TimeUnit.SECONDS);
                if (order != null) booked.add(order);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, booked.size());
        long heldId = Long.parseLong(booked.get(0).id());
        assertEquals("HELD", coupons.myCoupons(driver).get(0).status());
        assertEquals(tag, orders.detail(heldId, driver, false).couponCode());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM rental_order WHERE vehicle_id=?", Integer.class, car));
        orders.cancel(heldId, driver, false, UUID.randomUUID(), new Cancellation("重新预订"));
        assertEquals("AVAILABLE", coupons.myCoupons(driver).get(0).status());

        long id = Long.parseLong(orders.book(driver, UUID.randomUUID(), first).id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));
        var newEnd = endAt.plusMinutes(30);
        var target = new Target(startAt, newEnd, 1L, null, null);
        var preview = changes.quote(driver, id, new OrderChanges.QuoteInput(Kind.MODIFY, target));
        assertEquals("110.00", preview.proposedPayable());
        assertEquals(1L, preview.proposedQuote().items().stream().filter(i -> i.code().equals("COUPON_DISCOUNT")).count());
        makePickupWindowNow(id);
        assertEquals("90.00", payments.pay(driver, id, new Pay("INITIAL", false)).netPaid());
        handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(200, "正常", List.of()));
        assertEquals(SETTLED, settlements.settle(admin, id, UUID.randomUUID()).status());
        assertEquals("USED", coupons.myCoupons(driver).get(0).status());
    }

    @Test
    void modifiedPaidOrderRecordsSupplementThroughPaymentPort() {
        long id = approvedTimedOrder(startAt, endAt);
        payments.pay(driver, id, new Pay("INITIAL", false));
        // 改到同日 17:30 归还：尾段 7.5h 开始小时 8 × 20 = 160 + 整备 20 = 180，差额 60。
        var newEnd = day.atTime(17, 30).atZone(ZONE).toOffsetDateTime();
        var target = new Target(startAt, newEnd, 1L, null, null);
        var qv = changes.quote(driver, id, new OrderChanges.QuoteInput(Kind.MODIFY, target));
        assertEquals("60.00", qv.delta());
        changes.submit(driver, id, UUID.randomUUID(),
                new SubmitInput(Kind.MODIFY, target, 1, qv.proposedQuote().quoteFingerprint(), false));
        var pending = changes.list(driver, id).stream().filter(c -> c.status().equals("PENDING")).findFirst().orElseThrow();
        assertEquals("CHANGE_PAYMENT_FAILED", assertThrows(ResponseStatusException.class,
                () -> changes.decide(admin, id, pending.id(), UUID.randomUUID(),
                        new OrderChanges.Review(Decision.APPROVE, null, true))).getReason());
        assertEquals(endAt, orders.detail(id, driver, false).endAt());
        assertEquals("120.00", payments.ledger(driver, id).netPaid());
        changes.decide(admin, id, pending.id(), UUID.randomUUID(), new OrderChanges.Review(Decision.APPROVE, null));
        var ledger = payments.ledger(driver, id);
        assertEquals("180.00", ledger.netPaid());
        assertEquals("180.00", ledger.payable());
        assertEquals("0.00", ledger.due());
    }

    @Test
    void renewalDifferenceStaysPayableUntilUserTopsUpEvenAfterReturn() {
        long id = approvedTimedOrder(startAt, endAt);
        payments.pay(driver, id, new Pay("INITIAL", false));
        // 将订单切到在租并写入出车交接，验证续租审批、还车与结算之间的收款时点。
        db.update("UPDATE rental_order SET status='RENTING' WHERE id=?", id);
        db.update("""
                INSERT INTO handover(order_id,kind,operator_id,occurred_at,mileage_km,condition_note,
                                     model_snapshot,store_id,energy_level,accepted_at)
                VALUES (?,'OUT',?,NOW(3),100,'正常','S7',1,'100%',NOW(3))
                """, id, Long.parseLong(admin.id()));
        var newEnd = endAt.plusHours(2);
        var target = new Target(null, newEnd, null, null, null);
        var preview = changes.quote(driver, id, new OrderChanges.QuoteInput(Kind.EXTEND, target));
        assertEquals("40.00", preview.delta());
        changes.submit(driver, id, UUID.randomUUID(),
                new SubmitInput(Kind.EXTEND, target, 1, preview.proposedQuote().quoteFingerprint(), false));
        var pending = changes.list(driver, id).stream().filter(c -> c.status().equals("PENDING")).findFirst().orElseThrow();
        changes.decide(admin, id, pending.id(), UUID.randomUUID(), new OrderChanges.Review(Decision.APPROVE, null));

        // 续租生效但审批时不自动补扣；在租期间收银台显示待补款。
        var extended = orders.detail(id, driver, false);
        assertEquals(RENTING, extended.status());
        assertEquals(newEnd.toInstant(), extended.endAt().toInstant());
        var rentLedger = payments.ledger(driver, id);
        assertEquals("160.00", rentLedger.payable());
        assertEquals("120.00", rentLedger.netPaid());
        assertEquals("40.00", rentLedger.due());
        assertTrue(rentLedger.entries().stream().noneMatch(entry -> entry.kind().equals("SUPPLEMENT")));

        // 用户选择还车时再补款：未补款前结算被阻止，补款后才能确认结算并解押。
        handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        assertEquals(RETURNED, orders.detail(id, driver, false).status());
        var returnedBill = payments.ledger(driver, id);
        assertEquals("40.00", returnedBill.due());
        assertEquals("BALANCE_UNPAID", assertThrows(ResponseStatusException.class,
                () -> settlements.settle(admin, id, UUID.randomUUID())).getReason());
        assertEquals(RETURNED, orders.detail(id, driver, false).status());

        var topped = payments.pay(driver, id, new Pay("BALANCE", false, returnedBill.billNo()));
        assertEquals("0.00", topped.due());
        assertEquals("160.00", topped.netPaid());
        assertEquals(1, topped.entries().stream().filter(entry -> entry.kind().equals("SUPPLEMENT")).count());
        assertEquals(SETTLED, settlements.settle(admin, id, UUID.randomUUID()).status());
        assertEquals("RELEASED", payments.ledger(driver, id).depositStatus());
    }

    @Test
    void overpaidSettlementRefundsAutomaticallyAndSimulatedFailuresCanBeRetried() {
        long id = approvedTimedOrder(startAt, endAt);
        payments.pay(driver, id, new Pay("INITIAL", false));
        makePickupWindowNow(id);
        handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(300, "正常", List.of()));
        // 模拟最终应付低于已付：应付 100，净已付 120 → 应退 20。
        db.update("UPDATE rental_order SET rent_amount=? WHERE id=?", new BigDecimal("100.00"), id);
        var settled = settlements.settle(admin, id, UUID.randomUUID(), true, true);
        assertEquals(SETTLED, settled.status());
        var ledger = payments.ledger(driver, id);
        assertEquals("20.00", ledger.refundable());
        assertEquals("RELEASE_FAILED", ledger.depositStatus());
        long refundId = db.queryForObject("SELECT id FROM payment_entry WHERE order_id=? AND kind='REFUND' AND status='FAILED'", Long.class, id);
        assertEquals("模拟退款失败", db.queryForObject("SELECT failure_reason FROM payment_entry WHERE id=?", String.class, refundId));
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM payment_entry WHERE order_id=? AND kind='RELEASE' AND status='FAILED'", Integer.class, id));
        var retried = payments.retry(admin, id, refundId);
        assertEquals("0.00", retried.refundable());
        for (Long releaseId : db.queryForList("SELECT id FROM payment_entry WHERE order_id=? AND kind='RELEASE' AND status='FAILED'", Long.class, id)) {
            payments.retry(admin, id, releaseId);
        }
        var done = payments.ledger(driver, id);
        assertEquals("0.00", done.refundable());
        assertEquals("100.00", done.netPaid());
        assertEquals("RELEASED", done.depositStatus());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM payment_entry WHERE order_id=? AND kind='REFUND'", Integer.class, id));
        // 已结算后重复结算不会重复退款。
        assertThrows(ResponseStatusException.class, () -> settlements.settle(admin, id, UUID.randomUUID()));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM payment_entry WHERE order_id=? AND kind='REFUND'", Integer.class, id));
    }

    @Test
    void settleHttpOptionsBillNoAndConcurrencyOnlyOneSettlement() throws Exception {
        long id = approvedTimedOrder(startAt, endAt);
        payments.pay(driver, id, new Pay("INITIAL", false));
        makePickupWindowNow(id);
        handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(300, "正常", List.of()));
        String billNo = db.queryForObject("SELECT bill_no FROM rental_order WHERE id=?", String.class, id);
        assertNotNull(billNo);
        assertTrue(billNo.startsWith("BILL-"));
        assertNotNull(db.queryForObject("SELECT final_bill_snapshot->>'$.receivable' FROM rental_order WHERE id=?", String.class, id));
        db.update("UPDATE rental_order SET rent_amount=? WHERE id=?", new BigDecimal("100.00"), id);
        var adminAuth = authentication(UsernamePasswordAuthenticationToken.authenticated(admin, null,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        http.perform(post("/api/v1/admin/orders/" + id + "/settle").with(adminAuth)
                        .header("Idempotency-Key", UUID.randomUUID().toString()).contentType("application/json")
                        .content("{\"simulateRefundFailure\":true,\"simulateReleaseFailure\":true}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SETTLED"));
        long refundId = db.queryForObject("SELECT id FROM payment_entry WHERE order_id=? AND kind='REFUND' AND status='FAILED'", Long.class, id);
        assertEquals(billNo, db.queryForObject("SELECT bill_no FROM payment_entry WHERE id=?", String.class, refundId));
        var driverAuth = authentication(UsernamePasswordAuthenticationToken.authenticated(driver, null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        // 普通用户无权调用结算/重试接口。
        http.perform(post("/api/v1/admin/orders/" + id + "/settle").with(driverAuth)
                        .header("Idempotency-Key", UUID.randomUUID().toString())).andExpect(status().isForbidden());
        http.perform(post("/api/v1/admin/orders/" + id + "/ledger/" + refundId + "/retry").with(driverAuth)
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isForbidden());
        http.perform(post("/api/v1/admin/orders/" + id + "/ledger/" + refundId + "/retry").with(adminAuth)
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isOk());
        http.perform(get("/api/v1/orders/" + id + "/ledger").with(driverAuth)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.billNo").value(billNo))
                .andExpect(jsonPath("$.data.refundable").value("0.00"));

        // 并发结算：同一订单只能生成一份结算单与一笔超付退款。
        db.update("UPDATE handover SET accepted_at=? WHERE order_id=? AND kind='IN'", Timestamp.from(Instant.now().minusSeconds(3600)), id);
        long raceId = approvedTimedOrder(startAt, endAt);
        payments.pay(driver, raceId, new Pay("INITIAL", false));
        makePickupWindowNow(raceId);
        handovers.checkout(admin, raceId, UUID.randomUUID(), new HandoverInput(100, "正常", List.of()));
        handovers.returnCar(admin, raceId, UUID.randomUUID(), new HandoverInput(300, "正常", List.of()));
        db.update("UPDATE rental_order SET rent_amount=? WHERE id=?", new BigDecimal("100.00"), raceId);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        var barrier = new java.util.concurrent.CyclicBarrier(4);
        var futures = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
        for (int i = 0; i < 4; i++) {
            futures.add(pool.submit(() -> {
                barrier.await();
                try { settlements.settle(admin, raceId, UUID.randomUUID()); return true; }
                catch (RuntimeException e) { return false; }
            }));
        }
        int ok = 0;
        for (var f : futures) if (f.get()) ok++;
        pool.shutdownNow();
        assertEquals(1, ok);
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM settlement WHERE order_id=?", Integer.class, raceId));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM payment_entry WHERE order_id=? AND kind='REFUND'", Integer.class, raceId));
    }

    @Test
    void cancelRefundSimulatedFailureLeavesRetryableEntries() {
        long id = approvedTimedOrder(startAt, endAt);
        payments.pay(driver, id, new Pay("INITIAL", false));
        var cancelled = orders.cancel(id, driver, false, UUID.randomUUID(), new Cancellation("演练退款失败", true));
        assertEquals(CANCELLED, cancelled.status());
        var failed = payments.ledger(driver, id);
        long refundId = db.queryForObject("SELECT id FROM payment_entry WHERE order_id=? AND kind='REFUND' AND status='FAILED'", Long.class, id);
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM payment_entry WHERE order_id=? AND kind='RELEASE' AND status='FAILED'", Integer.class, id));
        payments.retry(admin, id, refundId);
        for (Long rid : db.queryForList("SELECT id FROM payment_entry WHERE order_id=? AND kind='RELEASE' AND status='FAILED'", Long.class, id)) {
            payments.retry(admin, id, rid);
        }
        var done = payments.ledger(driver, id);
        assertEquals("0.00", done.refundable());
        assertEquals("RELEASED", done.depositStatus());
    }

    @Test
    void failedInitialDoesNotSettleChangedPrice() {
        long id = approvedTimedOrder(startAt, endAt);
        var failed = payments.pay(driver, id, new Pay("INITIAL", true));
        var target = new Target(startAt, endAt.plusHours(1), 1L, null, null);
        var preview = changes.quote(driver, id, new OrderChanges.QuoteInput(Kind.MODIFY, target));
        var change = changes.submit(driver, id, UUID.randomUUID(),
                new SubmitInput(Kind.MODIFY, target, failed.orderVersion(), preview.proposedQuote().quoteFingerprint(), false));
        changes.decide(admin, id, change.id(), UUID.randomUUID(), new OrderChanges.Review(Decision.APPROVE, null));
        var paid = payments.pay(driver, id, new Pay("INITIAL", false));
        assertEquals("140.00", paid.netPaid());
        assertEquals(paid.netPaid(), payments.pay(driver, id, new Pay("INITIAL", false)).netPaid());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM payment_entry WHERE order_id=? AND kind='PAY' AND status='FAILED' AND amount=120", Integer.class, id));
        assertEquals(2, paid.deposits().size());
    }

    @Test
    void unauthenticatedDriverCannotReserveTimedVehicle() {
        doReturn(new DriverLicenseData.Eligibility("LICENSE_REQUIRED", false, false, null, null))
                .when(licenses).eligibility(anyLong(), any(), any(), anyString());
        var quote = orders.quote(new Dates(carId, startAt, endAt), Long.valueOf(driver.id()));
        assertEquals("LICENSE_REQUIRED", assertThrows(ResponseStatusException.class, () ->
                orders.book(driver, UUID.randomUUID(), new Booking(carId, startAt, endAt, quote.quoteFingerprint(), 1L, 1L, null))).getReason());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM rental_order WHERE vehicle_id=?", Integer.class, car));
    }
}
