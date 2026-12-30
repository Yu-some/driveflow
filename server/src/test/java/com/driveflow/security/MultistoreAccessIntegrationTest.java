package com.driveflow.security;

import com.driveflow.modules.handover.HandoverService;
import com.driveflow.modules.order.Availability;
import com.driveflow.modules.order.OrderData.Booking;
import com.driveflow.modules.order.OrderData.Dates;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.settlement.SettlementService;
import com.driveflow.modules.store.StoreController;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.license.DriverLicenseData.Eligibility;
import com.driveflow.modules.user.license.DriverLicenseService;
import com.driveflow.modules.user.service.CouponWalletService;
import com.driveflow.modules.user.service.MemberService;
import com.driveflow.modules.user.service.SessionService;
import com.fasterxml.jackson.databind.JsonNode;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * T11 / T15 / NFR41：使用真实签名的 JWT 验证总部、取车店、约定还车店、无关店的接口边界，
 * 以及调店、解绑后的旧会话失效与跨店私有凭证隔离。
 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {
        "DB_NAME=driveflow_test", "driveflow.demo-enabled=false",
        "driveflow.file-storage-dir=target/multistore-test-files"
})
@AutoConfigureMockMvc
class MultistoreAccessIntegrationTest {
    @org.springframework.beans.factory.annotation.Autowired com.driveflow.modules.settlement.PaymentService cashier;
    static final byte[] TINY_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAANUlEQVR4nGPkyP7FgAoed7IyMDAwYRVFl4CLokggiyIk0EShEpiiDAwMjK+//McUxeIqOAAA6EsNAFH60G4AAAAASUVORK5CYII=");
    static final long PICKUP_STORE = 1L, RETURN_STORE = 2L, UNRELATED_STORE = 3L;

    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder passwords;
    @Autowired SessionService sessions;
    @Autowired OrderService orders;
    @Autowired HandoverService handovers;
    @Autowired SettlementService settlements;
    @Autowired StoreController stores;
    @Autowired MemberService members;
    @Autowired CouponWalletService couponWallet;
    @Autowired Availability availability;
    @Autowired RuntimeService runtime;
    @Autowired HistoryService history;
    @MockitoSpyBean DriverLicenseService licenses;

    final String tag = "ms-" + UUID.randomUUID().toString().substring(0, 8);
    final String password = "only-a-multistore-fixture";
    final Path storage = Path.of("target/multistore-test-files").toAbsolutePath().normalize();
    final List<Long> accounts = new ArrayList<>();
    final List<Long> uploaded = new ArrayList<>();
    UserView headquarters, pickup, receiver, unrelated, driver, other;
    long car, pricingId;

    private UserView account(String suffix, String role, Long storeId) {
        String name = tag + "-" + suffix;
        db.update("""
                INSERT INTO user_account(username,password_hash,nickname,role,status,store_id)
                VALUES (?,?,?,?,'ACTIVE',?)
                """, name, passwords.encode(password), name, role, storeId);
        long id = db.queryForObject("SELECT id FROM user_account WHERE username=?", Long.class, name);
        accounts.add(id);
        return new UserView(String.valueOf(id), name, name, null, role, "ACTIVE", storeId);
    }

    private String token(UserView actor) {
        return sessions.login(actor.username(), password).accessToken();
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private void prepareStores() {
        db.update("""
                INSERT INTO store(id,city,name,address,phone) VALUES
                  (2,'天津','多门店回归还车店','回归测试地址','022-00000002'),
                  (3,'天津','多门店回归无关店','回归测试地址','022-00000003')
                ON DUPLICATE KEY UPDATE id=store.id
                """);
        db.update("""
                INSERT INTO store_time_slot(store_id,start_hour)
                SELECT s.id,h.start_hour FROM store s JOIN store_time_slot h ON h.store_id=1
                WHERE s.id IN (2,3)
                ON DUPLICATE KEY UPDATE capacity=store_time_slot.capacity
                """);
    }

    @BeforeEach
    void setup() {
        prepareStores();
        headquarters = account("hq", "ADMIN", null);
        pickup = account("pickup", "ADMIN", PICKUP_STORE);
        receiver = account("receiver", "ADMIN", RETURN_STORE);
        unrelated = account("unrelated", "ADMIN", UNRELATED_STORE);
        driver = account("driver", "USER", null);
        other = account("other", "USER", null);
        db.update("""
                INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id)
                VALUES (?, '回归品牌', '回归车型', 'SUV', 5, 300, 'LISTED', ?, ?)
                """, tag, PICKUP_STORE, PICKUP_STORE);
        car = db.queryForObject("SELECT id FROM vehicle WHERE plate_no=?", Long.class, tag);
        db.update("""
                INSERT INTO vehicle_status_history(vehicle_id,status,valid_from)
                VALUES (?, 'LISTED', CURRENT_TIMESTAMP(3))
                """, car);
        db.update("""
                INSERT INTO pricing_version(version_no,weekend_rate,tiers,publisher_id)
                SELECT COALESCE(MAX(version_no),0)+1,1.2,'[{"minDays":7,"rate":0.90}]',? FROM pricing_version
                """, Long.parseLong(headquarters.id()));
        pricingId = db.queryForObject(
                "SELECT id FROM pricing_version WHERE publisher_id=? ORDER BY id DESC LIMIT 1",
                Long.class, Long.parseLong(headquarters.id()));
        org.mockito.Mockito.doReturn(new com.driveflow.modules.user.license.DriverLicenseData.Eligibility(
                "ELIGIBLE", true, false, "C1", availability.today().plusYears(1)))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
    }

    @AfterEach
    void cleanup() {
        if (headquarters == null) return;
        for (String process : db.queryForList("SELECT process_id FROM rental_order WHERE vehicle_id=?",
                String.class, car)) {
            if (process == null) continue;
            if (runtime.createProcessInstanceQuery().processInstanceId(process).count() > 0)
                runtime.deleteProcessInstance(process, "test cleanup");
            history.deleteHistoricProcessInstance(process);
        }
        db.update("""
                DELETE n FROM notification n JOIN order_event e ON n.event_id=e.id
                JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id=?
                """, car);
        db.update("UPDATE payment_entry p JOIN rental_order o ON p.order_id=o.id SET p.source_entry_id=NULL WHERE o.vehicle_id=?", car);
        db.update("DELETE p FROM payment_entry p JOIN rental_order o ON p.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("""
                DELETE hp FROM handover_photo hp JOIN handover h ON h.id=hp.handover_id
                WHERE h.order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)
                """, car);
        db.update("DELETE h FROM handover h WHERE h.order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE s FROM settlement s WHERE s.order_id IN (SELECT id FROM rental_order WHERE vehicle_id=?)", car);
        db.update("DELETE e FROM order_event e JOIN rental_order o ON e.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("""
                DELETE e FROM service_request_event e JOIN service_request r ON r.id=e.request_id
                JOIN rental_order o ON o.id=r.order_id WHERE o.vehicle_id=?
                """, car);
        db.update("""
                DELETE r FROM service_request r JOIN rental_order o ON o.id=r.order_id WHERE o.vehicle_id=?
                """, car);
        db.update("DELETE r FROM return_appointment r JOIN rental_order o ON r.order_id=o.id WHERE o.vehicle_id=?", car);
        db.update("DELETE p FROM loyalty_point_entry p JOIN rental_order o ON o.id=p.order_id WHERE o.vehicle_id=?", car);
        db.update("DELETE v FROM order_review v JOIN rental_order o ON o.id=v.order_id WHERE o.vehicle_id=?", car);
        db.update("DELETE FROM vehicle_favorite WHERE vehicle_id=?", car);
        db.update("DELETE FROM user_coupon WHERE user_id IN (SELECT id FROM user_account WHERE username LIKE ?)", tag + "-%");
        db.update("DELETE FROM vehicle_transfer WHERE vehicle_id=?", car);
        db.update("DELETE FROM rental_order WHERE vehicle_id=?", car);
        db.update("DELETE FROM vehicle_status_history WHERE vehicle_id=?", car);
        db.update("DELETE FROM vehicle WHERE id=?", car);
        db.update("DELETE FROM pricing_version WHERE id=?", pricingId);
        for (long fileId : uploaded) {
            for (String key : db.queryForList("SELECT storage_key FROM file_asset WHERE id=?", String.class, fileId)) {
                try {
                    Files.deleteIfExists(storage.resolve(key).normalize());
                } catch (Exception ignored) {
                    // 隔离测试目录位于 target；清理失败不覆盖断言。
                }
            }
            db.update("DELETE FROM handover_photo WHERE file_id=?", fileId);
            db.update("DELETE FROM admin_audit WHERE target_type='FILE' AND target_id=?", fileId);
            db.update("DELETE FROM file_asset WHERE id=?", fileId);
        }
        for (long account : accounts) {
            db.update("DELETE FROM admin_audit WHERE actor_id=? OR (target_type='USER' AND target_id=?)", account, account);
            db.update("DELETE FROM idempotency_record WHERE actor_id=?", account);
        }
        db.update("DELETE FROM user_account WHERE username LIKE ?", tag + "-%");
    }

    private long book(long pickupStore, long returnStore) {
        var start = availability.today();
        Dates dates = new Dates(String.valueOf(car), start, start.plusDays(7), pickupStore, returnStore);
        var quote = orders.quote(dates);
        return Long.parseLong(orders.book(driver, UUID.randomUUID(),
                new Booking(dates.vehicleId(), start, dates.endDate(), quote.quoteFingerprint(),
                        pickupStore, returnStore)).id());
    }

    @Test
    void bookingRequiresDriverLicenseBeforeOrderIsCreated() {
        var start = availability.today();
        Dates dates = new Dates(String.valueOf(car), start, start.plusDays(7), PICKUP_STORE, RETURN_STORE);
        var quote = orders.quote(dates, Long.valueOf(driver.id()));
        Booking booking = new Booking(dates.vehicleId(), start, dates.endDate(), quote.quoteFingerprint(),
                PICKUP_STORE, RETURN_STORE);
        int before = db.queryForObject("SELECT COUNT(*) FROM rental_order WHERE vehicle_id=?", Integer.class, car);
        org.mockito.Mockito.doReturn(new com.driveflow.modules.user.license.DriverLicenseData.Eligibility(
                "LICENSE_REQUIRED", false, false, null, null))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        var denied = assertThrows(ResponseStatusException.class,
                () -> orders.book(driver, UUID.randomUUID(), booking));
        assertEquals(409, denied.getStatusCode().value());
        assertEquals("LICENSE_REQUIRED", denied.getReason());
        assertEquals(before, db.queryForObject("SELECT COUNT(*) FROM rental_order WHERE vehicle_id=?", Integer.class, car));
        org.mockito.Mockito.doReturn(new com.driveflow.modules.user.license.DriverLicenseData.Eligibility(
                "ELIGIBLE", true, false, "C1", dates.endDate()))
                .when(licenses).eligibility(org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        var created = orders.book(driver, UUID.randomUUID(), booking);
        assertEquals(com.driveflow.modules.order.OrderStatus.PENDING, created.status());
        assertEquals(before + 1, db.queryForObject("SELECT COUNT(*) FROM rental_order WHERE vehicle_id=?", Integer.class, car));
    }

    private MvcResult getWith(String path, String token) throws Exception {
        return http.perform(get(path).header("Authorization", bearer(token))).andReturn();
    }

    private MvcResult postJson(String path, String token, String body, boolean idempotent) throws Exception {
        var request = post(path).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON);
        if (idempotent) request.header("Idempotency-Key", UUID.randomUUID().toString());
        return http.perform(request.content(body)).andReturn();
    }

    private String errorCode(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray()).path("code").asText();
    }

    private boolean listsOrder(String token, long id) throws Exception {
        MvcResult result = getWith("/api/v1/admin/orders?size=100", token);
        assertEquals(200, result.getResponse().getStatus());
        for (JsonNode item : json.readTree(result.getResponse().getContentAsByteArray()).at("/data/items")) {
            if (item.path("id").asText().equals(String.valueOf(id))) return true;
        }
        return false;
    }

    private boolean listsReservationTask(String token, long id, String scope) throws Exception {
        MvcResult result = getWith("/api/v1/admin/tasks?size=100&scope=" + scope, token);
        assertEquals(200, result.getResponse().getStatus());
        for (JsonNode item : json.readTree(result.getResponse().getContentAsByteArray()).at("/data/items")) {
            if (item.path("orderId").asText().equals(String.valueOf(id))) return true;
        }
        return false;
    }

    private long uploadPhoto(String token) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "handover.png", "image/png", TINY_PNG);
        MvcResult result = http.perform(multipart("/api/v1/files").file(file)
                        .param("scope", "HANDOVER").header("Authorization", bearer(token)))
                .andReturn();
        assertEquals(201, result.getResponse().getStatus());
        long id = Long.parseLong(json.readTree(result.getResponse().getContentAsByteArray())
                .at("/data/id").asText());
        uploaded.add(id);
        return id;
    }

    private long uploadUserServicePhoto(String token) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "service-request.png", "image/png", TINY_PNG);
        MvcResult result = http.perform(multipart("/api/v1/me/files").file(file)
                        .param("scope", "SERVICE_REQUEST").header("Authorization", bearer(token)))
                .andReturn();
        assertEquals(201, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        long id = Long.parseLong(json.readTree(result.getResponse().getContentAsByteArray())
                .at("/data/id").asText());
        uploaded.add(id);
        return id;
    }

    @Test
    void headquartersAssignsMovesAndUnbindsWithOldSessionRevocation() throws Exception {
        String oldUserToken = token(driver);
        String hqToken = token(headquarters);
        assertEquals(200, getWith("/api/v1/me", oldUserToken).getResponse().getStatus());
        String assignment = "/api/v1/admin/store-managers";
        String user = "{\"userId\":" + driver.id();

        MvcResult assigned = postJson(assignment, hqToken, user + ",\"storeId\":1}", false);
        assertEquals(200, assigned.getResponse().getStatus());
        assertEquals(401, getWith("/api/v1/me", oldUserToken).getResponse().getStatus());
        var storeOne = sessions.login(driver.username(), password);
        assertEquals("ADMIN", storeOne.user().role());
        assertEquals(PICKUP_STORE, storeOne.user().storeId());
        assertEquals(1, json.readTree(getWith("/api/v1/admin/network", storeOne.accessToken())
                .getResponse().getContentAsByteArray()).at("/data/branches").size());
        assertEquals(403, getWith("/api/v1/admin/users", storeOne.accessToken()).getResponse().getStatus());
        ResponseStatusException direct = assertThrows(ResponseStatusException.class,
                () -> stores.assign(storeOne.user(), new StoreController.Assignment(Long.parseLong(driver.id()), 2L)));
        assertEquals(403, direct.getStatusCode().value());

        MvcResult missing = postJson(assignment, hqToken, user + "}", false);
        assertEquals(400, missing.getResponse().getStatus());
        assertEquals(PICKUP_STORE, db.queryForObject("SELECT store_id FROM user_account WHERE id=?",
                Long.class, Long.parseLong(driver.id())));

        assertEquals(200, postJson(assignment, hqToken, user + ",\"storeId\":2}", false).getResponse().getStatus());
        assertEquals(401, getWith("/api/v1/admin/network", storeOne.accessToken()).getResponse().getStatus());
        var storeTwo = sessions.login(driver.username(), password);
        assertEquals(RETURN_STORE, storeTwo.user().storeId());
        MvcResult onlyStoreTwo = getWith("/api/v1/admin/network", storeTwo.accessToken());
        assertEquals(200, onlyStoreTwo.getResponse().getStatus());
        assertEquals(RETURN_STORE, json.readTree(onlyStoreTwo.getResponse().getContentAsByteArray())
                .at("/data/branches/0/id").asLong());

        MvcResult hqAttempt = postJson(assignment, hqToken,
                "{\"userId\":" + headquarters.id() + ",\"storeId\":2}", false);
        assertEquals(409, hqAttempt.getResponse().getStatus());
        assertEquals("INVALID_ACCOUNT", errorCode(hqAttempt));
        var hqRow = db.queryForMap("SELECT role, store_id, token_version FROM user_account WHERE id=?",
                Long.parseLong(headquarters.id()));
        assertEquals("ADMIN", hqRow.get("role"));
        assertNull(hqRow.get("store_id"));

        assertEquals(200, postJson(assignment, hqToken, user + ",\"storeId\":null}", false).getResponse().getStatus());
        assertEquals(401, getWith("/api/v1/me", storeTwo.accessToken()).getResponse().getStatus());
        var ordinary = sessions.login(driver.username(), password);
        assertEquals("USER", ordinary.user().role());
        assertNull(ordinary.user().storeId());
        assertEquals(403, getWith("/api/v1/admin/network", ordinary.accessToken()).getResponse().getStatus());
        assertEquals(403, getWith("/api/v1/admin/orders", ordinary.accessToken()).getResponse().getStatus());
        assertEquals(3, db.queryForObject(
                "SELECT COUNT(*) FROM admin_audit WHERE action='STORE_MANAGER' AND target_type='USER' AND target_id=?",
                Integer.class, Long.parseLong(driver.id())));
        String audit = String.valueOf(db.queryForList(
                "SELECT summary FROM admin_audit WHERE action='STORE_MANAGER' AND target_id=?",
                String.class, Long.parseLong(driver.id())));
        assertFalse(audit.contains(password));
        assertFalse(audit.contains("Bearer"));
    }

    @Test
    void fourStoreRolesGateOrderActionsAndLinkedEvidence() throws Exception {
        long id = book(PICKUP_STORE, RETURN_STORE);
        String hqToken = token(headquarters), pickupToken = token(pickup), receiverToken = token(receiver);
        String unrelatedToken = token(unrelated), driverToken = token(driver), otherToken = token(other);
        String order = "/api/v1/admin/orders/" + id;

        assertEquals(200, getWith(order, hqToken).getResponse().getStatus());
        assertEquals(200, getWith(order, pickupToken).getResponse().getStatus());
        assertEquals(200, getWith(order, receiverToken).getResponse().getStatus());
        MvcResult hidden = getWith(order, unrelatedToken);
        assertEquals(404, hidden.getResponse().getStatus());
        assertEquals("ORDER_NOT_FOUND", errorCode(hidden));
        assertFalse(hidden.getResponse().getContentAsString().contains("orderNo"));
        assertEquals(200, getWith("/api/v1/orders/" + id, driverToken).getResponse().getStatus());
        assertEquals(404, getWith("/api/v1/orders/" + id, otherToken).getResponse().getStatus());
        assertEquals(404, getWith(order + "/events", unrelatedToken).getResponse().getStatus());
        assertEquals(404, getWith(order + "/process", unrelatedToken).getResponse().getStatus());

        assertTrue(listsOrder(hqToken, id));
        assertTrue(listsOrder(pickupToken, id));
        assertTrue(listsOrder(receiverToken, id));
        assertFalse(listsOrder(unrelatedToken, id));
        assertTrue(listsReservationTask(hqToken, id, "PENDING"));
        assertTrue(listsReservationTask(pickupToken, id, "PENDING"));
        assertFalse(listsReservationTask(receiverToken, id, "PENDING"));
        assertFalse(listsReservationTask(unrelatedToken, id, "PENDING"));

        String decision = order + "/decision";
        assertEquals(403, postJson(decision, receiverToken, "{\"decision\":\"APPROVE\"}", true)
                .getResponse().getStatus());
        assertEquals(403, postJson(decision, unrelatedToken, "{\"decision\":\"REJECT\",\"reason\":\"越权\"}", true)
                .getResponse().getStatus());
        assertEquals(403, postJson(decision, driverToken, "{\"decision\":\"APPROVE\"}", true)
                .getResponse().getStatus());
        assertEquals("PENDING", db.queryForObject("SELECT status FROM rental_order WHERE id=?", String.class, id));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM order_event WHERE order_id=?", Integer.class, id));
        MvcResult approved = postJson(decision, pickupToken, "{\"decision\":\"APPROVE\"}", true);
        assertEquals(200, approved.getResponse().getStatus());
        assertEquals("APPROVED", json.readTree(approved.getResponse().getContentAsByteArray()).at("/data/status").asText());
        assertFalse(listsReservationTask(pickupToken, id, "PENDING"));
        assertTrue(listsReservationTask(pickupToken, id, "DONE"));
        assertFalse(listsReservationTask(receiverToken, id, "DONE"));

        long photoId = uploadPhoto(pickupToken);
        assertEquals(404, getWith("/api/v1/files/" + photoId, receiverToken).getResponse().getStatus());
        assertEquals(404, getWith("/api/v1/files/" + photoId, unrelatedToken).getResponse().getStatus());
        String checkoutBody = "{\"mileageKm\":12000,\"condition\":\"取车车况良好\",\"photoIds\":[\""
                + photoId + "\"]}";
        cashier.pay(driver, id, new com.driveflow.modules.settlement.PaymentData.Pay("INITIAL", false));
        assertEquals(403, postJson(order + "/checkout", receiverToken, checkoutBody, true).getResponse().getStatus());
        assertEquals(403, postJson(order + "/checkout", unrelatedToken, checkoutBody, true).getResponse().getStatus());
        MvcResult checkedOut = postJson(order + "/checkout", pickupToken, checkoutBody, true);
        assertEquals(200, checkedOut.getResponse().getStatus());
        assertEquals("RENTING", json.readTree(checkedOut.getResponse().getContentAsByteArray())
                .at("/data/status").asText());

        assertEquals(200, getWith("/api/v1/files/" + photoId, driverToken).getResponse().getStatus());
        assertEquals(200, getWith("/api/v1/files/" + photoId, pickupToken).getResponse().getStatus());
        assertEquals(200, getWith("/api/v1/files/" + photoId, receiverToken).getResponse().getStatus());
        assertEquals(200, getWith("/api/v1/files/" + photoId, hqToken).getResponse().getStatus());
        assertEquals(404, getWith("/api/v1/files/" + photoId, unrelatedToken).getResponse().getStatus());
        assertEquals(404, getWith("/api/v1/files/" + photoId, otherToken).getResponse().getStatus());
        assertEquals(401, http.perform(get("/api/v1/files/" + photoId)).andReturn().getResponse().getStatus());

        String returnBody = "{\"mileageKm\":12300,\"condition\":\"还车车况正常\",\"photoIds\":[]}";
        assertEquals(403, postJson(order + "/return", pickupToken, returnBody, true).getResponse().getStatus());
        assertEquals(403, postJson(order + "/return", unrelatedToken, returnBody, true).getResponse().getStatus());
        MvcResult returned = postJson(order + "/return", receiverToken, returnBody, true);
        assertEquals(200, returned.getResponse().getStatus());
        assertEquals("RETURNED", json.readTree(returned.getResponse().getContentAsByteArray())
                .at("/data/status").asText());

        assertEquals(403, postJson(order + "/settle", pickupToken, "{}", true).getResponse().getStatus());
        assertEquals(403, postJson(order + "/settle", unrelatedToken, "{}", true).getResponse().getStatus());
        MvcResult settled = postJson(order + "/settle", receiverToken, "{}", true);
        assertEquals(200, settled.getResponse().getStatus());
        assertEquals("SETTLED", json.readTree(settled.getResponse().getContentAsByteArray())
                .at("/data/status").asText());
        assertEquals(404, getWith(order, unrelatedToken).getResponse().getStatus());
        assertEquals(200, getWith(order, receiverToken).getResponse().getStatus());

        db.update("""
                INSERT INTO vehicle_transfer(vehicle_id,from_store_id,to_store_id,operator_id,status)
                VALUES (?,?,?,?,'PENDING')
                """, car, RETURN_STORE, PICKUP_STORE, Long.parseLong(receiver.id()));
        long transfer = db.queryForObject(
                "SELECT id FROM vehicle_transfer WHERE vehicle_id=? AND status='PENDING'", Long.class, car);
        assertEquals(403, postJson("/api/v1/admin/transfers/" + transfer + "/decision", pickupToken,
                "{\"approve\":true}", false).getResponse().getStatus());
        ResponseStatusException direct = assertThrows(ResponseStatusException.class,
                () -> stores.review(pickup, transfer, new StoreController.Decision(true)));
        assertEquals(403, direct.getStatusCode().value());
        assertEquals("PENDING", db.queryForObject("SELECT status FROM vehicle_transfer WHERE id=?",
                String.class, transfer));
        MvcResult moved = postJson("/api/v1/admin/transfers/" + transfer + "/decision", hqToken,
                "{\"approve\":true}", false);
        assertEquals(200, moved.getResponse().getStatus());
        assertEquals("COMPLETED", db.queryForObject("SELECT status FROM vehicle_transfer WHERE id=?",
                String.class, transfer));
        assertEquals(PICKUP_STORE, db.queryForObject("SELECT current_store_id FROM vehicle WHERE id=?",
                Long.class, car));
    }

    @Test
    void branchUploaderLosesPrivateEvidenceAccessAfterLinkToUnrelatedOrder() throws Exception {
        long id = book(PICKUP_STORE, RETURN_STORE);
        MvcResult userUpload = http.perform(multipart("/api/v1/files")
                        .file(new MockMultipartFile("file", "user.png", "image/png", TINY_PNG))
                        .param("scope", "HANDOVER").header("Authorization", bearer(token(driver)))).andReturn();
        assertEquals(403, userUpload.getResponse().getStatus());
        String pickupToken = token(pickup), receiverToken = token(receiver), unrelatedToken = token(unrelated);
        String hqToken = token(headquarters), driverToken = token(driver);
        assertEquals(200, postJson("/api/v1/admin/orders/" + id + "/decision", pickupToken,
                "{\"decision\":\"APPROVE\"}", true).getResponse().getStatus());
        long wrongStoreUpload = uploadPhoto(unrelatedToken);
        assertEquals(200, getWith("/api/v1/files/" + wrongStoreUpload, unrelatedToken).getResponse().getStatus());
        assertEquals(404, getWith("/api/v1/files/" + wrongStoreUpload, receiverToken).getResponse().getStatus());

        String checkout = "{\"mileageKm\":12000,\"condition\":\"总部代录\",\"photoIds\":[\""
                + wrongStoreUpload + "\"]}";
        cashier.pay(driver, id, new com.driveflow.modules.settlement.PaymentData.Pay("INITIAL", false));
        MvcResult result = postJson("/api/v1/admin/orders/" + id + "/checkout", hqToken, checkout, true);
        assertEquals(200, result.getResponse().getStatus());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM handover_photo WHERE file_id=?",
                Integer.class, wrongStoreUpload));
        assertEquals(404, getWith("/api/v1/files/" + wrongStoreUpload, unrelatedToken).getResponse().getStatus());
        assertEquals(200, getWith("/api/v1/files/" + wrongStoreUpload, receiverToken).getResponse().getStatus());
        assertEquals(200, getWith("/api/v1/files/" + wrongStoreUpload, pickupToken).getResponse().getStatus());
        assertEquals(200, getWith("/api/v1/files/" + wrongStoreUpload, driverToken).getResponse().getStatus());
        assertEquals(200, getWith("/api/v1/files/" + wrongStoreUpload, hqToken).getResponse().getStatus());
    }

    @Test
    void storeLedgerEndpointUsesAuthenticatedStoreScope() throws Exception {
        String day = availability.today().toString();
        String ledger = "/api/v1/admin/statistics/stores?startDate=" + day + "&endDate=" + day;
        String hqToken = token(headquarters), pickupToken = token(pickup), receiverToken = token(receiver);
        String unrelatedToken = token(unrelated);

        MvcResult all = getWith(ledger, hqToken);
        assertEquals(200, all.getResponse().getStatus());
        JsonNode allData = json.readTree(all.getResponse().getContentAsByteArray()).get("data");
        List<Long> visible = new ArrayList<>();
        allData.at("/branches").forEach(branch -> visible.add(branch.get("storeId").asLong()));
        assertTrue(visible.containsAll(List.of(PICKUP_STORE, RETURN_STORE, UNRELATED_STORE)), visible.toString());

        for (UserView actor : List.of(pickup, receiver, unrelated)) {
            MvcResult own = getWith(ledger, token(actor));
            assertEquals(200, own.getResponse().getStatus(), actor.username());
            JsonNode data = json.readTree(own.getResponse().getContentAsByteArray()).get("data");
            assertEquals(1, data.at("/branches").size(), actor.username());
            JsonNode row = data.at("/branches/0");
            assertEquals(actor.storeId().longValue(), row.get("storeId").asLong());
            assertEquals(row.get("revenue").asText(), data.get("revenueTotal").asText());
            assertEquals(row.get("settledCount").asInt(), data.get("settledTotal").asInt());
            assertEquals(row.get("rentingCount").asInt(), data.get("rentingTotal").asInt());
            assertEquals(row.get("relocationCount").asInt(), data.get("relocationTotal").asInt());
        }

        // 原有全公司区间经营统计仍仅总部可调用。
        String company = "/api/v1/admin/statistics?startDate=" + day + "&endDate=" + day;
        assertEquals(403, getWith(company, pickupToken).getResponse().getStatus());
        assertEquals(200, getWith(company, hqToken).getResponse().getStatus());
        assertEquals(401, http.perform(get(ledger)).andReturn().getResponse().getStatus());
    }

    @Test
    void rentingUserCanSubmitServiceRequestsWithStoreScopedHandling() throws Exception {
        long id = book(PICKUP_STORE, RETURN_STORE);
        String pickupToken = token(pickup), receiverToken = token(receiver), hqToken = token(headquarters);
        String unrelatedToken = token(unrelated), driverToken = token(driver), otherToken = token(other);
        assertEquals(200, postJson("/api/v1/admin/orders/" + id + "/decision", pickupToken,
                "{\"decision\":\"APPROVE\"}", true).getResponse().getStatus());
        cashier.pay(driver, id, new com.driveflow.modules.settlement.PaymentData.Pay("INITIAL", false));
        assertEquals(200, postJson("/api/v1/admin/orders/" + id + "/checkout", pickupToken,
                "{\"mileageKm\":12000,\"condition\":\"正常\",\"photoIds\":[]}", true).getResponse().getStatus());

        String submit = "/api/v1/orders/" + id + "/service-requests";
        String rescue = "{\"type\":\"RESCUE\",\"locationNote\":\"回归测试路段 K1\",\"description\":\"仪表报警，申请模拟救援\"}";
        String key = UUID.randomUUID().toString();
        MvcResult created = http.perform(post(submit).header("Authorization", bearer(driverToken))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(rescue)).andReturn();
        assertEquals(201, created.getResponse().getStatus(), created.getResponse().getContentAsString());
        long requestId = json.readTree(created.getResponse().getContentAsByteArray()).at("/data/id").asLong();
        assertEquals("SUBMITTED", json.readTree(created.getResponse().getContentAsByteArray()).at("/data/status").asText());
        MvcResult replay = http.perform(post(submit).header("Authorization", bearer(driverToken))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(rescue)).andReturn();
        assertEquals(requestId, json.readTree(replay.getResponse().getContentAsByteArray()).at("/data/id").asLong());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM service_request WHERE order_id=?", Integer.class, id));
        MvcResult reused = http.perform(post(submit).header("Authorization", bearer(driverToken))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content(rescue.replace("模拟救援", "修改内容"))).andReturn();
        assertEquals(409, reused.getResponse().getStatus());
        assertEquals("KEY_REUSED", errorCode(reused));
        assertEquals(400, postJson(submit, driverToken,
                "{\"type\":\"OTHER\",\"locationNote\":\"x\",\"description\":\"x\"}", true).getResponse().getStatus());

        assertEquals(200, getWith(submit, driverToken).getResponse().getStatus());
        assertEquals(404, getWith(submit, otherToken).getResponse().getStatus());
        String adminList = "/api/v1/admin/service-requests?size=100";
        assertEquals(0, json.readTree(getWith(adminList, pickupToken).getResponse().getContentAsByteArray())
                .at("/data/total").asInt());
        assertEquals(1, json.readTree(getWith(adminList, receiverToken).getResponse().getContentAsByteArray())
                .at("/data/total").asInt());
        assertEquals(0, json.readTree(getWith(adminList, unrelatedToken).getResponse().getContentAsByteArray())
                .at("/data/total").asInt());
        assertEquals(1, json.readTree(getWith(adminList, hqToken).getResponse().getContentAsByteArray())
                .at("/data/total").asInt());

        String decision = "/api/v1/admin/service-requests/" + requestId + "/decision";
        String accept = "{\"action\":\"ACCEPT\",\"feedback\":\"已登记，正在模拟派单\"}";
        assertEquals(404, postJson(decision, unrelatedToken, accept, true).getResponse().getStatus());
        assertEquals(404, postJson(decision, pickupToken, accept, true).getResponse().getStatus());
        assertEquals(403, postJson(decision, driverToken, accept, true).getResponse().getStatus());
        String acceptKey = UUID.randomUUID().toString();
        MvcResult accepted = http.perform(post(decision).header("Authorization", bearer(receiverToken))
                .header("Idempotency-Key", acceptKey).contentType(MediaType.APPLICATION_JSON).content(accept)).andReturn();
        assertEquals(200, accepted.getResponse().getStatus(), accepted.getResponse().getContentAsString());
        assertEquals("ACCEPTED", json.readTree(accepted.getResponse().getContentAsByteArray()).at("/data/status").asText());
        MvcResult acceptReplay = http.perform(post(decision).header("Authorization", bearer(receiverToken))
                .header("Idempotency-Key", acceptKey).contentType(MediaType.APPLICATION_JSON).content(accept)).andReturn();
        assertEquals("ACCEPTED", json.readTree(acceptReplay.getResponse().getContentAsByteArray()).at("/data/status").asText());
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM service_request_event WHERE request_id=?",
                Integer.class, requestId));

        MvcResult closed = postJson(decision, receiverToken,
                "{\"action\":\"CLOSE\",\"feedback\":\"模拟救援已办结，车辆状态正常\"}", true);
        assertEquals(200, closed.getResponse().getStatus());
        assertEquals("CLOSED", json.readTree(closed.getResponse().getContentAsByteArray()).at("/data/status").asText());
        assertEquals(409, postJson(decision, receiverToken, accept, true).getResponse().getStatus());
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM service_request_event WHERE request_id=?",
                Integer.class, requestId));
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM order_event WHERE order_id=? AND action LIKE 'SERVICE_%'",
                Integer.class, id));
        assertEquals(2, db.queryForObject("""
                SELECT COUNT(*) FROM notification n JOIN order_event e ON e.id=n.event_id
                WHERE e.order_id=? AND e.action IN ('SERVICE_ACCEPT','SERVICE_CLOSE')
                """, Integer.class, id));
        assertEquals("RENTING", db.queryForObject("SELECT status FROM rental_order WHERE id=?", String.class, id));
        assertEquals(RETURN_STORE, db.queryForObject("SELECT store_id FROM service_request WHERE id=?",
                Long.class, requestId));
        assertEquals(1, json.readTree(getWith(submit, driverToken).getResponse().getContentAsByteArray()).at("/data").size());
        MvcResult trip = getWith("/api/v1/orders/" + id + "/trip", driverToken);
        assertEquals(200, trip.getResponse().getStatus(), trip.getResponse().getContentAsString());
        JsonNode tripData = json.readTree(trip.getResponse().getContentAsByteArray()).get("data");
        assertEquals("RENTING", tripData.at("/order/status").asText());
        assertTrue(tripData.has("serverTime") && tripData.has("returnAt"));
        assertTrue(tripData.has("remainingSeconds") && tripData.has("overdueSeconds"));
        assertEquals("LEGACY_DATE_END", tripData.get("timeModel").asText());
        assertEquals(RETURN_STORE, tripData.at("/returnStore/id").asLong());
        assertFalse(tripData.at("/returnStore/phone").asText().isBlank());
        assertEquals(1, tripData.at("/serviceRequests").size());
        assertEquals("CLOSED", tripData.at("/serviceRequests/0/status").asText());
        assertEquals(404, getWith("/api/v1/orders/" + id + "/trip", otherToken).getResponse().getStatus());
        assertEquals(404, getWith("/api/v1/orders/" + id + "/trip", pickupToken).getResponse().getStatus());
    }

    @Test
    void favoritesReviewsAndPointsStayOwnerScopedAndIdempotent() throws Exception {
        long id = book(PICKUP_STORE, RETURN_STORE);
        String pickupToken = token(pickup), receiverToken = token(receiver);
        String driverToken = token(driver), otherToken = token(other);
        assertEquals(200, postJson("/api/v1/admin/orders/" + id + "/decision", pickupToken,
                "{\"decision\":\"APPROVE\"}", true).getResponse().getStatus());
        cashier.pay(driver, id, new com.driveflow.modules.settlement.PaymentData.Pay("INITIAL", false));
        assertEquals(200, postJson("/api/v1/admin/orders/" + id + "/checkout", pickupToken,
                "{\"mileageKm\":12000,\"condition\":\"正常\",\"photoIds\":[]}", true).getResponse().getStatus());
        assertEquals(409, postJson("/api/v1/orders/" + id + "/review", driverToken,
                "{\"rating\":5,\"content\":\"租期内不能提前评价\"}", false).getResponse().getStatus());
        assertEquals(200, postJson("/api/v1/admin/orders/" + id + "/return", receiverToken,
                "{\"mileageKm\":12300,\"condition\":\"正常\",\"photoIds\":[]}", true).getResponse().getStatus());
        MvcResult settled = postJson("/api/v1/admin/orders/" + id + "/settle", receiverToken, "{}", true);
        assertEquals(200, settled.getResponse().getStatus());
        String paid = json.readTree(settled.getResponse().getContentAsByteArray()).at("/data/paidAmount").asText();
        int expectedPoints = new java.math.BigDecimal(paid).setScale(0, java.math.RoundingMode.FLOOR).intValue();

        assertEquals(200, http.perform(put("/api/v1/me/favorites/" + car).header("Authorization", bearer(driverToken)))
                .andReturn().getResponse().getStatus());
        assertEquals(200, http.perform(put("/api/v1/me/favorites/" + car).header("Authorization", bearer(driverToken)))
                .andReturn().getResponse().getStatus());
        assertEquals(1, json.readTree(getWith("/api/v1/me/favorites", driverToken).getResponse()
                .getContentAsByteArray()).at("/data").size());
        assertEquals(0, json.readTree(getWith("/api/v1/me/favorites", otherToken).getResponse()
                .getContentAsByteArray()).at("/data").size());
        assertEquals(404, postJson("/api/v1/orders/" + id + "/review", otherToken,
                "{\"rating\":1,\"content\":\"他人不能评价\"}", false).getResponse().getStatus());
        MvcResult reviewed = postJson("/api/v1/orders/" + id + "/review", driverToken,
                "{\"rating\":5,\"content\":\"车辆干净，取还方便\"}", false);
        assertEquals(201, reviewed.getResponse().getStatus(), reviewed.getResponse().getContentAsString());
        assertEquals(5, json.readTree(reviewed.getResponse().getContentAsByteArray()).at("/data/rating").asInt());
        assertEquals(409, postJson("/api/v1/orders/" + id + "/review", driverToken,
                "{\"rating\":4,\"content\":\"重复评价\"}", false).getResponse().getStatus());
        assertEquals(1, json.readTree(getWith("/api/v1/vehicles/" + car + "/reviews", otherToken).getResponse()
                .getContentAsByteArray()).at("/data/total").asInt());
        JsonNode points = json.readTree(getWith("/api/v1/me/points", driverToken).getResponse()
                .getContentAsByteArray()).get("data");
        assertEquals(expectedPoints, points.get("total").asInt());
        members.awardSettlement(headquarters, Long.parseLong(driver.id()), id, new java.math.BigDecimal(paid));
        JsonNode after = json.readTree(getWith("/api/v1/me/points", driverToken).getResponse()
                .getContentAsByteArray()).get("data");
        assertEquals(expectedPoints, after.get("total").asInt());
        assertEquals(1, after.get("entries").size());
        JsonNode myReviews = json.readTree(getWith("/api/v1/me/reviews", driverToken).getResponse()
                .getContentAsByteArray()).get("data");
        assertEquals(1, myReviews.size());
        assertEquals(id, myReviews.get(0).get("orderId").asLong());
        assertEquals("车辆干净，取还方便", myReviews.get(0).get("content").asText());
        assertEquals(0, json.readTree(getWith("/api/v1/me/reviews", otherToken).getResponse()
                .getContentAsByteArray()).get("data").size());
        assertEquals(403, getWith("/api/v1/me/reviews", pickupToken).getResponse().getStatus());
        assertEquals(200, http.perform(delete("/api/v1/me/favorites/" + car)
                .header("Authorization", bearer(driverToken))).andReturn().getResponse().getStatus());
        assertEquals(0, json.readTree(getWith("/api/v1/me/favorites", driverToken).getResponse()
                .getContentAsByteArray()).at("/data").size());
    }

    @Test
    void couponWalletClaimsAreOwnerScopedAndOrderLifecycleHoldsThenReturnsOrRedeems() throws Exception {
        long driverId = Long.parseLong(driver.id());
        String driverToken = token(driver), otherToken = token(other);
        assertEquals(403, getWith("/api/v1/me/coupons", token(headquarters)).getResponse().getStatus());
        assertEquals(0, json.readTree(getWith("/api/v1/me/coupons", driverToken).getResponse()
                .getContentAsByteArray()).at("/data").size());
        assertEquals(404, http.perform(post("/api/v1/me/coupons/NOT_A_RULE/claim")
                .header("Authorization", bearer(driverToken))).andReturn().getResponse().getStatus());
        MvcResult claimed = http.perform(post("/api/v1/me/coupons/NEW100/claim")
                .header("Authorization", bearer(driverToken))).andReturn();
        assertEquals(201, claimed.getResponse().getStatus(), claimed.getResponse().getContentAsString());
        JsonNode coupon = json.readTree(claimed.getResponse().getContentAsByteArray()).get("data");
        assertEquals("NEW100", coupon.get("code").asText());
        assertEquals("AVAILABLE", coupon.get("displayStatus").asText());
        assertTrue(coupon.get("eligibleNow").asBoolean());
        assertEquals(409, http.perform(post("/api/v1/me/coupons/NEW100/claim")
                .header("Authorization", bearer(driverToken))).andReturn().getResponse().getStatus());
        assertEquals(0, json.readTree(getWith("/api/v1/me/coupons", otherToken).getResponse()
                .getContentAsByteArray()).at("/data").size());
        assertTrue(couponWallet.eligibleCouponCodes(driverId).contains("NEW100"));
        assertFalse(couponWallet.eligibleCouponCodes(Long.parseLong(other.id())).contains("NEW100"));

        long first = book(PICKUP_STORE, PICKUP_STORE);
        var start = availability.today().plusDays(20);
        Dates dates = new Dates(String.valueOf(car), start, start.plusDays(7), PICKUP_STORE, PICKUP_STORE);
        var quote = orders.quote(dates);
        long second = Long.parseLong(orders.book(driver, UUID.randomUUID(),
                new Booking(dates.vehicleId(), start, dates.endDate(), quote.quoteFingerprint(),
                        PICKUP_STORE, PICKUP_STORE)).id());

        couponWallet.hold(driverId, first, "NEW100");
        couponWallet.hold(driverId, first, "NEW100");
        JsonNode held = json.readTree(getWith("/api/v1/me/coupons", driverToken).getResponse()
                .getContentAsByteArray()).get("data").get(0);
        assertEquals("HELD", held.get("displayStatus").asText());
        assertEquals(first, held.get("orderId").asLong());
        assertFalse(held.get("eligibleNow").asBoolean());
        assertFalse(couponWallet.eligibleCouponCodes(driverId).contains("NEW100"));
        var busy = assertThrows(ResponseStatusException.class, () -> couponWallet.hold(driverId, second, "NEW100"));
        assertEquals("COUPON_NOT_AVAILABLE", busy.getReason());

        couponWallet.release(first);
        JsonNode released = json.readTree(getWith("/api/v1/me/coupons", driverToken).getResponse()
                .getContentAsByteArray()).get("data").get(0);
        assertEquals("AVAILABLE", released.get("displayStatus").asText());
        assertTrue(released.get("orderId") == null || released.get("orderId").isNull());
        assertTrue(couponWallet.eligibleCouponCodes(driverId).contains("NEW100"));

        couponWallet.hold(driverId, second, "NEW100");
        couponWallet.redeem(second);
        couponWallet.release(second);
        JsonNode used = json.readTree(getWith("/api/v1/me/coupons", driverToken).getResponse()
                .getContentAsByteArray()).get("data").get(0);
        assertEquals("USED", used.get("displayStatus").asText());
        assertFalse(used.get("eligibleNow").asBoolean());
        assertFalse(couponWallet.eligibleCouponCodes(driverId).contains("NEW100"));
    }

    @Test
    void pickupGuideIsOrderScopedAndOpensOnlyAfterPayment() throws Exception {
        long id = book(PICKUP_STORE, RETURN_STORE);
        String pickupToken = token(pickup), receiverToken = token(receiver), unrelatedToken = token(unrelated);
        String hqToken = token(headquarters), driverToken = token(driver), otherToken = token(other);
        String path = "/api/v1/admin/orders/" + id + "/pickup-instructions";
        String body = "{\"pickupSpot\":\"B2-07\",\"pickupInstructions\":\"东门进入后右转，前台取钥匙\"}";
        assertEquals(403, http.perform(patch(path).header("Authorization", bearer(receiverToken))
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse().getStatus());
        assertEquals(404, http.perform(patch(path).header("Authorization", bearer(unrelatedToken))
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse().getStatus());
        assertEquals(403, http.perform(patch(path).header("Authorization", bearer(driverToken))
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse().getStatus());
        MvcResult saved = http.perform(patch(path).header("Authorization", bearer(pickupToken))
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
        assertEquals(200, saved.getResponse().getStatus(), saved.getResponse().getContentAsString());
        assertEquals("B2-07", json.readTree(saved.getResponse().getContentAsByteArray()).at("/data/pickupSpot").asText());
        MvcResult hqSaved = http.perform(patch(path).header("Authorization", bearer(hqToken))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pickupSpot\":\"B2-08\",\"pickupInstructions\":\"总部复核后的指引\"}")).andReturn();
        assertEquals(200, hqSaved.getResponse().getStatus());

        String get = "/api/v1/orders/" + id + "/pickup-instructions";
        assertEquals(403, getWith(get, driverToken).getResponse().getStatus());
        assertEquals(200, postJson("/api/v1/admin/orders/" + id + "/decision", pickupToken,
                "{\"decision\":\"APPROVE\"}", true).getResponse().getStatus());
        // 已批准但尚未产生任何 payment_entry：未付款，不得查看具体车位。
        MvcResult unpaid = getWith(get, driverToken);
        assertEquals(403, unpaid.getResponse().getStatus());
        assertEquals("PICKUP_GUIDE_LOCKED", errorCode(unpaid));
        db.update("""
                INSERT INTO payment_entry(order_id,business_key,kind,amount,status,operator_id)
                VALUES (?,?,'PAY',1.00,'FAILED',?)
                """, id, id + ":GUIDE-TEST", Long.parseLong(driver.id()));
        MvcResult locked = getWith(get, driverToken);
        assertEquals(403, locked.getResponse().getStatus());
        assertEquals("PICKUP_GUIDE_LOCKED", errorCode(locked));
        db.update("UPDATE payment_entry SET status='SUCCESS',succeeded_at=CURRENT_TIMESTAMP(3) WHERE business_key=?",
                id + ":GUIDE-TEST");
        // 仅首付成功但押金未冻结/未免押：仍不满足取车条件。
        assertEquals(403, getWith(get, driverToken).getResponse().getStatus());
        // 车辆押金免押 + 违章押金冻结与首付成功齐备后才可见。
        db.update("""
                INSERT INTO payment_entry(order_id,business_key,kind,amount,status,deposit_type,operator_id)
                VALUES (?,?,'WAIVE',2000.00,'SUCCESS','VEHICLE',?)
                """, id, id + ":GUIDE-WAIVE:VEHICLE", Long.parseLong(driver.id()));
        db.update("""
                INSERT INTO payment_entry(order_id,business_key,kind,amount,status,deposit_type,operator_id)
                VALUES (?,?,'FREEZE',500.00,'SUCCESS','TRAFFIC',?)
                """, id, id + ":GUIDE-FREEZE:TRAFFIC", Long.parseLong(driver.id()));
        MvcResult guide = getWith(get, driverToken);
        assertEquals(200, guide.getResponse().getStatus(), guide.getResponse().getContentAsString());
        assertEquals("B2-08", json.readTree(guide.getResponse().getContentAsByteArray()).at("/data/pickupSpot").asText());
        assertEquals("总部复核后的指引", json.readTree(guide.getResponse().getContentAsByteArray())
                .at("/data/pickupInstructions").asText());
        assertEquals(404, getWith(get, otherToken).getResponse().getStatus());
        assertEquals(403, getWith(get, receiverToken).getResponse().getStatus());
        assertEquals(200, getWith(get, pickupToken).getResponse().getStatus());
        // 交车后取车资格失效：本人与取车店都不再返回具体车位。
        db.update("UPDATE rental_order SET status='RENTING' WHERE id=?", id);
        MvcResult pickedUp = getWith(get, driverToken);
        assertEquals(403, pickedUp.getResponse().getStatus());
        assertEquals("PICKUP_GUIDE_LOCKED", errorCode(pickedUp));
        assertEquals(403, getWith(get, pickupToken).getResponse().getStatus());
    }

    @Test
    void serviceRequestPhotosStayAuthorizedAndReturnedOrdersRemainReadable() throws Exception {
        long id = book(PICKUP_STORE, RETURN_STORE);
        String pickupToken = token(pickup), receiverToken = token(receiver), unrelatedToken = token(unrelated);
        String driverToken = token(driver), otherToken = token(other);
        assertEquals(200, postJson("/api/v1/admin/orders/" + id + "/decision", pickupToken,
                "{\"decision\":\"APPROVE\"}", true).getResponse().getStatus());
        cashier.pay(driver, id, new com.driveflow.modules.settlement.PaymentData.Pay("INITIAL", false));
        assertEquals(200, postJson("/api/v1/admin/orders/" + id + "/checkout", pickupToken,
                "{\"mileageKm\":12000,\"condition\":\"正常\",\"photoIds\":[]}", true).getResponse().getStatus());
        long photo = uploadUserServicePhoto(driverToken);
        assertEquals(200, getWith("/api/v1/files/" + photo, driverToken).getResponse().getStatus());
        assertEquals(404, getWith("/api/v1/files/" + photo, otherToken).getResponse().getStatus());

        MvcResult created = postJson("/api/v1/orders/" + id + "/service-requests", driverToken,
                "{\"type\":\"FAULT\",\"locationNote\":\"回归测试路段 K2\",\"description\":\"仪表盘黄灯\",\"photoIds\":[\""
                        + photo + "\"]}", true);
        assertEquals(201, created.getResponse().getStatus(), created.getResponse().getContentAsString());
        JsonNode request = json.readTree(created.getResponse().getContentAsByteArray()).get("data");
        assertEquals(1, request.get("photoIds").size());
        assertEquals(photo, request.at("/photoIds/0").asLong());
        long requestId = request.get("id").asLong();

        assertEquals(200, getWith("/api/v1/files/" + photo, receiverToken).getResponse().getStatus());
        // 工单照片只归提交时的约定还车店（受理店）及总部，取车店不再是该私有文件的授权方。
        assertEquals(404, getWith("/api/v1/files/" + photo, pickupToken).getResponse().getStatus());
        assertEquals(404, getWith("/api/v1/files/" + photo, unrelatedToken).getResponse().getStatus());
        assertEquals(404, getWith("/api/v1/files/" + photo, otherToken).getResponse().getStatus());
        JsonNode listed = json.readTree(getWith("/api/v1/admin/service-requests?size=100", receiverToken)
                .getResponse().getContentAsByteArray()).at("/data/items");
        boolean found = false;
        for (JsonNode item : listed) {
            if (item.get("id").asLong() == requestId) {
                found = true;
                assertEquals(1, item.get("photoIds").size());
                assertEquals(photo, item.at("/photoIds/0").asLong());
            }
        }
        assertTrue(found);

        assertEquals(200, postJson("/api/v1/admin/orders/" + id + "/return", receiverToken,
                "{\"mileageKm\":12300,\"condition\":\"正常\",\"photoIds\":[]}", true).getResponse().getStatus());
        MvcResult targets = getWith("/api/v1/admin/orders/" + id + "/after-rental-targets", receiverToken);
        assertEquals(200, targets.getResponse().getStatus(), targets.getResponse().getContentAsString());
        JsonNode targetData = json.readTree(targets.getResponse().getContentAsByteArray()).get("data");
        assertEquals(2, targetData.get("handovers").size());
        assertEquals(1, targetData.get("serviceRequests").size());
        assertEquals(requestId, targetData.at("/serviceRequests/0/id").asLong());
        MvcResult trip = getWith("/api/v1/orders/" + id + "/trip", driverToken);
        assertEquals(200, trip.getResponse().getStatus(), trip.getResponse().getContentAsString());
        JsonNode tripData = json.readTree(trip.getResponse().getContentAsByteArray()).get("data");
        assertEquals("RETURNED", tripData.at("/order/status").asText());
        assertEquals(requestId, tripData.at("/serviceRequests/0/id").asLong());
        assertEquals(photo, tripData.at("/serviceRequests/0/photoIds/0").asLong());
        assertEquals(404, getWith("/api/v1/orders/" + id + "/trip", otherToken).getResponse().getStatus());
    }

    @Test
    void branchCanReadStoreScopedSelfReturnsAndAfterRentalCases() throws Exception {
        String pickupToken = token(pickup), hqToken = token(headquarters);
        assertEquals(200, getWith("/api/v1/admin/self-returns?status=PENDING_REVIEW", pickupToken)
                .getResponse().getStatus());
        assertEquals(200, getWith("/api/v1/admin/after-rental-cases", pickupToken).getResponse().getStatus());
        assertEquals(200, getWith("/api/v1/admin/self-returns?status=PENDING_REVIEW", hqToken)
                .getResponse().getStatus());
    }

    @Test
    void branchAndHeadquartersCannotInitiateCustomerPayment() throws Exception {
        long id = book(PICKUP_STORE, RETURN_STORE);
        String body = "{\"kind\":\"INITIAL\",\"orderVersion\":1,\"simulateFailure\":false}";
        assertEquals(403, postJson("/api/v1/orders/" + id + "/payments", token(pickup), body, false)
                .getResponse().getStatus());
        assertEquals(403, postJson("/api/v1/orders/" + id + "/payments", token(receiver), body, false)
                .getResponse().getStatus());
        assertEquals(403, postJson("/api/v1/orders/" + id + "/payments", token(headquarters), body, false)
                .getResponse().getStatus());
    }
}
