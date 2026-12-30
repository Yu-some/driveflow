package com.driveflow.modules.message;

import com.driveflow.modules.order.Availability;
import com.driveflow.modules.order.OrderData.Booking;
import com.driveflow.modules.order.OrderData.Cancellation;
import com.driveflow.modules.order.OrderData.Dates;
import com.driveflow.modules.order.OrderData.Decision;
import com.driveflow.modules.order.OrderData.Order;
import com.driveflow.modules.order.OrderData.Review;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.order.OrderStatus;
import com.driveflow.modules.settlement.PaymentData.Pay;
import com.driveflow.modules.settlement.PaymentService;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.service.SessionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flowable.engine.HistoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * T06 / NFR02：真实 WebSocket 连接只在事务提交后收到不含正文的刷新提示；
 * 回滚无提示，重复事件去重，断线期间的通知仍可通过 HTTP 补读。
 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"DB_NAME=driveflow_test", "driveflow.demo-enabled=false"})
class MessagePushIntegrationTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired OrderService orders;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    com.driveflow.modules.user.license.DriverLicenseService licenses;
    @Autowired Availability availability;
    @Autowired OrderNotifications notifications;
    @Autowired SessionService sessions;
    @Autowired PasswordEncoder passwords;
    @Autowired TaskService tasks;
    @Autowired RuntimeService runtime;
    @Autowired HistoryService history;
    @Autowired TransactionTemplate tx;
    @Autowired ObjectMapper json;
    @Autowired PaymentService payments;
    @Autowired OrderReminderService reminders;

    final String tag = "ws-" + UUID.randomUUID().toString().substring(0, 8);
    final String password = "only-a-fixture-password";
    final List<InboxSocket> sockets = new ArrayList<>();
    UserView admin, driver;
    long car;
    Long driverId, adminId;
    Long bookingId;

    private UserView account(String suffix, String role) {
        String name = tag + "-" + suffix;
        db.update("INSERT INTO user_account(username,password_hash,nickname,role,status) VALUES (?,?,?,?,'ACTIVE')",
                name, passwords.encode(password), name, role);
        long id = db.queryForObject("SELECT id FROM user_account WHERE username=?", Long.class, name);
        return new UserView(String.valueOf(id), name, name, role, "ACTIVE");
    }

    private void prepareData() {
        admin = account("admin", "ADMIN");
        driver = account("driver", "USER");
        adminId = Long.parseLong(admin.id());
        driverId = Long.parseLong(driver.id());
        org.mockito.Mockito.doReturn(new com.driveflow.modules.user.license.DriverLicenseData.Eligibility(
                "ELIGIBLE", true, false, "C1", LocalDate.now().plusYears(1)))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        db.update("""
                INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status)
                VALUES (?, '测试品牌', '测试车型', 'SUV', 5, 300, 'LISTED')
                """, tag);
        car = db.queryForObject("SELECT id FROM vehicle WHERE plate_no=?", Long.class, tag);
        db.update("""
                INSERT INTO pricing_version(version_no,weekend_rate,tiers,publisher_id)
                SELECT COALESCE(MAX(version_no),0)+1,1.2,'[{"minDays":7,"rate":0.90}]',? FROM pricing_version
                """, adminId);
    }

    private Booking booking(LocalDate start) {
        Dates dates = new Dates(String.valueOf(car), start, start.plusDays(7));
        return new Booking(dates.vehicleId(), start, dates.endDate(), orders.quote(dates).quoteFingerprint());
    }

    @AfterEach
    void cleanup() {
        for (InboxSocket socket : sockets) socket.close();
        if (adminId == null) return;
        List<String> processes = db.queryForList(
                "SELECT process_id FROM rental_order WHERE vehicle_id=?", String.class, car);
        for (String id : processes) {
            if (id == null) continue;
            if (runtime.createProcessInstanceQuery().processInstanceId(id).count() > 0) {
                runtime.deleteProcessInstance(id, "test cleanup");
            }
            history.deleteHistoricProcessInstance(id);
        }
        db.update("""
                DELETE n FROM notification n JOIN order_event e ON e.id=n.event_id
                JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id=?
                """, car);
        db.update("""
                UPDATE payment_entry p JOIN rental_order o ON p.order_id=o.id
                   SET p.source_entry_id=NULL WHERE o.vehicle_id=?
                """, car);
        db.update("DELETE p FROM payment_entry p JOIN rental_order o ON p.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE e FROM order_event e JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE FROM rental_order WHERE vehicle_id=?", car);
        db.update("DELETE FROM vehicle WHERE id=?", car);
        db.update("DELETE FROM pricing_version WHERE publisher_id=?", adminId);
        db.update("""
                DELETE k FROM idempotency_record k JOIN user_account u ON k.actor_id=u.id WHERE u.username LIKE ?
                """, tag + "%");
        db.update("DELETE FROM admin_audit WHERE actor_id IN (?,?)", adminId, driverId);
        db.update("DELETE FROM user_account WHERE username LIKE ?", tag + "%");
    }

    private InboxSocket connect() throws Exception {
        InboxSocket socket = new InboxSocket(port);
        sockets.add(socket);
        return socket;
    }

    private String token() {
        return sessions.login(tag + "-driver", password).accessToken();
    }

    private JsonNode api(String path, String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
                .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + token).GET().build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return json.readTree(response.body());
    }

    @Test
    void pushOnlyAfterCommitDeduplicatesAndOfflineMessagesRemainReadable() throws Exception {
        prepareData();
        LocalDate start = availability.today().with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        Order first = orders.book(driver, UUID.randomUUID(), booking(start));
        bookingId = Long.parseLong(first.id());
        String token = token();

        // 仅有已认证的本人连接会先收到 READY；无效令牌被拒绝。
        try (InboxSocket bad = connect()) {
            bad.send("{\"type\":\"AUTH\",\"token\":\"not-a-token\"}");
            assertEquals("{\"type\":\"AUTH_FAILED\"}", bad.next(3000));
        }
        InboxSocket live = connect();
        live.send(json.writeValueAsString(java.util.Map.of("type", "AUTH", "token", token)));
        assertEquals("{\"type\":\"READY\"}", live.next(5000));
        assertNull(live.poll(300));

        // 审批事务回滚：订单仍待审、无消息记录，也不应收到刷新提示。
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            orders.decide(bookingId, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));
            throw new IllegalStateException("模拟审批事务失败");
        }));
        assertEquals(OrderStatus.PENDING, orders.detail(bookingId, driver, false).status());
        assertEquals(0, count("notification WHERE recipient_id=?", driverId));
        assertEquals(1, count("order_event WHERE order_id=?", bookingId));
        assertEquals(1, tasks.createTaskQuery().processInstanceBusinessKey(first.orderNo()).count());
        assertNull(live.poll(500), "事务回滚后不得推送刷新提示");

        // 审批提交：10 秒内收到一条只含刷新类型的提示，HTTP 可查到唯一未读消息。
        long started = System.nanoTime();
        Order approved = orders.decide(bookingId, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));
        assertEquals(OrderStatus.APPROVED, approved.status());
        assertEquals("{\"type\":\"INBOX_CHANGED\"}", live.next(10_000));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(elapsedMs < 10_000, "审批提交后应 10 秒内可见，实际 " + elapsedMs + "ms");
        assertEquals(1, count("notification WHERE recipient_id=?", driverId));
        JsonNode unread = api("/messages?unread=true&size=5", token);
        assertEquals(1, unread.at("/data/total").asInt());
        assertEquals(first.orderNo(), unread.at("/data/items/0/content").asText()
                .replace("预约 ", "").replace(" 已通过", ""));
        assertNull(live.poll(200), "一次事件只应推送一次");

        // 同一收件人、同一事件重复写入只保留一条，提交后也只推送一次。
        Long submitEvent = db.queryForObject(
                "SELECT id FROM order_event WHERE order_id=? AND action='SUBMIT'", Long.class, bookingId);
        tx.executeWithoutResult(status -> {
            notifications.write(driverId, submitEvent, "重复事件提示");
            notifications.write(driverId, submitEvent, "重复事件提示");
        });
        assertEquals(1, count("notification WHERE event_id=?", submitEvent));
        assertEquals("{\"type\":\"INBOX_CHANGED\"}", live.next(3000));
        assertNull(live.poll(400), "重复事件不得重复推送");
        assertEquals(2, api("/messages?unread=true&size=5", token).at("/data/total").asInt());

        // 断线期间第二笔订单获批，消息仍落库；重新连接并认证后可以补读未读。
        live.close();
        Order second = orders.book(driver, UUID.randomUUID(), booking(start.plusDays(7)));
        Long secondId = Long.parseLong(second.id());
        assertEquals(OrderStatus.APPROVED,
                orders.decide(secondId, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null)).status());
        JsonNode offline = api("/messages?unread=true&size=5", token);
        assertEquals(3, offline.at("/data/total").asInt());
        assertEquals(second.orderNo(), offline.at("/data/items/0/content").asText()
                .replace("预约 ", "").replace(" 已通过", ""));
        assertTrue(offline.at("/data/items/0/content").asText().contains(second.orderNo()));

        // 连接断开后服务器应取消订阅；再次认证的新连接恢复刷新能力。
        String freshToken = token();
        InboxSocket reconnected = connect();
        reconnected.send(json.writeValueAsString(java.util.Map.of("type", "AUTH", "token", freshToken)));
        assertEquals("{\"type\":\"READY\"}", reconnected.next(5000));
        // 按协议客户端在 READY 后补查未读，这里再次读取确认补读数据不丢失。
        assertEquals(3, api("/messages?unread=true&size=5", freshToken).at("/data/total").asInt());
        assertEquals(0, count("notification WHERE recipient_id=? AND read_at IS NOT NULL", driverId));

        // 重新连接后的提交仍能收到刷新提示；提示本身从未携带正文或订单号。
        Long secondSubmit = db.queryForObject(
                "SELECT id FROM order_event WHERE order_id=? AND action='SUBMIT'", Long.class, secondId);
        tx.executeWithoutResult(status -> notifications.write(driverId, secondSubmit, "重连后的提示"));
        assertEquals("{\"type\":\"INBOX_CHANGED\"}", reconnected.next(3000));
        assertNull(reconnected.poll(200));
    }

    @Test
    void storeApprovalAndRejectionAreTimedWithReasonAndDeduplicatedAfterReconnect() throws Exception {
        prepareData();
        String branchName = tag + "-pickup";
        db.update("""
                INSERT INTO user_account(username,password_hash,nickname,role,status,store_id)
                VALUES (?,?,?,?,'ACTIVE',1)
                """, branchName, passwords.encode(password), branchName, "ADMIN");
        UserView pickup = sessions.login(branchName, password).user();
        assertEquals("ADMIN", pickup.role());
        assertEquals(1L, pickup.storeId());
        String driverToken = token();
        InboxSocket live = connect();
        live.send(json.writeValueAsString(java.util.Map.of("type", "AUTH", "token", driverToken)));
        assertEquals("{\"type\":\"READY\"}", live.next(5000));
        LocalDate start = availability.today().with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));

        Order first = orders.book(driver, UUID.randomUUID(), booking(start));
        long firstId = Long.parseLong(first.id());
        UUID approveKey = UUID.randomUUID();
        long approveStart = System.nanoTime();
        Order approved = orders.decide(firstId, pickup, approveKey, new Review(Decision.APPROVE, null));
        long approveCallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - approveStart);
        assertEquals(OrderStatus.APPROVED, approved.status());
        assertEquals("{\"type\":\"INBOX_CHANGED\"}", live.next(10_000));
        long approveVisibleMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - approveStart);
        assertTrue(approveVisibleMs < 10_000, "取车店审批通过后应 10 秒内可见，实际 " + approveVisibleMs + "ms");
        JsonNode one = api("/messages?unread=true&size=5", driverToken);
        assertEquals(1, one.at("/data/total").asInt());
        assertTrue(one.at("/data/items/0/content").asText().contains(first.orderNo()));
        assertTrue(one.at("/data/items/0/content").asText().contains("已通过"));

        // 同一审批键同内容重试返回原结果，不新增事件、消息或刷新提示。
        Order approveReplay = orders.decide(firstId, pickup, approveKey, new Review(Decision.APPROVE, null));
        assertEquals(first.id(), approveReplay.id());
        assertNull(live.poll(500), "重试审批不得重复推送");
        assertEquals(1, db.queryForObject("""
                SELECT COUNT(*) FROM notification n JOIN order_event e ON e.id=n.event_id
                WHERE e.order_id=? AND e.action='APPROVE'
                """, Integer.class, firstId));
        assertEquals(1, api("/messages?unread=true&size=5", driverToken).at("/data/total").asInt());

        Order second = orders.book(driver, UUID.randomUUID(), booking(start.plusDays(7)));
        long secondId = Long.parseLong(second.id());
        UUID rejectKey = UUID.randomUUID();
        long rejectStart = System.nanoTime();
        Order rejected = orders.decide(secondId, pickup, rejectKey,
                new Review(Decision.REJECT, "驾驶证已过期"));
        long rejectCallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - rejectStart);
        assertEquals(OrderStatus.REJECTED, rejected.status());
        assertEquals("{\"type\":\"INBOX_CHANGED\"}", live.next(10_000));
        long rejectVisibleMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - rejectStart);
        assertTrue(rejectVisibleMs < 10_000, "取车店拒绝后应 10 秒内可见，实际 " + rejectVisibleMs + "ms");
        JsonNode two = api("/messages?unread=true&size=5", driverToken);
        assertEquals(2, two.at("/data/total").asInt());
        String rejectedMessage = two.at("/data/items/0/content").asText();
        assertTrue(rejectedMessage.contains(second.orderNo()));
        assertTrue(rejectedMessage.contains("已拒绝"));
        assertTrue(rejectedMessage.contains("驾驶证已过期"));
        orders.decide(secondId, pickup, rejectKey, new Review(Decision.REJECT, "驾驶证已过期"));
        assertNull(live.poll(500), "拒绝重试不得重复推送");
        assertEquals(1, db.queryForObject("""
                SELECT COUNT(*) FROM notification n JOIN order_event e ON e.id=n.event_id
                WHERE e.order_id=? AND e.action='REJECT'
                """, Integer.class, secondId));

        // 断线期间的拒绝仍落库；重连 READY 后 HTTP 补读应恰好看到全部三条，无重复。
        live.close();
        Order third = orders.book(driver, UUID.randomUUID(), booking(start.plusDays(14)));
        long thirdId = Long.parseLong(third.id());
        orders.decide(thirdId, pickup, UUID.randomUUID(), new Review(Decision.REJECT, "车辆资料不完整"));
        JsonNode offline = api("/messages?unread=true&size=10", driverToken);
        assertEquals(3, offline.at("/data/total").asInt());
        String offlineMessage = offline.at("/data/items/0/content").asText();
        assertTrue(offlineMessage.contains(third.orderNo()));
        assertTrue(offlineMessage.contains("车辆资料不完整"));
        String freshToken = token();
        InboxSocket reconnected = connect();
        reconnected.send(json.writeValueAsString(java.util.Map.of("type", "AUTH", "token", freshToken)));
        assertEquals("{\"type\":\"READY\"}", reconnected.next(5000));
        JsonNode catchUp = api("/messages?unread=true&size=10", freshToken);
        assertEquals(3, catchUp.at("/data/total").asInt());
        assertEquals(3, catchUp.at("/data/items").size());
        assertEquals(1, db.queryForObject("""
                SELECT COUNT(*) FROM notification n JOIN order_event e ON e.id=n.event_id
                WHERE e.order_id=? AND e.action='REJECT'
                """, Integer.class, thirdId));
        System.out.printf("[T06] pickup approval notify=%dms (service %dms); rejection notify=%dms (service %dms)%n",
                approveVisibleMs, approveCallMs, rejectVisibleMs, rejectCallMs);
    }

    @Test
    void versionedRemindersSendOncePerOrderVersionAndKind() {
        prepareData();
        LocalDate start = availability.today().with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        Order order = orders.book(driver, UUID.randomUUID(), booking(start));
        long id = Long.parseLong(order.id());
        Instant now = Instant.now();
        db.update("UPDATE rental_order SET status='RENTING',start_at=?,end_at=?,start_date=?,end_date=? WHERE id=?",
                Timestamp.from(now.minusSeconds(3600)), Timestamp.from(now.plusSeconds(3600)),
                availability.today(), availability.today().plusDays(1), id);
        reminders.remindDue(id);
        assertEquals(1, count("notification n JOIN order_event e ON e.id=n.event_id "
                + "WHERE e.order_id=? AND e.action='REMINDER_DUE_SOON'", id));
        String content = db.queryForObject("SELECT n.content FROM notification n JOIN order_event e ON e.id=n.event_id "
                + "WHERE e.order_id=? AND e.action='REMINDER_DUE_SOON'", String.class, id);
        assertTrue(content.contains(order.orderNo()));
        reminders.remindDue(id);
        assertEquals(1, count("notification n JOIN order_event e ON e.id=n.event_id "
                + "WHERE e.order_id=? AND e.action='REMINDER_DUE_SOON'", id));

        db.update("UPDATE rental_order SET end_at=? WHERE id=?", Timestamp.from(now.minusSeconds(60)), id);
        reminders.remindDue(id);
        reminders.remindDue(id);
        assertEquals(1, count("notification n JOIN order_event e ON e.id=n.event_id "
                + "WHERE e.order_id=? AND e.action='REMINDER_OVERDUE'", id));

        db.update("UPDATE rental_order SET order_version=order_version+1,end_at=? WHERE id=?",
                Timestamp.from(now.plusSeconds(2 * 86400)), id);
        reminders.remindDue(id);
        assertEquals(1, count("notification n JOIN order_event e ON e.id=n.event_id "
                + "WHERE e.order_id=? AND e.action='REMINDER_DUE_SOON'", id));

        db.update("UPDATE rental_order SET order_version=order_version+1,end_at=? WHERE id=?",
                Timestamp.from(now.plusSeconds(7200)), id);
        reminders.remindDue(id);
        assertEquals(2, count("notification n JOIN order_event e ON e.id=n.event_id "
                + "WHERE e.order_id=? AND e.action='REMINDER_DUE_SOON'", id));
    }

    @Test
    void paymentAndRefundSuccessCreateSingleInboxMessages() throws Exception {
        prepareData();
        LocalDate start = availability.today().with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        Order order = orders.book(driver, UUID.randomUUID(), booking(start));
        long id = Long.parseLong(order.id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));
        payments.pay(driver, id, new Pay("INITIAL", false));
        assertEquals(1, count("notification n JOIN order_event e ON e.id=n.event_id "
                + "WHERE e.order_id=? AND e.action='PAYMENT_SUCCESS'", id));
        String content = db.queryForObject("SELECT n.content FROM notification n JOIN order_event e ON e.id=n.event_id "
                + "WHERE e.order_id=? AND e.action='PAYMENT_SUCCESS'", String.class, id);
        assertTrue(content.contains(order.orderNo()));

        payments.pay(driver, id, new Pay("INITIAL", false));
        assertEquals(1, count("notification n JOIN order_event e ON e.id=n.event_id "
                + "WHERE e.order_id=? AND e.action='PAYMENT_SUCCESS'", id));
        orders.cancel(id, driver, false, UUID.randomUUID(), new Cancellation("行程调整"));
        assertEquals(1, count("notification n JOIN order_event e ON e.id=n.event_id "
                + "WHERE e.order_id=? AND e.action='REFUND_SUCCESS'", id));
    }

    private int count(String query, Object... args) {
        return db.queryForObject("SELECT COUNT(*) FROM " + query, Integer.class, args);
    }

    /** 独立的小型 WebSocket 客户端，按消息分片累积后放入队列。 */
    private static final class InboxSocket implements AutoCloseable {
        final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        final BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
        final WebSocket socket;
        boolean closed;

        InboxSocket(int port) throws Exception {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            this.socket = client.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/api/v1/messages/stream"), new WebSocket.Listener() {
                        final StringBuilder partial = new StringBuilder();

                        @Override
                        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                            partial.append(data);
                            if (last) {
                                messages.offer(partial.toString());
                                partial.setLength(0);
                            }
                            webSocket.request(1);
                            return null;
                        }

                        @Override
                        public void onError(WebSocket webSocket, Throwable error) {
                            errors.offer(error);
                        }
                    })
                    .get(5, TimeUnit.SECONDS);
        }

        void send(String text) throws Exception {
            socket.sendText(text, true).get(3, TimeUnit.SECONDS);
        }

        String next(long timeoutMs) throws Exception {
            String value = messages.poll(timeoutMs, TimeUnit.MILLISECONDS);
            if (value == null) {
                Throwable error = errors.poll();
                if (error != null) throw new AssertionError("WebSocket 客户端错误", error);
            }
            return value;
        }

        String poll(long timeoutMs) throws Exception {
            return messages.poll(timeoutMs, TimeUnit.MILLISECONDS);
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS);
            } catch (Exception ex) {
                socket.abort();
            }
        }
    }
}
