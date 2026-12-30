package com.driveflow.modules.pricing;

import com.driveflow.modules.user.entity.Account.UserView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 本次 B 续作的真实 Spring + MySQL 冒烟：Flyway V8/V9、时分报价、改单续租、套餐规则与门店地图字段。 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {"DB_NAME=driveflow_test", "driveflow.demo-enabled=false"})
@AutoConfigureMockMvc
class BRentalUpgradeIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired MockMvc http;
    @Autowired ObjectMapper json;

    final String tag = "B" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    UserView admin, driver;
    long vehicleId, store2Id, planId;
    boolean createdPlan;

    private UserView account(String role, String suffix) {
        String name = tag + suffix;
        db.update("INSERT INTO user_account(username,password_hash,nickname,role,status) VALUES (?,'!',?,?,'ACTIVE')",
                name, name, role);
        return new UserView(db.queryForObject("SELECT id FROM user_account WHERE username=?", String.class, name),
                name, name, role, "ACTIVE");
    }

    private org.springframework.test.web.servlet.request.RequestPostProcessor as(UserView actor) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }

    private long postJson(String path, Object body, int status, UserView actor) throws Exception {
        var request = post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        if (actor != null) request = request.with(as(actor));
        MvcResult result = http.perform(request).andExpect(status().is(status)).andReturn();
        JsonNode data = json.readTree(result.getResponse().getContentAsByteArray()).at("/data");
        return data.isNumber() ? data.asLong() : data.path("id").asLong();
    }

    @BeforeEach
    void setup() throws Exception {
        assertEquals("driveflow_test", db.queryForObject("SELECT DATABASE()", String.class));
        admin = account("ADMIN", "admin");
        driver = account("USER", "driver");
        db.update("""
                INSERT INTO pricing_version(version_no,weekend_rate,tiers,publisher_id,hour_rate,overdue_hour_rate,
                  grace_minutes,prep_minutes,prep_fee)
                SELECT COALESCE(MAX(version_no),0)+1,1.20,?,?,20.00,20.00,30,30,20.00 FROM pricing_version
                """, "[{\"minDays\":3,\"rate\":0.95},{\"minDays\":7,\"rate\":0.90},{\"minDays\":30,\"rate\":0.80}]",
                Long.valueOf(admin.id()));
        var activePlans = db.queryForList(
                "SELECT id FROM protection_plan_version WHERE code='BASIC' AND retired_at IS NULL", Long.class);
        if (activePlans.isEmpty()) {
            db.update("""
                    INSERT INTO protection_plan_version(code,name,version_no,daily_fee,deductible,terms,publisher_id)
                    VALUES ('BASIC','基础保障',1,30.00,2000.00,'车损免赔 2,000 元',?)
                    """, Long.valueOf(admin.id()));
            planId = db.queryForObject("SELECT id FROM protection_plan_version WHERE code='BASIC' AND retired_at IS NULL",
                    Long.class);
            createdPlan = true;
        } else {
            planId = activePlans.get(0);
        }
        Map<String, Object> store = new LinkedHashMap<>();
        store.put("city", "北京");
        store.put("name", tag + "机场店");
        store.put("address", "测试路 9 号");
        store.put("phone", "010-12345678");
        store.put("openHour", 9);
        store.put("closeHour", 18);
        store.put("capacities", Collections.nCopies(9, 3));
        store.put("latitude", 39.9);
        store.put("longitude", 116.4);
        store.put("category", "AIRPORT");
        store.put("selfPickup", true);
        store.put("selfReturn", true);
        store.put("directions", "到达后前往服务台旁自助区");
        store2Id = postJson("/api/v1/admin/stores", store, 200, admin);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("plateNo", tag);
        body.put("brand", "远山");
        body.put("model", "青屿 S7");
        body.put("category", "SUV");
        body.put("seats", 5);
        body.put("dailyPrice", "300.00");
        body.put("status", "LISTED");
        body.put("imageIds", List.of());
        body.put("energy", "EV");
        body.put("gearbox", "AUTO");
        body.put("luggageL", 500);
        vehicleId = postJson("/api/v1/admin/vehicles", body, 201, admin);
    }

    @AfterEach
    void cleanup() {
        if (admin == null) return;
        db.update("DELETE uc FROM user_coupon uc JOIN user_account u ON u.id=uc.user_id WHERE u.username LIKE ?", tag + "%");
        db.update("DELETE dl FROM driver_license dl JOIN user_account u ON u.id=dl.user_id WHERE u.username LIKE ?", tag + "%");
        db.update("DELETE s FROM driver_license_submission s JOIN user_account u ON u.id=s.user_id WHERE u.username LIKE ?", tag + "%");
        db.update("DELETE f FROM file_asset f JOIN user_account u ON u.id=f.uploader_id WHERE u.username LIKE ?", tag + "%");
        if (vehicleId > 0) {
            db.update("DELETE FROM vehicle_status_history WHERE vehicle_id=?", vehicleId);
            db.update("DELETE FROM vehicle WHERE id=?", vehicleId);
        }
        if (store2Id > 0) {
            db.update("DELETE FROM store_time_slot WHERE store_id=?", store2Id);
            db.update("DELETE FROM store WHERE id=?", store2Id);
        }
        if (createdPlan) db.update("DELETE FROM protection_plan_version WHERE id=?", planId);
        db.update("DELETE FROM pricing_version WHERE publisher_id=?", Long.valueOf(admin.id()));
        db.update("DELETE FROM user_account WHERE username LIKE ?", tag + "%");
    }

    /** 用最小合法样本写入一位已认证且具备模拟免押资格的承租人（C 的 driver_license 数据）。 */
    private UserView depositFreeDriver() {
        UserView user = account("USER", "waived");
        String idHmac = String.format("%-64s", tag + "id").replace(' ', '0');
        String licenseHmac = String.format("%-64s", tag + "lic").replace(' ', '0');
        db.update("""
                INSERT INTO file_asset(uploader_id,storage_key,mime_type,byte_size,scope)
                VALUES (?,?,'image/jpeg',1024,'LICENSE')
                """, Long.valueOf(user.id()), tag + "-lic-front");
        db.update("""
                INSERT INTO file_asset(uploader_id,storage_key,mime_type,byte_size,scope)
                VALUES (?,?,'image/jpeg',1024,'LICENSE')
                """, Long.valueOf(user.id()), tag + "-lic-back");
        long front = db.queryForObject("SELECT id FROM file_asset WHERE storage_key=?", Long.class, tag + "-lic-front");
        long back = db.queryForObject("SELECT id FROM file_asset WHERE storage_key=?", Long.class, tag + "-lic-back");
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        db.update("""
                INSERT INTO driver_license_submission(user_id,verified_name,id_number_hmac,id_number_masked,
                  license_no_hmac,license_no_masked,license_class,valid_from,valid_until,front_file_id,back_file_id,
                  status,reviewed_by,reviewed_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,'APPROVED',?,NOW(3))
                """, Long.valueOf(user.id()), "测试用户", idHmac, "MASK-ID", licenseHmac, "MASK-LIC", "C1",
                today, today.plusYears(1), front, back, Long.valueOf(admin.id()));
        long submission = db.queryForObject("SELECT MAX(id) FROM driver_license_submission WHERE user_id=?",
                Long.class, Long.valueOf(user.id()));
        db.update("""
                INSERT INTO driver_license(user_id,submission_id,verified_name,id_number_masked,id_number_hmac,
                  license_no_masked,license_no_hmac,license_class,valid_from,valid_until,deposit_free_eligible,
                  verified_by,verified_at) VALUES (?,?,?,?,?,?,?,?,?,?,TRUE,?,NOW(3))
                """, Long.valueOf(user.id()), submission, "测试用户", "MASK-ID", idHmac, "MASK-LIC", licenseHmac,
                "C1", today, today.plusYears(1), Long.valueOf(admin.id()));
        return user;
    }

    private String item(JsonNode items, String code) {
        for (JsonNode item : items) if (code.equals(item.path("code").asText())) return item.path("amount").asText();
        return null;
    }

    private boolean hasItem(JsonNode items, String code) {
        return item(items, code) != null;
    }

    @Test
    void timeQuoteExtendModifyPackageAndOverdueWorkOverRealDatabase() throws Exception {
        LocalDate monday = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(7)
                .with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        var startAt = monday.atTime(10, 0).atOffset(ZoneOffset.ofHours(8));
        var endAt = monday.plusDays(3).atTime(12, 30).atOffset(ZoneOffset.ofHours(8));
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("vehicleId", String.valueOf(vehicleId));
        preview.put("startAt", startAt.toString());
        preview.put("endAt", endAt.toString());
        preview.put("pickupStoreId", 1);
        preview.put("returnStoreId", store2Id);
        preview.put("protectionPlanId", planId);
        MvcResult result = http.perform(post("/api/v1/pricing/quotes").with(as(driver))
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(preview)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payable").value("1255.00"))
                .andExpect(jsonPath("$.data.discount").value("45.00"))
                .andExpect(jsonPath("$.data.deposit").value("2500.00"))
                .andReturn();
        JsonNode quote = json.readTree(result.getResponse().getContentAsByteArray()).at("/data");
        JsonNode items = quote.path("items");
        assertEquals("900.00", item(items, "DAY_RENT"));
        assertEquals("-45.00", item(items, "TIER_DISCOUNT"));
        assertEquals("60.00", item(items, "TAIL_HOURS"));
        assertEquals("120.00", item(items, "PROTECTION"));
        assertEquals("20.00", item(items, "PREP_FEE"));
        assertEquals("200.00", item(items, "RELOCATION"));
        assertEquals(0, new BigDecimal("1255.00").compareTo(new BigDecimal(quote.path("payable").asText())));

        // 同一行程换用具备模拟免押资格的承租人：仅免车辆押金 2,000，违章押金 500 仍冻结，押金与指纹随之变化。
        UserView waived = depositFreeDriver();
        MvcResult waivedResult = http.perform(post("/api/v1/pricing/quotes").with(as(waived))
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(preview)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payable").value("1255.00"))
                .andExpect(jsonPath("$.data.deposit").value("500.00"))
                .andReturn();
        JsonNode waivedQuote = json.readTree(waivedResult.getResponse().getContentAsByteArray()).at("/data");
        assertNotEquals(quote.path("quoteFingerprint").asText(), waivedQuote.path("quoteFingerprint").asText());

        // A 的真实订单试算入口已传当前用户 id：同一行程免押用户返回 500，未认证用户返回 2500。
        Map<String, Object> orderQuote = new LinkedHashMap<>();
        orderQuote.put("vehicleId", String.valueOf(vehicleId));
        orderQuote.put("startAt", startAt.toString());
        orderQuote.put("endAt", endAt.toString());
        orderQuote.put("pickupStoreId", 1);
        orderQuote.put("returnStoreId", store2Id);
        orderQuote.put("protectionPlanId", planId);
        http.perform(post("/api/v1/quotes").with(as(waived))
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(orderQuote)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payable").value("1255.00"))
                .andExpect(jsonPath("$.data.deposit").value("500.00"));
        http.perform(post("/api/v1/quotes").with(as(driver))
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(orderQuote)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deposit").value("2500.00"));

        // C 的券包：真实领取后 B 的试算引擎按本人可用券白名单计算立减 100。
        http.perform(post("/api/v1/me/coupons/NEW100/claim").with(as(driver)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.code").value("NEW100"));
        Map<String, Object> couponPreview = new LinkedHashMap<>(preview);
        couponPreview.put("couponCode", "NEW100");
        MvcResult couponResult = http.perform(post("/api/v1/pricing/quotes").with(as(driver))
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(couponPreview)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payable").value("1155.00"))
                .andExpect(jsonPath("$.data.deposit").value("2500.00"))
                .andReturn();
        JsonNode couponQuote = json.readTree(couponResult.getResponse().getContentAsByteArray()).at("/data");
        assertEquals("-100.00", item(couponQuote.path("items"), "COUPON_DISCOUNT"));
        assertNotEquals(quote.path("quoteFingerprint").asText(), couponQuote.path("quoteFingerprint").asText());
        // 未领券的免押用户即使客户端传券码也被拒绝。
        http.perform(post("/api/v1/pricing/quotes").with(as(waived))
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(couponPreview)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COUPON_NOT_ELIGIBLE"));

        Map<String, Object> extend = new LinkedHashMap<>();
        extend.put("kind", "EXTEND");
        extend.put("vehicleId", String.valueOf(vehicleId));
        extend.put("original", quote);
        extend.put("originalEndAt", endAt.toString());
        extend.put("newEndAt", endAt.plusSeconds(86400).toString());
        MvcResult extended = http.perform(post("/api/v1/pricing/change-quotes").with(as(driver))
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(extend)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kind").value("EXTEND"))
                .andExpect(jsonPath("$.data.delta").value("330.00"))
                .andExpect(jsonPath("$.data.newTotal").value("1585.00"))
                .andExpect(jsonPath("$.data.next.payable").value("330.00"))
                .andReturn();
        JsonNode ext = json.readTree(extended.getResponse().getContentAsByteArray()).at("/data");
        assertFalse(hasItem(ext.at("/next/items"), "PREP_FEE"));
        assertFalse(hasItem(ext.at("/next/items"), "RELOCATION"));
        assertFalse(ext.path("validUntil").asText().isBlank());

        Map<String, Object> modify = new LinkedHashMap<>();
        modify.put("kind", "MODIFY");
        modify.put("vehicleId", String.valueOf(vehicleId));
        modify.put("original", quote);
        modify.put("newStartAt", startAt.toString());
        modify.put("newEndAt", endAt.toString());
        modify.put("returnStoreId", 1);
        modify.put("protectionPlanId", planId);
        http.perform(post("/api/v1/pricing/change-quotes").with(as(driver))
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(modify)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kind").value("MODIFY"))
                .andExpect(jsonPath("$.data.delta").value("-200.00"))
                .andExpect(jsonPath("$.data.newTotal").value("1055.00"));

        Map<String, Object> week = new LinkedHashMap<>();
        week.put("vehicleId", String.valueOf(vehicleId));
        week.put("startAt", startAt.toString());
        week.put("endAt", startAt.plusSeconds(7 * 86400).toString());
        week.put("pickupStoreId", 1);
        week.put("returnStoreId", 1);
        week.put("packageCode", "WEEK");
        MvcResult weekly = http.perform(post("/api/v1/pricing/quotes").with(as(driver))
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(week)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payable").value("1978.04"))
                .andExpect(jsonPath("$.data.deposit").value("2500.00"))
                .andReturn();
        JsonNode weeklyQuote = json.readTree(weekly.getResponse().getContentAsByteArray()).at("/data");
        assertEquals("-39.96", item(weeklyQuote.path("items"), "PACKAGE_DISCOUNT"));
        Map<String, Object> weekWithCoupon = new LinkedHashMap<>(week);
        weekWithCoupon.put("couponCode", "NEW100");
        MvcResult weeklyCoupon = http.perform(post("/api/v1/pricing/quotes").with(as(driver))
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(weekWithCoupon)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payable").value("1878.04"))
                .andReturn();
        JsonNode weeklyCouponQuote = json.readTree(weeklyCoupon.getResponse().getContentAsByteArray()).at("/data");
        assertEquals("-39.96", item(weeklyCouponQuote.path("items"), "PACKAGE_DISCOUNT"));
        assertEquals("-100.00", item(weeklyCouponQuote.path("items"), "COUPON_DISCOUNT"));

        var rate = new BookingPricing.Rate(1, new BigDecimal("1.20"), new BookingPricing.Tier[0], new BigDecimal("20.00"),
                new BigDecimal("20.00"), 30, 30, new BigDecimal("20.00"));
        assertEquals("0.00", BookingPricing.overdueFee(new BigDecimal("300.00"), rate,
                java.time.Duration.ofMinutes(30)).toPlainString());
        assertEquals("20.00", BookingPricing.overdueFee(new BigDecimal("300.00"), rate,
                java.time.Duration.ofMinutes(31)).toPlainString());
        assertEquals("300.00", BookingPricing.overdueFee(new BigDecimal("300.00"), rate,
                java.time.Duration.ofHours(24)).toPlainString());
    }

    @Test
    void storeMapFieldsPublicAndPromotionRulesWork() throws Exception {
        MvcResult stores = http.perform(get("/api/v1/stores")).andExpect(status().isOk()).andReturn();
        JsonNode list = json.readTree(stores.getResponse().getContentAsByteArray()).at("/data");
        JsonNode mine = null;
        for (JsonNode node : list) if (node.path("id").asLong() == store2Id) mine = node;
        assertNotNull(mine);
        assertEquals("AIRPORT", mine.path("category").asText());
        assertTrue(mine.path("selfPickup").asBoolean());
        assertTrue(mine.path("selfReturn").asBoolean());
        assertEquals(0, new BigDecimal("39.9").compareTo(mine.path("latitude").decimalValue()));
        assertEquals(0, new BigDecimal("116.4").compareTo(mine.path("longitude").decimalValue()));
        assertEquals("到达后前往服务台旁自助区", mine.path("directions").asText());
        assertFalse(mine.has("plateNo"));

        LocalDate monday = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(7)
                .with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        var startAt = monday.atTime(10, 0).atOffset(ZoneOffset.ofHours(8));
        var endAt = monday.plusDays(3).atTime(12, 30).atOffset(ZoneOffset.ofHours(8));
        MvcResult fleet = http.perform(get("/api/v1/vehicles").with(as(driver))
                        .param("pickupStoreId", "1").param("returnStoreId", String.valueOf(store2Id))
                        .param("startAt", startAt.toString()).param("endAt", endAt.toString()).param("size", "100"))
                .andExpect(status().isOk()).andReturn();
        JsonNode listedCars = json.readTree(fleet.getResponse().getContentAsByteArray()).at("/data/items");
        JsonNode listedCar = null;
        for (JsonNode node : listedCars) if (node.path("id").asLong() == vehicleId) listedCar = node;
        assertNotNull(listedCar, "时分检索应返回测试车辆");
        assertEquals("1255.00", listedCar.path("totalPrice").asText());
        http.perform(get("/api/v1/vehicles").with(as(driver))
                        .param("startDate", monday.toString()).param("endDate", monday.plusDays(1).toString())
                        .param("startAt", startAt.toString()).param("endAt", endAt.toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_FILTER"));
        // 门店当前可租车数：时分窗口下当前店的展示车辆应被统计，无车门店为 0；自然日查询入口已删除。
        MvcResult availability = http.perform(get("/api/v1/stores/availability").with(as(driver))
                        .param("startAt", startAt.toString()).param("endAt", endAt.toString())
                        .param("returnStoreId", String.valueOf(store2Id)))
                .andExpect(status().isOk()).andReturn();
        int homeAvailable = -1, airportAvailable = -1;
        for (JsonNode node : json.readTree(availability.getResponse().getContentAsByteArray()).at("/data")) {
            if (node.path("storeId").asLong() == 1L) homeAvailable = node.path("availableCars").asInt();
            if (node.path("storeId").asLong() == store2Id) airportAvailable = node.path("availableCars").asInt();
        }
        assertTrue(homeAvailable >= 1, "取车店应显示至少 1 辆可租车");
        assertEquals(0, airportAvailable, "无车门店可租数应为 0");
        http.perform(get("/api/v1/stores/availability").with(as(driver))
                        .param("startDate", monday.toString()).param("endDate", monday.plusDays(1).toString()))
                .andExpect(status().isBadRequest());

        Map<String, Object> bad = new LinkedHashMap<>();
        bad.put("city", "天津");
        bad.put("name", tag + "坏坐标店");
        bad.put("address", "测试路 1 号");
        bad.put("phone", "022-00000000");
        bad.put("openHour", 9);
        bad.put("closeHour", 18);
        bad.put("capacities", Collections.nCopies(9, 3));
        bad.put("latitude", 39.1);
        http.perform(post("/api/v1/admin/stores").with(as(admin)).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(bad)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_STORE_LOCATION"));

        http.perform(get("/api/v1/promotions").with(as(driver)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.packages[?(@.code=='WEEK')].minDays").value(org.hamcrest.Matchers.hasItem(7)))
                .andExpect(jsonPath("$.data.coupons[?(@.code=='NEW100')].kind").value(org.hamcrest.Matchers.hasItem("AMOUNT")));
        http.perform(get("/api/v1/admin/promotions").with(as(driver))).andExpect(status().isForbidden());
        http.perform(get("/api/v1/admin/promotions").with(as(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.coupons[?(@.code=='RENT95')].value").value(org.hamcrest.Matchers.hasItem(0.95)));
        http.perform(put("/api/v1/admin/promotions/coupons").with(as(admin)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"BAD1\",\"name\":\"坏券\",\"kind\":\"RATE\",\"value\":2}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_COUPON_RULE"));
        http.perform(put("/api/v1/admin/promotions/packages").with(as(admin)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"WEEK\",\"name\":\"周租套餐\",\"minDays\":7,\"discountRate\":0.98,\"stackOrder\":10,\"active\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.discountRate").value(0.98));
    }
}
