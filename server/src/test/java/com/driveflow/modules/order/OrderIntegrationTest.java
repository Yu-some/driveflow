package com.driveflow.modules.order;

import com.driveflow.modules.order.OrderData.*;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.workflow.ReservationWorkflow;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flowable.engine.HistoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntFunction;

import static com.driveflow.modules.order.OrderStatus.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {"DB_NAME=driveflow_test", "driveflow.demo-enabled=false"})
@AutoConfigureMockMvc
class OrderIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired OrderService orders;
    @MockitoSpyBean Availability calendar;
    @MockitoSpyBean com.driveflow.modules.user.license.DriverLicenseService licenses;
    @Autowired OrderExpiry expiry;
    @Autowired TaskService tasks;
    @Autowired RuntimeService runtime;
    @Autowired HistoryService history;
    @MockitoSpyBean ReservationWorkflow workflow;
    @Autowired TransactionTemplate tx;
    @Autowired MockMvc http;
    @Autowired ObjectMapper json;

    final String tag = UUID.randomUUID().toString().substring(0, 12);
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

    private OffsetDateTime timedStart() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(2)
                .atTime(10, 0).atOffset(ZoneOffset.ofHours(8));
    }

    private Booking timedBooking(OffsetDateTime startAt, OffsetDateTime endAt) {
        var quote = orders.quote(new Dates(String.valueOf(car), startAt, endAt, 1L, 1L, null));
        return new Booking(String.valueOf(car), startAt, endAt, quote.quoteFingerprint(), 1L, 1L, null);
    }

    private Map<String, Object> timedHttpBody(Booking timed) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("vehicleId", timed.vehicleId());
        body.put("startAt", timed.startAt());
        body.put("endAt", timed.endAt());
        body.put("quoteFingerprint", timed.quoteFingerprint());
        body.put("pickupStoreId", timed.pickupStoreId());
        body.put("returnStoreId", timed.returnStoreId());
        body.put("protectionPlanId", timed.protectionPlanId());
        return body;
    }

    @BeforeEach
    void setup() {
        assertEquals("driveflow_test", db.queryForObject("SELECT DATABASE()", String.class));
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
        var start = calendar.today().with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        var dates = new Dates(String.valueOf(car), start, start.plusDays(7));
        var quote = orders.quote(dates);
        assertEquals("1998.00", quote.total());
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
        var ids = db.queryForList("SELECT process_id FROM rental_order WHERE vehicle_id=?", String.class, car);
        for (String id : ids) {
            if (runtime.createProcessInstanceQuery().processInstanceId(id).count() > 0)
                runtime.deleteProcessInstance(id, "test cleanup");
            history.deleteHistoricProcessInstance(id);
        }
        db.update("DELETE n FROM notification n JOIN order_event e ON n.event_id=e.id JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE e FROM order_event e JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE FROM rental_order WHERE vehicle_id=?", car);
        db.update("DELETE FROM vehicle WHERE id=?", car);
        db.update("DELETE FROM pricing_version WHERE publisher_id=?", admin.id());
        db.update("DELETE k FROM idempotency_record k JOIN user_account u ON k.actor_id=u.id WHERE u.username LIKE ?", tag + "%");
        db.update("DELETE FROM user_account WHERE username LIKE ?", tag + "%");
    }

    private int count(String sql, long id) {
        return db.queryForObject("SELECT COUNT(*) FROM " + sql, Integer.class, id);
    }

    private int race(int n, IntFunction<Order> run, String conflict) throws Exception {
        var pool = Executors.newFixedThreadPool(n);
        var start = new CyclicBarrier(n);
        try {
            var results = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < n; i++) {
                int index = i;
                results.add(pool.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    try {
                        run.apply(index);
                        return true;
                    } catch (ResponseStatusException e) {
                        assertEquals(409, e.getStatusCode().value());
                        assertEquals(conflict, e.getReason());
                        return false;
                    }
                }));
            }
            int successes = 0;
            for (var result : results) if (result.get(60, TimeUnit.SECONDS)) successes++;
            return successes;
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(30, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 50, 100, 200})
    void competingReservations(int n) throws Exception {
        var users = new ArrayList<>(List.of(driver, other));
        for (int i = 2; i < n; i++) users.add(account("USER", "u" + i));
        assertEquals(1, race(n, i -> orders.book(users.get(i), UUID.randomUUID(), booking), "VEHICLE_UNAVAILABLE"));
        assertEquals(1, count("rental_order WHERE vehicle_id=?", car));
        var id = db.queryForObject("SELECT id FROM rental_order WHERE vehicle_id=?", Long.class, car);
        assertEquals(1, count("order_event WHERE order_id=?", id));
        assertEquals(1, tasks.createTaskQuery().processInstanceId(orders.requireVisible(id, admin, true).processId()).count());
        System.out.printf("M04 clients=%d success=1 conflicts=%d orders=1 tasks=1 events=1%n", n, n-1);
    }

    @Test
    void bookingRejectionAndRebooking() throws Exception {
        var key = UUID.randomUUID();
        var order = orders.book(driver, key, booking);
        long id = Long.parseLong(order.id());
        var from = booking.startDate();
        assertEquals(Set.of(car), calendar.occupied(List.of(car), from.plusDays(6), from.plusDays(9)));
        assertTrue(calendar.occupied(List.of(car), from.plusDays(7), from.plusDays(8)).isEmpty());
        assertEquals(1, orders.list(driver, false, PENDING, order.orderNo(), 1, 20).total());
        assertEquals(0, orders.list(other, false, null, null, 1, 20).total());
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> orders.detail(id, other, false)).getStatusCode().value());
        assertThrows(ResponseStatusException.class, () -> orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.REJECT, " ")));
        assertTrue(workflow.page(ReservationWorkflow.Scope.PENDING, 1, 100).items().stream().anyMatch(t -> t.orderId().equals(order.id())));
        assertEquals(REJECTED, orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.REJECT, "资料不全")).status());
        assertEquals(order, orders.book(driver, key, booking));
        assertEquals("资料不全", orders.detail(id, driver, false).reason());
        var process = workflow.process(orders.requireVisible(id, admin, true));
        assertEquals(List.of("submit", "review", "decision", "reject"), process.completedNodes());
        assertEquals("资料不全", process.history().get(1).reason());
        assertEquals(admin.nickname(), process.history().get(1).handledBy());
        assertEquals(0, tasks.createTaskQuery().processInstanceBusinessKey(order.orderNo()).count());
        assertEquals(1, count("notification WHERE recipient_id=?", Long.parseLong(driver.id())));
        assertEquals(PENDING, orders.book(other, UUID.randomUUID(), booking).status());
        assertThrows(ResponseStatusException.class, () -> orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null)));
    }

    @Test
    void rollbackAndCompetingAdmins() throws Exception {
        var key = UUID.randomUUID();
        assertEquals(4, race(4, i -> orders.book(driver, key, booking), null));
        assertEquals(1, count("rental_order WHERE vehicle_id=?", car));
        var order = orders.book(driver, key, booking);
        var id = Long.parseLong(order.id());
        var review = new Review(Decision.APPROVE, null);
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            orders.decide(id, admin, UUID.randomUUID(), review);
            throw new IllegalStateException("模拟审批事务失败");
        }));
        assertEquals(PENDING, orders.detail(id, driver, false).status());
        assertEquals(1, tasks.createTaskQuery().processInstanceBusinessKey(order.orderNo()).count());
        assertEquals(1, count("order_event WHERE order_id=?", id));
        assertEquals(0, count("notification WHERE recipient_id=?", Long.parseLong(driver.id())));
        var second = account("ADMIN", "second");
        assertEquals(1, race(2, i -> orders.decide(id, i == 0 ? admin : second, UUID.randomUUID(), review), "INVALID_STATE"));
        assertEquals(2, count("order_event WHERE order_id=?", id));
        assertEquals(1, count("notification WHERE recipient_id=?", Long.parseLong(driver.id())));
        assertEquals(CANCELLED, orders.cancel(id, driver, false, UUID.randomUUID(), new Cancellation("行程调整")).status());
        assertEquals(List.of("submit", "review", "decision", "approve"),
                workflow.process(orders.requireVisible(id, admin, true)).completedNodes());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancelDuringDecision(boolean approve) throws Exception {
        var order = orders.book(driver, UUID.randomUUID(), booking);
        long id = Long.parseLong(order.id());
        int successes = race(2, i -> i == 0
                ? orders.cancel(id, driver, false, UUID.randomUUID(), new Cancellation("行程调整"))
                : orders.decide(id, admin, UUID.randomUUID(),
                    new Review(approve ? Decision.APPROVE : Decision.REJECT, "审批意见")), "INVALID_STATE");
        var row = orders.requireVisible(id, admin, true);
        // 通过后允许再取消。拒绝与取消互斥。
        assertTrue(approve ? row.status() == CANCELLED : Set.of(CANCELLED, REJECTED).contains(row.status()));
        assertTrue(successes == 1 || (approve && successes == 2));
        assertEquals(successes + 1, count("order_event WHERE order_id=?", id));
        assertEquals(successes, count("notification WHERE recipient_id=?", Long.parseLong(driver.id())));
        var process = workflow.process(row);
        assertNull(process.currentNode());
        assertEquals(successes == 2 ? "APPROVE" : row.status() == CANCELLED ? "CANCEL" : "REJECT",
                process.history().get(1).node());
        assertEquals(0, tasks.createTaskQuery().processInstanceId(row.processId()).count());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void newYearExpiry(boolean approved) {
        var lastDay = LocalDate.of(calendar.today().getYear(), 12, 31);
        doReturn(lastDay).when(calendar).today();
        var dates = new Dates(String.valueOf(car), lastDay, lastDay.plusDays(2));
        var input = new Booking(dates.vehicleId(), lastDay, dates.endDate(), orders.quote(dates).quoteFingerprint());
        long id = Long.parseLong(orders.book(driver, UUID.randomUUID(), input).id());
        if (approved) orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, "通过"));
        expiry.scan(null, id);
        assertEquals(approved ? APPROVED : PENDING, orders.detail(id, driver, false).status());
        doReturn(lastDay.plusDays(1)).when(calendar).today();
        var blocked = assertThrows(ResponseStatusException.class, () -> {
            if (approved) {
                tx.executeWithoutResult(status -> orders.fulfill(id, admin, RENTING, null, Map.of()));
            } else {
                orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));
            }
        });
        assertEquals("INVALID_STATE", blocked.getReason());
        assertTrue(calendar.occupied(List.of(car), lastDay.plusDays(1), dates.endDate()).isEmpty());
        expiry.scan(null, id);
        expiry.scan(null, id);
        var row = orders.requireVisible(id, admin, true);
        assertEquals(EXPIRED, row.status());
        assertEquals(1, count("order_event WHERE action='EXPIRE' AND order_id=?", id));
        assertEquals(1, count("notification n JOIN order_event e ON e.id=n.event_id WHERE e.action='EXPIRE' AND e.order_id=?", id));
        assertEquals(0, tasks.createTaskQuery().processInstanceId(row.processId()).count());
        assertEquals(approved ? List.of("submit", "review", "decision", "approve") : List.of("submit"),
                workflow.process(row).completedNodes());
    }

    @Test
    void repricingRequiresNewConsentEvenIfTotalIsUnchanged() {
        db.update("""
                INSERT INTO pricing_version(version_no,weekend_rate,tiers,publisher_id)
                SELECT MAX(version_no)+1,1.2,'[{"minDays":7,"rate":0.90}]',? FROM pricing_version
                """, admin.id());
        var key = UUID.randomUUID();
        var changed = assertThrows(OrderService.PriceChanged.class, () -> orders.book(driver, key, booking));
        assertEquals("1998.00", changed.quote.total());
        assertNotEquals(booking.quoteFingerprint(), changed.quote.quoteFingerprint());
        assertEquals(0, count("rental_order WHERE vehicle_id=?", car));
        var fresh = new Booking(booking.vehicleId(), booking.startDate(), booking.endDate(), changed.quote.quoteFingerprint());
        var saved = orders.book(driver, key, fresh);
        assertEquals(changed.quote, saved.quote());
        long id = Long.parseLong(saved.id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, "内部意见"));
        assertEquals("内部意见", workflow.process(orders.requireVisible(id, admin, true)).history().get(1).reason());
        assertEquals("预约 " + saved.orderNo() + " 已通过", db.queryForObject(
                "SELECT content FROM notification WHERE recipient_id=?", String.class, driver.id()));
    }

    @Test
    void expiryAndPriceChange() {
        var order = orders.book(driver, UUID.randomUUID(), booking);
        long id = Long.parseLong(order.id());
        db.update("UPDATE rental_order SET start_date=?,end_date=? WHERE id=?", calendar.today().minusDays(1), calendar.today(), id);
        assertThrows(ResponseStatusException.class, () -> orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null)));
        expiry.scan();
        expiry.scan();
        assertEquals(EXPIRED, orders.detail(id, driver, false).status());
        assertEquals(2, count("order_event WHERE order_id=?", id));
        assertEquals(0, tasks.createTaskQuery().processInstanceBusinessKey(order.orderNo()).count());
        db.update("UPDATE vehicle SET daily_price=350 WHERE id=?", car);
        var changed = assertThrows(OrderService.PriceChanged.class, () -> orders.book(other, UUID.randomUUID(), booking));
        assertEquals("2331.00", changed.quote.total());
        assertEquals("1998.00", orders.detail(id, driver, false).total());
    }

    private org.springframework.test.web.servlet.request.RequestPostProcessor as(UserView actor) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }

    @Test
    void approvalLosesToExpiryAtTheBeijingDayBoundary() throws Exception {
        var order = orders.book(driver, UUID.randomUUID(), booking);
        long id = Long.parseLong(order.id());
        var boundary = booking.startDate().plusDays(1).atStartOfDay();
        doReturn(boundary).when(calendar).localTime();
        doReturn(boundary.toLocalDate()).when(calendar).today();
        assertEquals(1, race(2, i -> {
            if (i == 1) return orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));
            expiry.scan(Long.valueOf(driver.id()), id);
            return orders.detail(id, driver, false);
        }, "INVALID_STATE"));
        expiry.scan(Long.valueOf(driver.id()), id);
        assertEquals(EXPIRED, orders.detail(id, driver, false).status());
        assertEquals(1, count("order_event WHERE action='EXPIRE' AND order_id=?", id));
        assertEquals(0, count("order_event WHERE action='APPROVE' AND order_id=?", id));
        assertEquals(1, count("notification WHERE recipient_id=?", Long.parseLong(driver.id())));
        assertEquals(0, tasks.createTaskQuery().processInstanceBusinessKey(order.orderNo()).count());
    }

    @Test
    void expiryFailureIsRetriedWithoutBlockingTheRestOfTheBatch() {
        var first = orders.book(driver, UUID.randomUUID(), booking);
        var later = new Dates(booking.vehicleId(), booking.endDate(), booking.endDate().plusDays(1));
        var quote = orders.quote(later);
        var second = orders.book(driver, UUID.randomUUID(),
                new Booking(later.vehicleId(), later.startDate(), later.endDate(), quote.quoteFingerprint()));
        long firstId = Long.parseLong(first.id());
        long secondId = Long.parseLong(second.id());
        String instance = orders.requireVisible(firstId, admin, true).processId();
        doThrow(new IllegalStateException("test expiry failure")).when(workflow).terminate(instance, "EXPIRED");
        doReturn(later.endDate()).when(calendar).today();
        doReturn(later.endDate().atStartOfDay()).when(calendar).localTime();

        expiry.scan(Long.valueOf(driver.id()), null);
        assertEquals(PENDING, orders.detail(firstId, driver, false).status());
        assertEquals(EXPIRED, orders.detail(secondId, driver, false).status());
        assertEquals(0, count("order_event WHERE action='EXPIRE' AND order_id=?", firstId));
        assertEquals(1, tasks.createTaskQuery().processInstanceId(instance).count());

        doCallRealMethod().when(workflow).terminate(instance, "EXPIRED");
        expiry.scan(Long.valueOf(driver.id()), null);
        expiry.scan(Long.valueOf(driver.id()), null);
        assertEquals(EXPIRED, orders.detail(firstId, driver, false).status());
        assertEquals(1, count("order_event WHERE action='EXPIRE' AND order_id=?", firstId));
        assertEquals(1, count("order_event WHERE action='EXPIRE' AND order_id=?", secondId));
        assertEquals(0, tasks.createTaskQuery().processInstanceId(instance).count());
    }

    @Test
    void reservationFailureRollsBackWorkflowAndAllowsRetry() {
        var key = UUID.randomUUID();
        var ref = new java.util.concurrent.atomic.AtomicReference<String>();
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            var order = orders.book(driver, key, booking);
            ref.set(order.orderNo());
            assertEquals(1, tasks.createTaskQuery().processInstanceBusinessKey(order.orderNo()).count());
            throw new IllegalStateException("模拟提交前异常");
        }));
        assertNotNull(ref.get());
        assertEquals(0, tasks.createTaskQuery().processInstanceBusinessKey(ref.get()).count());
        assertEquals(0, runtime.createProcessInstanceQuery().processInstanceBusinessKey(ref.get()).count());
        assertEquals(0, count("rental_order WHERE vehicle_id=?", car));
        assertEquals(0, count("idempotency_record WHERE actor_id=?", Long.parseLong(driver.id())));
        assertEquals(PENDING, orders.book(driver, key, booking).status());
    }

    @Test
    void handoverUsesLockedStateAndFrozenAmount() {
        var today = calendar.today();
        var dates = new Dates(String.valueOf(car), today, today.plusDays(7));
        var quote = orders.quote(dates);
        var input = new Booking(dates.vehicleId(), today, dates.endDate(), quote.quoteFingerprint());
        long id = Long.parseLong(orders.book(driver, UUID.randomUUID(), input).id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));
        // 历史订单回放，固定原流程事件数量。
        db.update("UPDATE rental_order SET legacy_cashier=TRUE,license_check_exempt=TRUE WHERE id=?", id);
        tx.executeWithoutResult(status -> {
            assertEquals(APPROVED, orders.lockForHandover(id, admin).status());
            orders.fulfill(id, admin, RENTING, null, Map.of("handoverId", "example-out"));
            orders.fulfill(id, admin, RETURNED, new java.math.BigDecimal("600.00"), Map.of("handoverId", "example-in"));
            assertEquals("600.00", orders.detail(id, driver, false).overdueAmount());
            assertEquals(4, count("order_event WHERE order_id=?", id));
            db.update("""
                    INSERT INTO settlement(order_id,receipt_no,paid_amount,paid_at,operator_id)
                    SELECT id,?,rent_amount+overdue_amount,NOW(),? FROM rental_order WHERE id=?
                    """, tag, admin.id(), id);
            orders.fulfill(id, admin, SETTLED, null, Map.of("receiptNo", tag));
            var paid = orders.detail(id, driver, false);
            assertEquals(SETTLED, paid.status());
            assertEquals(tag, paid.settlement().receiptNo());
            assertEquals("2598.00", paid.paidAmount());
            assertEquals(5, count("order_event WHERE order_id=?", id));
            assertEquals(2, count("notification WHERE recipient_id=?", Long.parseLong(driver.id())));
            status.setRollbackOnly();
        });
        assertEquals(APPROVED, orders.detail(id, driver, false).status());
        assertEquals(0, count("settlement WHERE order_id=?", id));
        assertEquals(1, count("notification WHERE recipient_id=?", Long.parseLong(driver.id())));
    }

    @Test
    void catalogCalendarTimelineAndInboxRespectScope() throws Exception {
        var from = timedStart();
        var to = from.plusHours(2);
        String cars = "/api/v1/vehicles";
        http.perform(get(cars + "/" + car).with(as(driver))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.plateNo").doesNotExist());
        http.perform(get(cars).with(as(driver)).param("startAt", from.toString()).param("endAt", to.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].dailyPrice").value("300.00"));
        var order = orders.book(driver, UUID.randomUUID(), timedBooking(from, to));
        http.perform(get(cars + "/" + car + "/calendar/timed").with(as(other))
                        .param("startAt", from.toString()).param("endAt", to.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.available").value(false));
        orders.decide(Long.parseLong(order.id()), admin, UUID.randomUUID(), new Review(Decision.REJECT, "资料不全"));
        String events = "/api/v1/orders/" + order.id() + "/events";
        http.perform(get(events).with(as(other))).andExpect(status().isNotFound());
        http.perform(get(events).with(as(driver))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[1].actorLabel").value("门店管理员"));
        String inbox = "/api/v1/messages";
        http.perform(get(inbox).with(as(other))).andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(0));
        var response = http.perform(get(inbox + "?unread=true").with(as(driver))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1)).andReturn().getResponse();
        String message = inbox + "/" + json.readTree(response.getContentAsByteArray()).at("/data/items/0/id").asText();
        http.perform(patch(message).with(as(other)).contentType("application/json").content("{\"read\":true}"))
                .andExpect(status().isNotFound());
        http.perform(patch(message).with(as(driver)).contentType("application/json").content("{\"read\":true}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.readAt").isNotEmpty());
        http.perform(get("/api/v1/news")).andExpect(status().isOk());
    }

    @Test
    void invalidFiltersDoNotExposeInternalErrors() throws Exception {
        String cars = "/api/v1/vehicles";
        for (String path : List.of(cars + "?startDate=2027-02-30&endDate=2027-03-02",
                cars + "?sort=unsupported", "/api/v1/orders?sortBy=unsupported",
                "/api/v1/orders?status=unknown", cars + "?minPrice=50&maxPrice=1")) {
            http.perform(get(path).with(as(driver))).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value("请求格式或参数不正确"))
                    .andExpect(jsonPath("$.trace").doesNotExist());
        }
        db.update("UPDATE vehicle SET model=? WHERE id=?", "D'Art " + tag, car);
        var from = timedStart();
        var to = from.plusHours(2);
        http.perform(get(cars).param("model", "D'Art " + tag).with(as(driver))
                        .param("startAt", from.toString()).param("endAt", to.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(String.valueOf(car)));
    }

    @Test
    void endpointsEnforceScope() throws Exception {
        var from = timedStart();
        var to = from.plusHours(2);
        var timed = timedBooking(from, to);
        http.perform(get("/api/v1/orders")).andExpect(status().isUnauthorized());
        http.perform(get("/api/v1/admin/tasks").with(as(driver))).andExpect(status().isForbidden());
        http.perform(post("/api/v1/orders").with(as(admin)).contentType("application/json")
                .content(json.writeValueAsBytes(timedHttpBody(timed))).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isForbidden());
        var response = http.perform(post("/api/v1/orders").with(as(driver)).contentType("application/json")
                .content(json.writeValueAsBytes(timedHttpBody(timed))).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isCreated()).andReturn().getResponse();
        var id = json.readTree(response.getContentAsByteArray()).at("/data/id").asText();
        http.perform(get("/api/v1/orders/" + id).with(as(other))).andExpect(status().isNotFound());
        http.perform(get("/api/v1/admin/orders/" + id).with(as(admin))).andExpect(status().isOk());
        http.perform(get("/api/v1/orders").with(as(driver))).andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1));
        http.perform(get("/api/v1/admin/tasks").with(as(admin))).andExpect(status().isOk());
        http.perform(get("/api/v1/admin/orders/" + id + "/process").with(as(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.currentNode").value("review"))
                .andExpect(jsonPath("$.data.completedNodes[0]").value("submit"));
        http.perform(get("/api/v1/admin/orders/" + id + "/process").with(as(driver))).andExpect(status().isForbidden());
        http.perform(post("/api/v1/orders/" + id + "/cancel").with(as(driver)).contentType("application/json")
                .content("{\"reason\":\"调整\"}").header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("CANCELLED"));
        http.perform(get("/api/v1/admin/orders/" + id + "/process").with(as(admin)))
                .andExpect(jsonPath("$.data.currentNode").doesNotExist())
                .andExpect(jsonPath("$.data.completedNodes.length()").value(1))
                .andExpect(jsonPath("$.data.history[1].node").value("CANCEL"));
    }
}
