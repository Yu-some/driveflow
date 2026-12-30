package com.driveflow.modules.order;

import com.driveflow.modules.order.OrderData.*;
import com.driveflow.modules.user.entity.Account.UserView;
import org.flowable.engine.HistoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import static com.driveflow.modules.order.OrderStatus.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** T16/A1 时分预约：同日取还、并发、整备间隔、过期释放与旧自然日兼容。 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {"DB_NAME=driveflow_test", "driveflow.demo-enabled=false"})
@AutoConfigureMockMvc
class OrderTimeSlotIntegrationTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Autowired JdbcTemplate db;
    @Autowired OrderService orders;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    com.driveflow.modules.user.license.DriverLicenseService licenses;
    @Autowired OrderExpiry expiry;
    @Autowired TaskService tasks;
    @Autowired RuntimeService runtime;
    @Autowired HistoryService history;
    @Autowired MockMvc http;

    final String tag = UUID.randomUUID().toString().substring(0, 12);
    UserView driver, other, admin;
    long car;
    String carId;
    Long destination;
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
    void setup() {
        org.mockito.Mockito.doReturn(new com.driveflow.modules.user.license.DriverLicenseData.Eligibility(
                "ELIGIBLE", true, false, "C1", LocalDate.now().plusYears(1)))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        assertEquals("driveflow_test", db.queryForObject("SELECT DATABASE()", String.class));
        admin = account("ADMIN", "admin");
        driver = account("USER", "driver");
        other = account("USER", "other");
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
        // 门店 1 默认营业 09:00–18:00；取一个肯定在将来的营业时段。
        day = ZonedDateTime.now(ZONE).toLocalDate().plusDays(2);
        startAt = day.atTime(10, 0).atZone(ZONE).toOffsetDateTime();
        endAt = day.atTime(15, 0).atZone(ZONE).toOffsetDateTime();
        org.mockito.Mockito.doReturn(new com.driveflow.modules.user.license.DriverLicenseData.Eligibility(
                "ELIGIBLE", true, false, "C1", day.plusYears(1)))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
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
        db.update("DELETE n FROM notification n JOIN order_event e ON n.event_id=e.id JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE e FROM order_event e JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE FROM rental_order WHERE vehicle_id=?", car);
        db.update("DELETE FROM vehicle WHERE id=?", car);
        if (destination != null) db.update("DELETE FROM store WHERE id=?", destination);
        db.update("DELETE FROM pricing_version WHERE publisher_id=?", admin.id());
        db.update("DELETE k FROM idempotency_record k JOIN user_account u ON k.actor_id=u.id WHERE u.username LIKE ?", tag + "%");
        db.update("DELETE FROM user_account WHERE username LIKE ?", tag + "%");
    }

    private Booking booking(OffsetDateTime from, OffsetDateTime to) {
        var quote = orders.quote(new Dates(carId, from, to));
        return new Booking(carId, from, to, quote.quoteFingerprint(), 1L, 1L, null);
    }

    private int race(int n, IntFunction<Order> run, String conflict) throws Exception {
        var pool = Executors.newFixedThreadPool(n);
        var barrier = new CyclicBarrier(n);
        try {
            var results = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < n; i++) {
                int index = i;
                results.add(pool.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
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

    private org.springframework.test.web.servlet.request.RequestPostProcessor as(UserView actor) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }

    @Test
    void sameDayTimedBookingPersistsPreciseTimesAndKeepsLegacyShape() throws Exception {
        var quote = orders.quote(new Dates(carId, startAt, endAt));
        // 同日 10:00–15:00：完整日 0，尾段 5 × 20 = 100，整备 20，无保障 → 120.00
        assertEquals("120.00", quote.total());
        assertEquals("120.00", quote.payable());
        assertTrue(quote.items().stream().anyMatch(i -> i.code().equals("TAIL_HOURS")
                && i.quantity().equals("5") && i.amount().equals("100.00")));
        assertTrue(quote.items().stream().anyMatch(i -> i.code().equals("PREP_FEE") && i.amount().equals("20.00")));

        var order = orders.book(driver, UUID.randomUUID(), booking(startAt, endAt));
        long id = Long.parseLong(order.id());
        assertEquals(startAt.toInstant(), order.startAt().toInstant());
        assertEquals(endAt.toInstant(), order.endAt().toInstant());
        assertEquals(day, order.startDate());
        assertEquals(day, order.endDate());
        assertEquals(1, order.orderVersion());

        // D 通过 Row 读取精确约定时刻；两列以 UTC 存库。
        Row row = orders.requireVisible(id, admin, true);
        assertEquals(startAt.toInstant(), row.startAt());
        assertEquals(endAt.toInstant(), row.endAt());
        assertEquals(1, row.orderVersion());
        String utcStart = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .format(LocalDateTime.ofInstant(startAt.toInstant(), ZoneOffset.UTC));
        assertEquals(utcStart, db.queryForObject(
                "SELECT DATE_FORMAT(start_at,'%Y-%m-%dT%H:%i:%s') FROM rental_order WHERE id=?", String.class, id));

        // 对外接口以北京时间偏移返回约定时刻。
        String expectedStart = order.startAt().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX"));
        String expectedEnd = order.endAt().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX"));
        http.perform(get("/api/v1/orders/" + id).with(as(driver))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.startAt").value(expectedStart))
                .andExpect(jsonPath("$.data.endAt").value(expectedEnd))
                .andExpect(jsonPath("$.data.orderVersion").value(1));

        // 旧自然日订单不受影响：start_at/end_at 为空，仍按自然日算法。
        OffsetDateTime legacyStart = day.plusDays(5).atStartOfDay().atZone(ZONE).toOffsetDateTime();
        var legacyDates = new Dates(carId, day.plusDays(5), day.plusDays(6));
        var legacyQuote = orders.quote(legacyDates);
        assertEquals("300.00", legacyQuote.total());
        var legacy = orders.book(driver, UUID.randomUUID(),
                new Booking(carId, day.plusDays(5), day.plusDays(6), legacyQuote.quoteFingerprint()));
        assertNull(legacy.startAt());
        assertNull(legacy.endAt());
        assertEquals(day.plusDays(5), legacy.startDate());
        assertEquals(day.plusDays(6), legacy.endDate());
        assertNotNull(legacyStart);
    }

    @Test
    void competingTimedReservationsOnlyOneWins() throws Exception {
        int n = 12;
        var users = new ArrayList<>(List.of(driver, other));
        for (int i = 2; i < n; i++) users.add(account("USER", "u" + i));
        var input = booking(startAt, endAt);
        assertEquals(1, race(n, i -> orders.book(users.get(i), UUID.randomUUID(), input), "VEHICLE_UNAVAILABLE"));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM rental_order WHERE vehicle_id=?", Integer.class, car));
        long id = db.queryForObject("SELECT id FROM rental_order WHERE vehicle_id=?", Long.class, car);
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM order_event WHERE order_id=?", Integer.class, id));
        assertEquals(1, tasks.createTaskQuery().processInstanceId(orders.requireVisible(id, admin, true).processId()).count());
    }

    @Test
    void prepBufferBlocksOverlapButAllowsBoundary() throws Exception {
        orders.book(driver, UUID.randomUUID(), booking(startAt, endAt));
        OffsetDateTime fifteen = day.atTime(15, 0).atZone(ZONE).toOffsetDateTime();
        OffsetDateTime fifteenThirty = day.atTime(15, 30).atZone(ZONE).toOffsetDateTime();
        OffsetDateTime seventeen = day.atTime(17, 0).atZone(ZONE).toOffsetDateTime();

        for (var start : List.of(fifteen, fifteenThirty)) {
            boolean available = start.equals(fifteenThirty);
            http.perform(get("/api/v1/vehicles/" + carId + "/calendar/timed").with(as(other))
                            .param("startAt", start.toString()).param("endAt", seventeen.toString()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.available").value(available));
            var listed = org.hamcrest.Matchers.hasItem(carId);
            http.perform(get("/api/v1/vehicles").with(as(other)).param("pickupStoreId", "1")
                            .param("returnStoreId", "1").param("startAt", start.toString()).param("endAt", seventeen.toString()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[*].id",
                            available ? listed : org.hamcrest.Matchers.not(listed)));
        }

        // 15:00 时车辆还需整备 30 分钟，不可接单。
        var conflict = assertThrows(ResponseStatusException.class,
                () -> orders.book(other, UUID.randomUUID(), booking(fifteen, seventeen)));
        assertEquals(409, conflict.getStatusCode().value());
        assertEquals("VEHICLE_UNAVAILABLE", conflict.getReason());

        // 15:30 整备结束，边界可订。
        var next = orders.book(other, UUID.randomUUID(), booking(fifteenThirty, seventeen));
        assertEquals(PENDING, next.status());
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM rental_order WHERE vehicle_id=?", Integer.class, car));
    }

    @Test
    void laterSameDayOneWayRentalIsAvailableUntilTheCarMovesToItsReturnStore() throws Exception {
        db.update("INSERT INTO store(city,name,address,phone) VALUES ('天津',?,'演示地址','022-00000000')", tag);
        destination = db.queryForObject("SELECT id FROM store WHERE name=?", Long.class, tag);
        orders.book(driver, UUID.randomUUID(), booking(startAt, endAt));
        var from = endAt.plusMinutes(30);
        var to = endAt.plusHours(2);
        http.perform(get("/api/v1/vehicles/" + carId + "/calendar/timed").with(as(other))
                        .param("startAt", from.toString()).param("endAt", to.toString())
                        .param("pickupStoreId", "1").param("returnStoreId", destination.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.available").value(true));
        var quote = orders.quote(new Dates(carId, from, to, 1L, destination, null), Long.valueOf(other.id()));
        orders.book(other, UUID.randomUUID(), new Booking(carId, from, to, quote.quoteFingerprint(), 1L, destination, null));
        var later = from.plusDays(1);
        http.perform(get("/api/v1/vehicles/" + carId + "/calendar/timed").with(as(driver))
                        .param("startAt", later.toString()).param("endAt", later.plusHours(1).toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.available").value(false));
        assertEquals("VEHICLE_UNAVAILABLE", assertThrows(ResponseStatusException.class,
                () -> orders.book(driver, UUID.randomUUID(), booking(later, later.plusHours(1)))).getReason());
    }

    @Test
    void invalidTimeRequestsAreRejectedWith400() {
        var mixed = new Dates(carId, day, day.plusDays(1), startAt, endAt, 1L, 1L, null);
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> orders.quote(mixed)).getStatusCode().value());

        var notHalfHour = day.atTime(10, 15).atZone(ZONE).toOffsetDateTime();
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> orders.quote(new Dates(carId, notHalfHour, endAt))).getStatusCode().value());

        var tooLongEnd = startAt.plus(Duration.ofDays(91));
        var tooLong = assertThrows(ResponseStatusException.class,
                () -> orders.quote(new Dates(carId, startAt, tooLongEnd)));
        assertEquals(400, tooLong.getStatusCode().value());
        assertEquals("INVALID_TIME_RANGE", tooLong.getReason());

        var early = day.atTime(8, 0).atZone(ZONE).toOffsetDateTime();
        var earlyResult = assertThrows(ResponseStatusException.class,
                () -> orders.quote(new Dates(carId, early, day.atTime(10, 0).atZone(ZONE).toOffsetDateTime())));
        assertEquals(400, earlyResult.getStatusCode().value());
        assertEquals("OUTSIDE_BUSINESS_HOURS", earlyResult.getReason());

        var late = day.atTime(18, 0).atZone(ZONE).toOffsetDateTime();
        var lateResult = assertThrows(ResponseStatusException.class,
                () -> orders.quote(new Dates(carId, day.atTime(16, 30).atZone(ZONE).toOffsetDateTime(), late)));
        assertEquals("OUTSIDE_BUSINESS_HOURS", lateResult.getReason());

        // 旧自然日仍不允许同日取还。
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> orders.quote(new Dates(carId, day, day))).getStatusCode().value());
    }

    @Test
    void naturalDayBookingApisAreRemoved() throws Exception {
        String dateBody = "{\"vehicleId\":\"" + carId
                + "\",\"startDate\":\"2027-01-04\",\"endDate\":\"2027-01-11\"}";
        http.perform(post("/api/v1/quotes").with(as(driver))
                        .contentType(MediaType.APPLICATION_JSON).content(dateBody))
                .andExpect(status().isBadRequest());
        String orderBody = "{\"vehicleId\":\"" + carId
                + "\",\"startDate\":\"2027-01-04\",\"endDate\":\"2027-01-11\",\"quoteFingerprint\":\"x\"}";
        http.perform(post("/api/v1/orders").with(as(driver))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(orderBody))
                .andExpect(status().isBadRequest());
        http.perform(post("/api/v1/pricing/quotes").with(as(driver))
                        .contentType(MediaType.APPLICATION_JSON).content(dateBody))
                .andExpect(status().isBadRequest());
        http.perform(get("/api/v1/vehicles?startDate=2027-01-04&endDate=2027-01-11").with(as(driver)))
                .andExpect(status().isBadRequest());
        http.perform(get("/api/v1/vehicles/" + carId + "/calendar?startDate=2027-01-04&endDate=2027-01-11")
                        .with(as(driver)))
                .andExpect(status().isNotFound());
        http.perform(get("/api/v1/stores/availability?startDate=2027-01-04&endDate=2027-01-11")
                        .with(as(driver)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void expiryReleasesTimedOrderAtPickupDeadline() {
        var order = orders.book(driver, UUID.randomUUID(), booking(startAt, endAt));
        long id = Long.parseLong(order.id());
        Instant now = Instant.now();
        db.update("UPDATE rental_order SET start_at=?, end_at=? WHERE id=?",
                Timestamp.from(now.minus(Duration.ofHours(3))), Timestamp.from(now.minus(Duration.ofHours(1))), id);

        expiry.scan(null, id);
        assertEquals(EXPIRED, orders.detail(id, driver, false).status());
        assertEquals(0, tasks.createTaskQuery().processInstanceId(orders.requireVisible(id, admin, true).processId()).count());
        int events = db.queryForObject("SELECT COUNT(*) FROM order_event WHERE order_id=?", Integer.class, id);
        expiry.scan(null, id);
        assertEquals(EXPIRED, orders.detail(id, driver, false).status());
        assertEquals(events, db.queryForObject("SELECT COUNT(*) FROM order_event WHERE order_id=?", Integer.class, id));

        // 过期释放后同一时段可以重新成交。
        var again = orders.book(other, UUID.randomUUID(), booking(startAt, endAt));
        assertEquals(PENDING, again.status());
    }
}
