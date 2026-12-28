package com.driveflow.modules.handover;

import com.driveflow.modules.order.Availability;
import com.driveflow.modules.order.OrderData.Booking;
import com.driveflow.modules.order.OrderData.Decision;
import com.driveflow.modules.order.OrderData.Review;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.settlement.SettlementService;
import com.driveflow.modules.statistics.StatisticsService;
import com.driveflow.modules.user.entity.Account.UserView;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flowable.engine.HistoryService;
import org.flowable.engine.RuntimeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.driveflow.modules.order.OrderStatus.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doReturn;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * D 模块集成验收：出车 / 还车 / 结算（T07）、事件越权（T08）、经营统计（T09）。
 * 仅在提供隔离 MySQL（RUN_MYSQL_TESTS=true）时执行，未连库时跳过。
 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {"DB_NAME=driveflow_test", "driveflow.demo-enabled=false"})
@AutoConfigureMockMvc
class DModuleIntegrationTest {

    @Autowired JdbcTemplate db;
    @Autowired OrderService orders;
    @Autowired HandoverService handovers;
    @Autowired SettlementService settlements;
    @Autowired StatisticsService statistics;
    @Autowired RuntimeService runtime;
    @Autowired HistoryService history;
    @MockitoSpyBean Availability calendar;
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

    @BeforeEach
    void setup() {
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
        booking = new Booking(dates.vehicleId(), start, dates.endDate(), quote.quoteFingerprint());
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
        db.update("DELETE FROM rental_order WHERE vehicle_id=?", car);
        db.update("DELETE FROM vehicle WHERE id=?", car);
        db.update("DELETE FROM pricing_version WHERE publisher_id=?", admin.id());
        db.update("DELETE k FROM idempotency_record k JOIN user_account u ON k.actor_id=u.id WHERE u.username LIKE ?", tag + "%");
        db.update("DELETE FROM file_asset WHERE storage_key LIKE 'test-handover-%'");
        db.update("DELETE FROM user_account WHERE username LIKE ?", tag + "%");
    }

    private long seedPhoto(String scope) {
        String key = "test-handover-" + UUID.randomUUID();
        db.update("""
                INSERT INTO file_asset(uploader_id,storage_key,mime_type,byte_size,scope)
                VALUES (?,?,?,?,?)
                """, Long.parseLong(admin.id()), key, "image/png", 128, scope);
        return db.queryForObject("SELECT id FROM file_asset WHERE storage_key=?", Long.class, key);
    }

    private long seedHandoverPhoto() {
        return seedPhoto("HANDOVER");
    }

    // 凭证非法时整单回滚：不留下 handover、handover_photo，订单也不进入 RENTING。
    private void assertCheckoutRejected(long orderId, List<String> photoIds, String expectedReason) {
        var error = assertThrows(ResponseStatusException.class, () -> handovers.checkout(admin, orderId,
                UUID.randomUUID(), new HandoverInput(12580, "出车车况良好", photoIds)));
        assertEquals(expectedReason, error.getReason());
        assertEquals(0, count("handover WHERE order_id=?", orderId));
        assertEquals(0, db.queryForObject("""
                SELECT COUNT(*) FROM handover_photo hp JOIN handover h ON hp.handover_id=h.id
                WHERE h.order_id=?
                """, Integer.class, orderId));
        assertNotEquals(RENTING, orders.detail(orderId, admin, true).status());
    }

    private int count(String sql, long id) {
        return db.queryForObject("SELECT COUNT(*) FROM " + sql, Integer.class, id);
    }

    @Test
    void checkoutReturnSettleKeepsOneReceiptAndFrozenFees() {
        var order = orders.book(driver, UUID.randomUUID(), booking);
        long id = Long.parseLong(order.id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));

        long photoId = seedHandoverPhoto();
        var out = handovers.checkout(admin, id, UUID.randomUUID(),
                new HandoverInput(12580, "出车车况良好", List.of(String.valueOf(photoId))));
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
        handovers.checkout(admin, id, UUID.randomUUID(), new HandoverInput(12580, "出车", List.of()));
        handovers.returnCar(admin, id, UUID.randomUUID(), new HandoverInput(12880, "还车", List.of()));
        settlements.settle(admin, id, UUID.randomUUID());

        var stats = statistics.stats(LocalDate.now().minusDays(7), LocalDate.now());
        assertNotNull(stats);
        assertTrue(stats.rentingCount() >= 0);
        assertTrue(stats.revenueByDay().stream().anyMatch(d -> Double.parseDouble(d.amount()) > 0));
    }

    @Test
    void blankPhotoIdIsRejectedInsteadOfSilentlySkipped() {
        var order = orders.book(driver, UUID.randomUUID(), booking);
        long id = Long.parseLong(order.id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));

        // 空数组仍是合法的“没有照片”；空白编号必须判非法，不能被当成“没有照片”继续交车。
        assertCheckoutRejected(id, List.of(""), "INVALID_PHOTO");
        assertCheckoutRejected(id, List.of(String.valueOf(seedHandoverPhoto()), "   "), "INVALID_PHOTO");
    }

    @Test
    void unknownPhotoIdIsRejected() {
        var order = orders.book(driver, UUID.randomUUID(), booking);
        long id = Long.parseLong(order.id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));

        assertCheckoutRejected(id, List.of("999999999"), "INVALID_PHOTO");
    }

    @Test
    void photoOfWrongScopeIsRejected() {
        var order = orders.book(driver, UUID.randomUUID(), booking);
        long id = Long.parseLong(order.id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));

        assertCheckoutRejected(id, List.of(String.valueOf(seedPhoto("VEHICLE"))), "INVALID_PHOTO");
    }

    @Test
    void photoIdsIsRequiredByContract() throws Exception {
        var order = orders.book(driver, UUID.randomUUID(), booking);
        long id = Long.parseLong(order.id());
        orders.decide(id, admin, UUID.randomUUID(), new Review(Decision.APPROVE, null));

        // OpenAPI 把 photoIds 列为必填，省略该字段应是 400，而不是当成没有照片。
        http.perform(post("/api/v1/admin/orders/" + id + "/checkout")
                        .with(as(admin))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"mileageKm\":12580,\"condition\":\"出车车况良好\"}"))
                .andExpect(status().isBadRequest());

        assertEquals(0, count("handover WHERE order_id=?", id));
    }

    private org.springframework.test.web.servlet.request.RequestPostProcessor as(UserView actor) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }
}
